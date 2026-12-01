package uiam.p5g.qoe

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ServerHealth(
    val isReachable: Boolean,
    val nvencAvailable: Boolean = false,
    val error: String? = null
)

data class ServerVideo(
    val id: String,
    val filename: String,
    val sizeBytes: Long,
    val uploadedAt: Long,
    val status: String, // "processing", "ready", "error"
    val error: String?,
    val width: Int,
    val height: Int,
    val fps: Double,
    val codec: String,
    val bitrateKbps: Int,
    val durationSec: Double,
    val abrUrl: String,
    val sourceUrl: String,
    val downloadUrl: String
) {
    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}x${height}" else "Unknown"
}

class QoeApiClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    fun checkHealth(baseUrl: String): ServerHealth {
        val cleanUrl = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$cleanUrl/health").get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return ServerHealth(false, error = "HTTP ${resp.code}")
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                ServerHealth(
                    isReachable = json.optString("status") == "ok",
                    nvencAvailable = json.optBoolean("nvenc_available", false)
                )
            }
        } catch (e: Exception) {
            ServerHealth(false, error = e.message ?: "Connection failed")
        }
    }

    fun listVideos(baseUrl: String): List<ServerVideo> {
        val cleanUrl = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$cleanUrl/api/videos").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string() ?: "{}")
            val arr = json.optJSONArray("videos") ?: return emptyList()
            val list = mutableListOf<ServerVideo>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(parseVideo(obj))
            }
            return list
        }
    }

    fun uploadVideo(
        baseUrl: String,
        uri: Uri,
        contentResolver: ContentResolver,
        onProgress: (Int) -> Unit
    ): ServerVideo {
        val cleanUrl = baseUrl.trimEnd('/')
        var fileName = "video_${System.currentTimeMillis()}.mp4"
        var fileSize = -1L

        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) fileName = cursor.getString(nameIdx) ?: fileName
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) fileSize = cursor.getLong(sizeIdx)
            }
        }

        val mime = contentResolver.getType(uri) ?: "video/mp4"
        val streamingBody = object : RequestBody() {
            override fun contentType() = mime.toMediaTypeOrNull()
            override fun contentLength() = fileSize
            override fun writeTo(sink: BufferedSink) {
                contentResolver.openInputStream(uri)?.use { input ->
                    val source = input.source()
                    var totalRead = 0L
                    var read: Long
                    val buf = okio.Buffer()
                    while (source.read(buf, 64 * 1024L).also { read = it } != -1L) {
                        sink.write(buf, read)
                        totalRead += read
                        if (fileSize > 0) {
                            onProgress(((totalRead * 100) / fileSize).toInt().coerceIn(0, 100))
                        }
                    }
                } ?: throw IOException("Cannot open selected video URI")
            }
        }

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, streamingBody)
            .build()

        val req = Request.Builder()
            .url("$cleanUrl/api/videos/upload")
            .post(multipart)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string() ?: ""
                throw IOException("Upload failed (HTTP ${resp.code}): $errBody")
            }
            val json = JSONObject(resp.body?.string() ?: "{}")
            return parseVideo(json)
        }
    }

    fun downloadVideo(
        baseUrl: String,
        videoId: String,
        destFile: File,
        onProgress: (Int) -> Unit
    ) {
        val cleanUrl = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$cleanUrl/api/videos/$videoId/download").get().build()
        val tmpFile = File(destFile.parentFile, "${destFile.name}.part")
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Download failed (HTTP ${resp.code})")
            val body = resp.body ?: throw IOException("Empty response body")
            val totalBytes = body.contentLength()
            var downloaded = 0L
            body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            onProgress(((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }

    fun deleteVideo(baseUrl: String, videoId: String) {
        val cleanUrl = baseUrl.trimEnd('/')
        val req = Request.Builder().url("$cleanUrl/api/videos/$videoId").delete().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Delete failed (HTTP ${resp.code})")
        }
    }

    private fun parseVideo(obj: JSONObject): ServerVideo {
        return ServerVideo(
            id = obj.getString("id"),
            filename = obj.getString("filename"),
            sizeBytes = obj.optLong("size_bytes", 0L),
            uploadedAt = obj.optLong("uploaded_at", 0L),
            status = obj.optString("status", "unknown"),
            error = if (obj.isNull("error")) null else obj.optString("error"),
            width = obj.optInt("width", 0),
            height = obj.optInt("height", 0),
            fps = obj.optDouble("fps", 30.0),
            codec = obj.optString("codec", ""),
            bitrateKbps = obj.optInt("bitrate_kbps", 0),
            durationSec = obj.optDouble("duration_sec", 0.0),
            abrUrl = obj.optString("abr_url", ""),
            sourceUrl = obj.optString("source_url", ""),
            downloadUrl = obj.optString("download_url", "")
        )
    }
}
