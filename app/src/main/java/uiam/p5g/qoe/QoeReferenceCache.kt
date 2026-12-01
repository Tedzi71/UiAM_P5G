package uiam.p5g.qoe

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

class QoeReferenceCache(context: Context) {

    private val cacheDir: File = File(context.filesDir, "qoe_refs").apply { mkdirs() }

    fun getLocalRefFile(videoId: String): File = File(cacheDir, "$videoId.mp4")

    fun hasLocalRef(videoId: String): Boolean {
        val f = getLocalRefFile(videoId)
        return f.exists() && f.length() > 0L
    }

    fun saveFromUri(videoId: String, uri: Uri, contentResolver: ContentResolver): File {
        val dest = getLocalRefFile(videoId)
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        return dest
    }

    fun deleteLocalRef(videoId: String): Boolean {
        val f = getLocalRefFile(videoId)
        return if (f.exists()) f.delete() else false
    }

    fun getCacheSizeBytes(): Long {
        return cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
    }
}
