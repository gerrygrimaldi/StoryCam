package com.example.storycam

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        cleanOldRecordings()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                App()
            }
        }
    }

    /** Elimina dalla cache foto e video più vecchi di 24 ore. */
    private fun cleanOldRecordings() {
        val limit = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        cacheDir.listFiles { f ->
            (f.name.startsWith("story_") && f.name.endsWith(".mp4")) ||
                (f.name.startsWith("photo_") && f.name.endsWith(".jpg"))
        }
            ?.filter { it.lastModified() < limit }
            ?.forEach { it.delete() }
    }
}

@Composable
private fun App() {
    var path by rememberSaveable { mutableStateOf<String?>(null) }
    val file = path?.let { File(it) }?.takeIf { it.exists() }

    if (file == null) {
        CameraScreen(onCaptured = { path = it.absolutePath })
    } else {
        // "Rifai": scarta foto/video e torna alla camera
        val retake = {
            file.delete()
            path = null
        }
        BackHandler(onBack = retake)
        ReviewScreen(file = file, onRetake = retake)
    }
}
