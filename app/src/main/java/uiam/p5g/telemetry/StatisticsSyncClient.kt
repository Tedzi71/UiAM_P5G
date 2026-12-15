package uiam.p5g.telemetry

import android.os.Build
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uiam.p5g.data.model.MeasurementSample
import uiam.p5g.data.model.QoeResult
import uiam.p5g.data.model.TestSession
import java.io.IOException
import java.util.concurrent.TimeUnit

data class StatisticsSyncResult(
    val sessions: Int,
    val samples: Int,
    val qoeResults: Int
)

data class RemoteSessionState(
    val maxSampleId: Long,
    val endTime: Long,
    val name: String
)

data class RemoteSyncState(
    val sessions: Map<Long, RemoteSessionState>,
    val qoeIds: Set<Long>
)

class StatisticsSyncClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Full sync: replaces everything the server holds for this device (manual "Send statistics"). */
    fun sync(
        baseUrl: String,
        deviceId: String,
        sessions: List<Pair<TestSession, List<MeasurementSample>>>,
        qoeResults: List<QoeResult>
    ): StatisticsSyncResult = post(baseUrl, "/api/sync", buildPayload(deviceId, sessions, qoeResults))

    /** Incremental upload: upserts sessions, merges samples by id and never deletes server data. */
    fun ingest(
        baseUrl: String,
        deviceId: String,
        sessions: List<Pair<TestSession, List<MeasurementSample>>>,
        qoeResults: List<QoeResult>
    ): StatisticsSyncResult = post(baseUrl, "/api/ingest", buildPayload(deviceId, sessions, qoeResults))

    /** Asks the server what it already holds for this device. */
    fun fetchState(baseUrl: String, deviceId: String): RemoteSyncState {
        val url = "${baseUrl.trimEnd('/')}/api/sync/state".toHttpUrl().newBuilder()
            .addQueryParameter("device_id", deviceId)
            .build()
        client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Statistics state request failed (${response.code}): $body")
            }
            val json = JSONObject(body)
            val sessionsJson = json.optJSONObject("sessions") ?: JSONObject()
            val sessions = sessionsJson.keys().asSequence().associate { key ->
                val s = sessionsJson.getJSONObject(key)
                key.toLong() to RemoteSessionState(
                    maxSampleId = s.optLong("max_sample_id", 0L),
                    endTime = s.optLong("end_time", 0L),
                    name = s.optString("name", "")
                )
            }
            val qoeJson = json.optJSONArray("qoe_ids") ?: JSONArray()
            val qoeIds = (0 until qoeJson.length()).map { qoeJson.getLong(it) }.toSet()
            return RemoteSyncState(sessions, qoeIds)
        }
    }

    private fun buildPayload(
        deviceId: String,
        sessions: List<Pair<TestSession, List<MeasurementSample>>>,
        qoeResults: List<QoeResult>
    ) = JSONObject().apply {
        put("device_id", deviceId)
        put("device_info", deviceInfoJson())
        put("sessions", JSONArray().apply {
            sessions.forEach { (session, samples) ->
                put(JSONObject().apply {
                    put("session", session.toJson())
                    put("samples", JSONArray().apply {
                        samples.forEach { put(it.toJson()) }
                    })
                })
            }
        })
        put("qoe_results", JSONArray().apply {
            qoeResults.forEach { put(it.toJson()) }
        })
    }

    private fun post(baseUrl: String, path: String, payload: JSONObject): StatisticsSyncResult {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}$path")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Statistics upload failed (${response.code}): $responseBody")
            }
            val result = JSONObject(responseBody)
            return StatisticsSyncResult(
                sessions = result.getInt("sessions"),
                samples = result.getInt("samples"),
                qoeResults = result.getInt("qoe_results")
            )
        }
    }

    /** Host metadata gathered automatically so it doesn't have to be typed into the dashboard. */
    private fun deviceInfoJson() = JSONObject().apply {
        put("device_model", listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .replaceFirstChar { it.uppercase() })
        put("os_version", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        Build.getRadioVersion()?.takeIf { it.isNotBlank() }?.let { put("modem_info", it) }
    }

    private fun TestSession.toJson() = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("startTime", startTime)
        put("endTime", endTime)
        put("sampleCount", sampleCount)
        put("distanceMeters", distanceMeters)
        put("dominantNetworkType", dominantNetworkType)
        put("avgRsrp", avgRsrp)
        put("avgSinr", avgSinr)
        put("avgGatewayLatency", avgGatewayLatency)
        put("maxDlThroughput", maxDlThroughput)
        put("notes", notes)
    }

    private fun MeasurementSample.toJson() = JSONObject().apply {
        put("id", id)
        put("sessionId", sessionId)
        put("timestamp", timestamp)
        put("latitude", latitude)
        put("longitude", longitude)
        put("altitude", altitude)
        put("speedKmh", speedKmh.toDouble())
        put("accuracyMeters", accuracyMeters.toDouble())
        put("bearingDegrees", bearingDegrees.toDouble())
        put("networkType", networkType)
        put("operatorName", operatorName)
        put("mccMnc", mccMnc)
        put("nrBand", nrBand)
        put("nrArfcn", nrArfcn)
        put("nrPci", nrPci)
        put("nrNci", nrNci)
        put("nrSsRsrp", nrSsRsrp)
        put("nrSsRsrq", nrSsRsrq)
        put("nrSsSinr", nrSsSinr)
        put("lteBand", lteBand)
        put("ltePci", ltePci)
        put("lteEarfcn", lteEarfcn)
        put("lteRsrp", lteRsrp)
        put("lteRsrq", lteRsrq)
        put("lteSinr", lteSinr)
        put("gatewayIp", gatewayIp)
        put("gatewayLatencyMs", gatewayLatencyMs)
        put("gatewayJitterMs", gatewayJitterMs)
        put("packetLossPct", packetLossPct)
        put("probeMethod", probeMethod)
        put("iperfDlMbps", iperfDlMbps)
        put("iperfUlMbps", iperfUlMbps)
        put("displayRsrp", displayRsrp)
        put("displaySinr", displaySinr)
    }

    private fun QoeResult.toJson() = JSONObject().apply {
        put("id", id)
        put("timestamp", timestamp)
        put("videoId", videoId)
        put("videoName", videoName)
        put("videoResolution", videoResolution)
        put("videoFps", videoFps)
        put("videoCodec", videoCodec)
        put("sourceBitrateKbps", sourceBitrateKbps)
        put("durationSec", durationSec)
        put("streamMode", streamMode)
        put("playbackMode", playbackMode)
        put("startupDelayMs", startupDelayMs)
        put("stallCount", stallCount)
        put("totalStallMs", totalStallMs)
        put("droppedFrames", droppedFrames)
        put("totalFrames", totalFrames)
        put("avgBitrateKbps", avgBitrateKbps)
        put("subjectiveMos", subjectiveMos)
        put("estimatedMos", estimatedMos)
        put("codingImpairment", codingImpairment)
        put("initImpairment", initImpairment)
        put("stallImpairment", stallImpairment)
        put("dropImpairment", dropImpairment)
        put("networkType", networkType)
        put("nrRsrp", nrRsrp)
        put("nrSinr", nrSinr)
        put("nrBand", nrBand)
        put("timelineJson", timelineJson)
        put("notes", notes)
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
