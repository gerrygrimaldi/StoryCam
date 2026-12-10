package com.example.storycam

import android.hardware.camera2.CameraCharacteristics
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner

/** Risultato del binding: contiene i valori EFFETTIVI dopo gli eventuali fallback. */
data class BindResult(
    val camera: Camera? = null,
    val videoCapture: VideoCapture<Recorder>? = null,
    val imageCapture: ImageCapture? = null,
    val lensFacing: Int = CameraSelector.LENS_FACING_BACK,
    val supportedFps: List<Int> = emptyList(),
    val fps: Int = 30,
    val supportedQualities: List<Quality> = emptyList(),
    val quality: Quality? = null,
    val notices: List<String> = emptyList(),
    val error: String? = null,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
)

fun qualityLabel(q: Quality): String = when (q) {
    Quality.UHD -> "4K"
    Quality.FHD -> "1080p"
    Quality.HD -> "720p"
    Quality.SD -> "480p"
    else -> q.toString()
}

private fun lensName(lens: Int) =
    if (lens == CameraSelector.LENS_FACING_BACK) "posteriore" else "anteriore"

/**
 * Collega Preview + VideoCapture + ImageCapture al lifecycle gestendo in modo "graceful":
 *  - fotocamera richiesta non disponibile  -> usa l'altra e avvisa
 *  - qualità non supportata                -> scala alla più vicina e avvisa
 *  - FPS non supportati                    -> usa il valore supportato più vicino e avvisa
 *  - combinazione non accettata dal device -> riprova senza target FPS e, se serve, senza foto
 *
 * Se [existingVideoCapture] è valorizzato (cambio fotocamera DURANTE una registrazione
 * "persistente") viene riutilizzata la stessa istanza di VideoCapture/Recorder, così la
 * registrazione prosegue sulla nuova fotocamera.
 */
@OptIn(ExperimentalCamera2Interop::class)
fun bindCamera(
    provider: ProcessCameraProvider,
    owner: LifecycleOwner,
    previewView: PreviewView,
    requestedLens: Int,
    requestedFps: Int,
    requestedQuality: Quality,
    existingVideoCapture: VideoCapture<Recorder>? = null,
): BindResult {
    val notices = mutableListOf<String>()
    fun fail(msg: String) = BindResult(lensFacing = requestedLens, error = msg)
    fun selectorFor(lens: Int) = CameraSelector.Builder().requireLensFacing(lens).build()
    fun available(sel: CameraSelector) = try {
        provider.hasCamera(sel)
    } catch (e: CameraInfoUnavailableException) {
        false
    }

    // 1) Selezione fotocamera con fallback
    var lens = requestedLens
    if (!available(selectorFor(lens))) {
        val other = if (lens == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        if (available(selectorFor(other))) {
            notices += "La fotocamera ${lensName(lens)} non è disponibile: uso quella ${lensName(other)}."
            lens = other
        } else {
            return fail("Nessuna fotocamera disponibile su questo dispositivo.")
        }
    }
    val selector = selectorFor(lens)
    val info = selector.filter(provider.availableCameraInfos).firstOrNull()
        ?: return fail("Impossibile leggere le caratteristiche della fotocamera.")

    // 2) Qualità video supportate + fallback
    val known = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
    val qualities = QualitySelector.getSupportedQualities(info).filter { it in known }
    if (qualities.isEmpty()) return fail("Questa fotocamera non supporta la registrazione video.")
    val quality = if (requestedQuality in qualities) {
        requestedQuality
    } else {
        known.dropWhile { it != requestedQuality }.firstOrNull { it in qualities } ?: qualities.first()
    }
    if (existingVideoCapture == null && quality != requestedQuality) {
        notices += "${qualityLabel(requestedQuality)} non supportato: uso ${qualityLabel(quality)}."
    }

    // 3) FPS supportati (range AE di Camera2) + fallback
    val ranges: List<Range<Int>> = Camera2CameraInfo.from(info)
        .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        ?.toList().orEmpty()
    val supportedFps = listOf(24, 30, 60)
        .filter { f -> ranges.any { f >= it.lower && f <= it.upper } }
        .ifEmpty { listOf(30) }
    val fps = if (requestedFps in supportedFps) {
        requestedFps
    } else {
        supportedFps.filter { it <= requestedFps }.maxOrNull() ?: supportedFps.first()
    }
    if (existingVideoCapture == null && fps != requestedFps) {
        notices += "$requestedFps fps non supportati da questa fotocamera: uso $fps fps."
    }
    fun rangeFor(f: Int): Range<Int>? =
        ranges.firstOrNull { it.lower == f && it.upper == f }
            ?: ranges.filter { f >= it.lower && f <= it.upper }.minByOrNull { it.upper - it.lower }

    fun tryBind(
        fpsRange: Range<Int>?,
        withImage: Boolean,
    ): Triple<Camera, VideoCapture<Recorder>, ImageCapture?> {
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val videoCapture = existingVideoCapture ?: run {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))
                )
                .build()
            val builder = VideoCapture.Builder(recorder)
            if (fpsRange != null) builder.setTargetFrameRate(fpsRange)
            builder.build()
        }
        val imageCapture = if (withImage) {
            ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
        } else {
            null
        }

        val group = UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(videoCapture)
            .apply {
                imageCapture?.let { addUseCase(it) }
                previewView.viewPort?.let { setViewPort(it) } // anteprima = inquadratura di video e foto
            }
            .build()

        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, selector, group)
        return Triple(camera, videoCapture, imageCapture)
    }

    // Tentativi in ordine: (fps + foto) -> (default + foto) -> (default, senza foto)
    val attempts: List<Pair<Range<Int>?, Boolean>> =
        listOf(rangeFor(fps) to true, null to true, null to false).distinct()

    var bound: Triple<Camera, VideoCapture<Recorder>, ImageCapture?>? = null
    var usedIndex = -1
    var lastError: Exception? = null
    for ((i, attempt) in attempts.withIndex()) {
        try {
            bound = tryBind(attempt.first, attempt.second)
            usedIndex = i
            break
        } catch (e: Exception) {
            lastError = e
        }
    }
    val result = bound
        ?: return fail("Impossibile avviare la fotocamera: ${lastError?.localizedMessage}")
    val usedRange = attempts[usedIndex].first
    val usedImage = attempts[usedIndex].second

    var finalFps = fps
    if (existingVideoCapture == null && attempts.first().first != null && usedRange == null) {
        notices += "Impossibile usare $fps fps a ${qualityLabel(quality)}: uso l'impostazione predefinita del dispositivo."
        finalFps = if (30 in supportedFps) 30 else supportedFps.first()
    }
    if (!usedImage) {
        notices += "Con questa configurazione il dispositivo non supporta anche lo scatto di foto: resta attiva solo la registrazione."
    }

    val zoomState = result.first.cameraInfo.zoomState.value
    return BindResult(
        camera = result.first,
        videoCapture = result.second,
        imageCapture = result.third,
        lensFacing = lens,
        supportedFps = supportedFps,
        fps = finalFps,
        supportedQualities = qualities,
        quality = quality,
        notices = notices,
        minZoom = zoomState?.minZoomRatio ?: 1f,
        maxZoom = zoomState?.maxZoomRatio ?: 1f,
    )
}
