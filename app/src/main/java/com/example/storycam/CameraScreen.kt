package com.example.storycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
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
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.withFrameNanos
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
private const val HOLD_MS = 350L

/** STORY: tocco = foto, pressione prolungata = video. VIDEO: tocco = avvia, secondo tocco = ferma. */
private enum class CaptureMode { STORY, VIDEO }

/** Stato dello zoom: il gesto imposta `target`, un loop per-frame lo insegue (zoom fluido). */
private class ZoomHolder {
    var target by mutableFloatStateOf(1f)
    var shown by mutableFloatStateOf(1f)
    var min = 1f
    var max = 1f
    var wideRatio = 1f
    fun set(v: Float) { target = v.coerceIn(min, max) }
    fun scaleBy(f: Float) = set(target * f)
}

@Composable
fun CameraScreen(onCaptured: (File) -> Unit) {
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
        CameraContent(hasAudio = hasAudio, onCaptured = onCaptured)
    } else {
        Column(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "Per registrare serve il permesso di usare la fotocamera.",
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(16.dp))
            Button(onClick = { launcher.launch(permissions) }) { Text("Concedi permessi") }
        }
    }
}

@OptIn(ExperimentalPersistentRecording::class)
@SuppressLint("MissingPermission")
@Composable
private fun CameraContent(hasAudio: Boolean, onCaptured: (File) -> Unit) {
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

    var mode by remember { mutableStateOf(CaptureMode.STORY) }
    var lens by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var requestedFps by remember { mutableIntStateOf(30) }
    var requestedQuality by remember { mutableStateOf(Quality.FHD) }

    var providerRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var bind by remember { mutableStateOf<BindResult?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var isRecording by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var photoBusy by remember { mutableStateOf(false) }
    var wideActive by remember { mutableStateOf(false) }   // grandangolo fisico in uso
    var wideBlocked by remember { mutableStateOf(false) }  // grandangolo non utilizzabile su questo device
    var elapsedMs by remember { mutableLongStateOf(0L) }

    // (Ri)collega la camera quando cambiano fotocamera, FPS, qualità o grandangolo.
    // Se si sta registrando, riusa lo stesso VideoCapture: la registrazione (persistente) continua.
    LaunchedEffect(lens, requestedFps, requestedQuality, wideActive) {
        val provider = ProcessCameraProvider.getInstance(context).await()
        providerRef = provider
        val reuse = if (recording != null) bind?.videoCapture else null
        val previousLens = bind?.lensFacing
        val previousWide = bind?.usingWide
        val wantWide = wideActive && lens == CameraSelector.LENS_FACING_BACK
        val result = bindCamera(
            provider, lifecycleOwner, previewView, lens, requestedFps, requestedQuality, reuse, wantWide
        )

        if (result.error != null && (reuse != null || wantWide)) {
            // Cambio non riuscito: torna alla configurazione precedente
            notice = if (wantWide) {
                "Fotocamera grandangolare non disponibile su questo dispositivo."
            } else {
                "Impossibile cambiare fotocamera durante la registrazione."
            }
            var changed = false
            if (reuse != null && previousLens != null && previousLens != lens) {
                lens = previousLens
                changed = true
            }
            if (wantWide) {
                wideBlocked = true
                wideActive = false
                changed = true
            }
            if (changed) return@LaunchedEffect
        }
        if (wantWide && !result.usingWide) wideBlocked = true

        // Passaggio principale <-> grandangolo: lo zoom "virtuale" deve proseguire senza reset
        val wideSwitch = previousLens == result.lensFacing &&
            previousWide != null && previousWide != result.usingWide

        bind = result
        if (!result.usingWide) {
            zoom.min = if (result.wideCamera) result.wideRatio else result.minZoom
            zoom.max = result.maxZoom
        }
        zoom.wideRatio = result.wideRatio
        if (!wideSwitch) {
            zoom.set(1f)
            zoom.shown = 1f
            pressZoom[0] = 1f
        }
        val messages = result.notices + listOfNotNull(result.error)
        if (messages.isNotEmpty()) notice = messages.joinToString("\n")
    }

    // Avvisi che spariscono da soli
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(5000)
            notice = null
        }
    }

    // Zoom fluido: insegue il target a ogni frame.
    // Lo zoom "virtuale" (< 1x = grandangolo) viene tradotto nello zoom della fotocamera in uso;
    // se il device ha un grandangolo fisico separato, il passaggio avviene sotto 0,95x / sopra 1,05x.
    LaunchedEffect(bind?.camera) {
        val b = bind ?: return@LaunchedEffect
        val cam = b.camera ?: return@LaunchedEffect
        val camState = cam.cameraInfo.zoomState.value
        val camMin = camState?.minZoomRatio ?: 1f
        val camMax = camState?.maxZoomRatio ?: 1f
        fun toCamera(v: Float): Float =
            (if (b.usingWide) v / zoom.wideRatio else v).coerceIn(camMin, camMax)

        var current = zoom.shown
        cam.cameraControl.setZoomRatio(toCamera(current))
        while (isActive) {
            withFrameNanos { }
            if (b.wideCamera && !wideBlocked) {
                if (!b.usingWide && zoom.target < 0.95f) {
                    wideActive = true
                } else if (b.usingWide && zoom.target > 1.05f) {
                    wideActive = false
                }
            }
            val diff = zoom.target - current
            if (abs(diff) > 0.002f) {
                current += diff * 0.3f
                cam.cameraControl.setZoomRatio(toCamera(current))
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

    // Si può girare la camera anche durante la ripresa
    fun flip() {
        if (bind?.videoCapture == null || photoBusy) return
        val current = bind?.lensFacing ?: lens
        wideActive = false
        lens = if (current == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
    }

    fun takePhoto() {
        val ic = bind?.imageCapture
        if (ic == null) {
            notice = "Lo scatto di foto non è disponibile con questa configurazione."
            return
        }
        if (photoBusy || recording != null) return
        photoBusy = true
        val file = File(context.cacheDir, "photo_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        ic.takePicture(
            options,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    photoBusy = false
                    onCaptured(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    photoBusy = false
                    file.delete()
                    notice = "Scatto non riuscito: ${exception.localizedMessage}"
                }
            },
        )
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun startRecording(): Boolean {
        val vc = bind?.videoCapture ?: return false
        if (recording != null) return false
        val file = File(context.cacheDir, "story_${System.currentTimeMillis()}.mp4")
        val options = FileOutputOptions.Builder(file)
            .setDurationLimitMillis(MAX_RECORDING_MS)
            .build()
        var pending = vc.output.prepareRecording(context, options)
            .asPersistentRecording() // la registrazione sopravvive al cambio fotocamera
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
                        onCaptured(file)
                    } else {
                        file.delete()
                        notice = if (event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                            "Registrazione troppo breve."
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

    /** Tocco breve sul pulsante. */
    fun onButtonTap() {
        when (mode) {
            CaptureMode.STORY -> takePhoto()
            CaptureMode.VIDEO -> if (recording != null) recording?.stop() else startRecording()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        // Livello gesti: pizzica per zoomare, doppio tap per girare la camera (anche mentre registri)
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
            val ready = current?.videoCapture != null
            val idle = ready && !isRecording
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val fpsOptions = current?.supportedFps?.takeIf { it.isNotEmpty() } ?: listOf(24, 30, 60)
                fpsOptions.forEach { f ->
                    Pill("$f fps", selected = (current?.fps ?: requestedFps) == f, enabled = idle) {
                        requestedFps = f
                    }
                }
                Spacer(Modifier.width(8.dp))
                Pill("↻ Gira", selected = false, enabled = ready && !photoBusy) { flip() }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                current?.supportedQualities?.sortedBy { qualityRank(it) }?.forEach { q ->
                    Pill(qualityLabel(q), selected = current?.quality == q, enabled = idle) {
                        requestedQuality = q
                    }
                }
            }
            notice?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        // Controlli in basso
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 16.dp),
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
            if (zoom.shown > 1.05f) {
                Text("%.1f×".format(zoom.shown), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
            }
            if (zoom.min < 0.95f) {
                // Scorciatoie grandangolo / principale (attive anche durante la registrazione)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("%.1f×".format(zoom.min), selected = zoom.shown < 0.95f) { zoom.set(zoom.min) }
                    Pill("1×", selected = zoom.shown in 0.95f..1.05f) { zoom.set(1f) }
                }
            }
            RecordButton(
                mode = mode,
                isRecording = isRecording,
                enabled = bind?.videoCapture != null && !photoBusy,
                onTap = { onButtonTap() },
                onHoldStart = { startRecording() },
                onDrag = { dy ->
                    // trascina verso l'alto = zoom in (3 ottave su 220dp)
                    zoom.set(pressZoom[0] * 2f.pow(-dy / dragRangePx * 3f))
                },
                onHoldEnd = { recording?.stop() },
            )
            Text(
                when {
                    mode == CaptureMode.STORY && isRecording -> "Rilascia per fermare · scorri in su per zoomare"
                    mode == CaptureMode.STORY -> "Tocca per la foto · tieni premuto per registrare"
                    isRecording -> "Tocca per fermare la registrazione"
                    else -> "Tocca per avviare la registrazione"
                },
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Storia", selected = mode == CaptureMode.STORY, enabled = !isRecording) {
                    mode = CaptureMode.STORY
                }
                Pill("Video", selected = mode == CaptureMode.VIDEO, enabled = !isRecording) {
                    mode = CaptureMode.VIDEO
                }
            }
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

/**
 * Pulsante di scatto/registrazione.
 *  - Modalità STORY: tocco breve = foto; pressione prolungata = video (finché tieni premuto),
 *    con trascinamento verticale per lo zoom.
 *  - Modalità VIDEO: un tocco avvia la registrazione, il tocco successivo la ferma.
 */
@Composable
private fun RecordButton(
    mode: CaptureMode,
    isRecording: Boolean,
    enabled: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Boolean,
    onDrag: (Float) -> Unit,
    onHoldEnd: () -> Unit,
) {
    val currentMode by rememberUpdatedState(mode)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentTap by rememberUpdatedState(onTap)
    val currentHoldStart by rememberUpdatedState(onHoldStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentHoldEnd by rememberUpdatedState(onHoldEnd)

    val holdLook = isRecording && mode == CaptureMode.STORY
    val outer by animateDpAsState(if (holdLook) 104.dp else 80.dp, label = "outer")
    val inner by animateDpAsState(if (isRecording) 44.dp else 62.dp, label = "inner")
    val innerShape = if (isRecording && mode == CaptureMode.VIDEO) RoundedCornerShape(10.dp) else CircleShape
    val ringColor = if (mode == CaptureMode.VIDEO) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface

    Box(
        modifier = Modifier
            .size(112.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) return@awaitEachGesture
                    down.consume()

                    if (currentMode == CaptureMode.VIDEO) {
                        val up = waitForUpOrCancellation()
                        if (up != null) {
                            up.consume()
                            currentTap()
                        }
                        return@awaitEachGesture
                    }

                    // STORY: se il dito si alza entro HOLD_MS è un tocco (foto)
                    var released = false
                    withTimeoutOrNull(HOLD_MS) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || !change.pressed) {
                                released = true
                                break
                            }
                        }
                    }
                    if (released) {
                        currentTap()
                        return@awaitEachGesture
                    }

                    // Pressione prolungata: registra finché il dito resta giù
                    if (!currentHoldStart()) return@awaitEachGesture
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
                    currentHoldEnd()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(outer).border(4.dp, ringColor, CircleShape))
        Box(Modifier.size(inner).clip(innerShape).background(Color(0xFFFF3B30)))
    }
}

@Composable
private fun Pill(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) scheme.primaryContainer else scheme.surface.copy(alpha = 0.55f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) scheme.onPrimaryContainer else scheme.onSurface,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
