package com.example.storycam

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ShareUtils {
    private const val INSTAGRAM_PACKAGE = "com.instagram.android"
    private const val INSTAGRAM_STORY_ACTION = "com.instagram.share.ADD_TO_STORY"

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** Share sheet generico (Intent.ACTION_SEND). */
    fun shareGeneric(context: Context, file: File) {
        val uri = uriFor(context, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Condividi video"))
    }

    /**
     * Invia il video a Instagram Stories. Se Instagram non è installato (o l'intent non è gestito)
     * ripiega sullo share sheet generico e avvisa l'utente.
     * @return true se l'intent mirato è stato avviato.
     */
    fun shareToInstagramStory(context: Context, file: File): Boolean {
        val uri = uriFor(context, file)
        val intent = Intent(INSTAGRAM_STORY_ACTION).apply {
            setDataAndType(uri, "video/mp4")
            setPackage(INSTAGRAM_PACKAGE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val appId = context.getString(R.string.facebook_app_id)
            if (appId.isNotBlank()) putExtra("source_application", appId)
        }
        val installed = intent.resolveActivity(context.packageManager) != null
        if (installed) {
            context.grantUriPermission(INSTAGRAM_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                context.startActivity(intent)
                return true
            } catch (e: ActivityNotFoundException) {
                // cade nel fallback
            }
        }
        Toast.makeText(
            context,
            "Instagram non disponibile: scegli un'altra app dalla lista di condivisione.",
            Toast.LENGTH_LONG,
        ).show()
        shareGeneric(context, file)
        return false
    }

    /** Salva in Movies/StoryCam tramite MediaStore (nessun permesso di storage necessario da Android 10). */
    fun saveToGallery(context: Context, file: File): Boolean {
        val name = "StoryCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/StoryCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("stream nullo")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }
}
