package com.example.storycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

private const val MAX_RECORDING_MS = 60_000L

/** Stato dello zoom: il gesto imposta `target`, un loop per-frame lo insegue (zoom fluido). */
private class ZoomHolder {
    var target by mutableFloatStateOf(1f)
    var shown by mutableFloatStateOf(1f)
    var min = 1f
    var max = 1f
    fun set(v: Float) { target = v.coerceIn(min, max) }
    fun scaleBy(f: Float) = set(target * f)
}

@Composable
fun CameraScreen(onRecorded: (File) -> Unit) {
    val context = LocalContext.current
    fun granted(p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    var hasCamera by remember { mutableStateOf(granted(Manifest.permission.CAMERA)) }
    var hasAudio by remember { mutableStateOf(granted(Manifest.permission.RECORD_AUDIO)) }
    val permissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasCamera = granted(Manifest.permission.CAMERA)
        hasAudio = granted(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(Unit) {
        if (!hasCamera || !hasAudio) launcher.launch(permissions)
    }

    if (hasCamera) {
        CameraContent(hasAudio = hasAudio, onRecorded = onRecorded)
    } else {
        Column(
            modifier = Modifier.fillMaxSize().background(Color.Black).padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "Per registrare serve il permesso di usare la fotocamera.",
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(16.dp))
            Button(onClick = { launcher.launch(permissions) }) { Text("Concedi permessi") }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun CameraContent(hasAudio: Boolean, onRecorded: (File) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current
    val dragRangePx = with(LocalDensity.current) { 220.dp.toPx() }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            keepScreenOn = true
        }
    }
    val zoom = remember { ZoomHolder() }
    val pressZoom = remember { floatArrayOf(1f) }

    var lens by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var requestedFps by remember { mutableIntStateOf(30) }
    var requestedQuality by remember { mutableStateOf(Quality.FHD) }

    var providerRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var bind by remember { mutableStateOf<BindResult?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var isRecording by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var elapsedMs by remember { mutableLongStateOf(0L) }

    // (Ri)collega la camera quando cambiano fotocamera, FPS o qualità
    LaunchedEffect(lens, requestedFps, requestedQuality) {
        val provider = ProcessCameraProvider.getInstance(context).await()
        providerRef = provider
        val result = bindCamera(provider, lifecycleOwner, previewView, lens, requestedFps, requestedQuality)
        bind = result
        zoom.min = result.minZoom
        zoom.max = result.maxZoom
        zoom.set(1f)
        val messages = result.notices + listOfNotNull(result.error)
        notice = messages.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    // Avvisi che spariscono da soli
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(5000)
            notice = null
        }
    }

    // Zoom fluido: insegue il target a ogni frame
    LaunchedEffect(bind?.camera) {
        val cam = bind?.camera ?: return@LaunchedEffect
        var current = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
        zoom.shown = current
        while (isActive) {
            androidx.compose.runtime.withFrameNanos { }
            val diff = zoom.target - current
            if (abs(diff) > 0.002f) {
                current += diff * 0.3f
                cam.cameraControl.setZoomRatio(current)
                zoom.shown = current
            }
        }
    }

    // Timer di registrazione
    LaunchedEffect(isRecording) {
        if (isRecording) {
            val t0 = System.currentTimeMillis()
            while (isActive) {
                elapsedMs = System.currentTimeMillis() - t0
                delay(100)
            }
        } else {
            elapsedMs = 0L
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            recording?.stop()
            providerRef?.unbindAll()
        }
    }

    fun flip() {
        if (isRecording || recording != null) return
        val current = bind?.lensFacing ?: lens
        lens = if (current == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
    }

    fun startRecording(): Boolean {
        val vc = bind?.videoCapture ?: return false
        if (recording != null) return false
        val file = File(context.cacheDir, "story_${System.currentTimeMillis()}.mp4")
        val options = FileOutputOptions.Builder(file)
            .setDurationLimitMillis(MAX_RECORDING_MS)
            .build()
        var pending = vc.output.prepareRecording(context, options)
        if (hasAudio) pending = pending.withAudioEnabled()
        pressZoom[0] = zoom.target
        recording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                }
                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    recording = null
                    val ok = event.error == VideoRecordEvent.Finalize.ERROR_NONE ||
                        event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                    if (ok && file.exists() && file.length() > 0) {
                        onRecorded(file)
                    } else {
                        file.delete()
                        notice = if (event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                            "Tieni premuto più a lungo per registrare."
                        } else {
                            "Registrazione non riuscita (codice ${event.error})."
                        }
                    }
                }
                else -> {}
            }
        }
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        return true
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        // Livello gesti: pizzica per zoomare, doppio tap per girare la camera
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, z, _ -> zoom.scaleBy(z) }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { flip() })
                }
        )

        // Controlli in alto
        Column(
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val current = bind
            val controlsEnabled = !isRecording && current?.videoCapture != null
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val fpsOptions = current?.supportedFps?.takeIf { it.isNotEmpty() } ?: listOf(24, 30, 60)
                fpsOptions.forEach { f ->
                    Pill("$f fps", selected = (current?.fps ?: requestedFps) == f, enabled = controlsEnabled) {
                        requestedFps = f
                    }
                }
                Spacer(Modifier.width(8.dp))
                Pill("↻ Gira", selected = false, enabled = controlsEnabled) { flip() }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                current?.supportedQualities?.sortedBy { qualityRank(it) }?.forEach { q ->
                    Pill(qualityLabel(q), selected = current?.quality == q, enabled = controlsEnabled) {
                        requestedQuality = q
                    }
                }
            }
            notice?.let {
                Text(
                    it,
                    color = Color.White,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xCC000000))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        // Controlli in basso
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isRecording) {
                val s = elapsedMs / 1000
                Text(
                    "● %d:%02d".format(s / 60, s % 60),
                    color = Color(0xFFFF3B30),
                    fontWeight = FontWeight.Bold,
                )
            }
            if (zoom.shown > 1.05f || zoom.shown < 0.95f) {
                Text("%.1f×".format(zoom.shown), color = Color.White, fontWeight = FontWeight.Bold)
            }
            RecordButton(
                isRecording = isRecording,
                enabled = bind?.videoCapture != null,
                onStart = { startRecording() },
                onDrag = { dy ->
                    // trascina verso l'alto = zoom in (3 ottave su 220dp)
                    zoom.set(pressZoom[0] * 2f.pow(-dy / dragRangePx * 3f))
                },
                onStop = { recording?.stop() },
            )
            Text(
                if (isRecording) "Rilascia per fermare · scorri in su per zoomare"
                else "Tieni premuto per registrare",
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.sp,
            )
        }
    }
}

private fun qualityRank(q: Quality) = when (q) {
    Quality.SD -> 0
    Quality.HD -> 1
    Quality.FHD -> 2
    Quality.UHD -> 3
    else -> 4
}

/** Pulsante "tieni premuto": la registrazione dura quanto il dito resta giù; il trascinamento verticale zooma. */
@Composable
private fun RecordButton(
    isRecording: Boolean,
    enabled: Boolean,
    onStart: () -> Boolean,
    onDrag: (Float) -> Unit,
    onStop: () -> Unit,
) {
    val currentStart by rememberUpdatedState(onStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentStop by rememberUpdatedState(onStop)
    val currentEnabled by rememberUpdatedState(enabled)
    val outer by animateDpAsState(if (isRecording) 104.dp else 80.dp, label = "outer")
    val inner by animateDpAsState(if (isRecording) 44.dp else 62.dp, label = "inner")

    Box(
        modifier = Modifier
            .size(112.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled || !currentStart()) return@awaitEachGesture
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        currentDrag(change.position.y - down.position.y)
                        change.consume()
                    }
                    currentStop()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(outer).border(4.dp, Color.White, CircleShape))
        Box(Modifier.size(inner).clip(CircleShape).background(Color(0xFFFF3B30)))
    }
}

@Composable
private fun Pill(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Color.White else Color(0x66000000))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) Color.Black else Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
