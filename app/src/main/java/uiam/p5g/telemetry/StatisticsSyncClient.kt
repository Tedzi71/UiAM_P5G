package uiam.p5g.telemetry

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

class StatisticsSyncClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun sync(
        baseUrl: String,
        apiToken: String,
        deviceId: String,
        sessions: List<Pair<TestSession, List<MeasurementSample>>>,
        qoeResults: List<QoeResult>
    ): StatisticsSyncResult {
        require(apiToken.isNotBlank()) { "Set the statistics server API token in Settings." }
        val payload = JSONObject().apply {
            put("device_id", deviceId)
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

        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync")
            .header("Authorization", "Bearer $apiToken")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Statistics sync failed (${response.code}): $responseBody")
            }
            val result = JSONObject(responseBody)
            return StatisticsSyncResult(
                sessions = result.getInt("sessions"),
                samples = result.getInt("samples"),
                qoeResults = result.getInt("qoe_results")
            )
        }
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
