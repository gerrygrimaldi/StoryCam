package com.example.storycam

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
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

    fun isPhoto(file: File): Boolean = file.extension.equals("jpg", ignoreCase = true)

    private fun mimeOf(file: File) = if (isPhoto(file)) "image/jpeg" else "video/mp4"

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** Share sheet generico (Intent.ACTION_SEND), per foto o video. */
    fun shareGeneric(context: Context, file: File) {
        val uri = uriFor(context, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeOf(file)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Condividi"))
    }

    /**
     * Invia la foto/il video a Instagram Stories. Se Instagram non è installato (o l'intent non è
     * gestito) ripiega sullo share sheet generico e avvisa l'utente.
     * @return true se l'intent mirato è stato avviato.
     */
    fun shareToInstagramStory(context: Context, file: File): Boolean {
        val uri = uriFor(context, file)
        val intent = Intent(INSTAGRAM_STORY_ACTION).apply {
            setDataAndType(uri, mimeOf(file))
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

    /** Su Android 6-9 per scrivere nella galleria serve il permesso di storage (richiesto a runtime). */
    fun needsLegacyStoragePermission(): Boolean = Build.VERSION.SDK_INT in 23..28

    /** Salva in Pictures/StoryCam (foto) o Movies/StoryCam (video). */
    fun saveToGallery(context: Context, file: File): Boolean {
        val photo = isPhoto(file)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "StoryCam_$stamp." + if (photo) "jpg" else "mp4"
        val dir = if (photo) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(context, file, name, dir, photo)
        } else {
            saveLegacy(context, file, name, dir)
        }
    }

    /** Android 10+: MediaStore, nessun permesso necessario. */
    private fun saveWithMediaStore(
        context: Context,
        file: File,
        name: String,
        dir: String,
        photo: Boolean,
    ): Boolean {
        val collection = if (photo) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(file))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/StoryCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("stream nullo")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    /** Android 5-9: copia nella cartella pubblica e avvisa la galleria (richiede WRITE_EXTERNAL_STORAGE). */
    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, file: File, name: String, dir: String): Boolean {
        return try {
            val folder = File(Environment.getExternalStoragePublicDirectory(dir), "StoryCam")
            if (!folder.exists() && !folder.mkdirs()) return false
            val dest = File(folder, name)
            file.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(dest.absolutePath),
                arrayOf(mimeOf(file)),
                null,
            )
            true
        } catch (e: Exception) {
            false
        }
    }
}
