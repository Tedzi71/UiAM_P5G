package uiam.p5g.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONObject
import uiam.p5g.data.model.MeasurementSample
import uiam.p5g.data.model.QoeResult
import uiam.p5g.data.model.TestSession
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

class ExportManager(private val context: Context) {

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    data class ExportResult(
        val isSuccess: Boolean,
        val filePath: String,
        val uri: Uri?,
        val errorMessage: String? = null
    )

    fun exportToCsv(
        session: TestSession,
        samples: List<MeasurementSample>,
        deviceId: String = ""
    ): ExportResult {
        val fileName = "P5G_Session_${session.id}_${fileDateFormat.format(Date(session.startTime))}.csv"
        return writeExportFile(fileName, "text/plain") { writer ->
            writer.write(
                "Sample_ID,Device_ID,Session_ID,Session_Name,Timestamp_Epoch,DateTime_UTC,Latitude,Longitude,Altitude_m," +
                        "Speed_kmh,Accuracy_m,Bearing_deg,Network_Type,Operator,MCC_MNC,NR_Band," +
                        "NR_ARFCN,NR_PCI,NR_NCI,SS_RSRP_dBm,SS_RSRQ_dB,SS_SINR_dB,LTE_Band,LTE_PCI," +
                        "LTE_EARFCN,LTE_RSRP_dBm,LTE_RSRQ_dB,LTE_SINR_dB,Gateway_IP,Gateway_Latency_ms," +
                        "Gateway_Jitter_ms,Packet_Loss_pct,Probe_Method,iperf_DL_Mbps,iperf_UL_Mbps\n"
            )

            val safeSessionName = session.name.replace("\"", "\"\"")
            val safeDeviceId = deviceId.replace("\"", "\"\"")

            for ((index, s) in samples.withIndex()) {
                val dateStr = dateFormat.format(Date(s.timestamp))
                val hasValidGps = s.accuracyMeters in 0.01f..15.0f &&
                        !(index == 0 && s.speedKmh > 80.0f) &&
                        (abs(s.latitude) > 0.1 || abs(s.longitude) > 0.1)

                val latStr = if (hasValidGps) s.latitude.toString() else ""
                val lonStr = if (hasValidGps) s.longitude.toString() else ""
                val nrPciStr = if (s.nrPci >= 0) s.nrPci.toString() else ""
                val nrRsrpStr = if (s.nrSsRsrp in -139..-20) s.nrSsRsrp.toString() else ""
                val nrRsrqStr = if (s.nrSsRsrq in -39..0) s.nrSsRsrq.toString() else ""
                val nrSinrStr = if (s.nrSsSinr in -22..60) s.nrSsSinr.toString() else ""
                val ltePciStr = if (s.ltePci >= 0) s.ltePci.toString() else ""
                val lteRsrpStr = if (s.lteRsrp in -139..-20) s.lteRsrp.toString() else ""
                val lteRsrqStr = if (s.lteRsrq in -39..0) s.lteRsrq.toString() else ""
                val lteSinrStr = if (s.lteSinr in -22..60) s.lteSinr.toString() else ""

                val hasPing = s.gatewayLatencyMs > 0.0 && s.packetLossPct < 100.0 && s.probeMethod != "Pending"
                val latMsStr = if (hasPing) s.gatewayLatencyMs.toString() else ""
                val jitMsStr = if (hasPing) s.gatewayJitterMs.toString() else ""
                val dlStr = if (s.iperfDlMbps > 0.0) s.iperfDlMbps.toString() else ""
                val ulStr = if (s.iperfUlMbps > 0.0) s.iperfUlMbps.toString() else ""

                writer.write(
                    "${s.id},\"$safeDeviceId\",${s.sessionId},\"$safeSessionName\",${s.timestamp},$dateStr,$latStr,$lonStr,${s.altitude}," +
                            "${s.speedKmh},${s.accuracyMeters},${s.bearingDegrees},${s.networkType},\"${s.operatorName}\"," +
                            "${s.mccMnc},${s.nrBand},${s.nrArfcn},$nrPciStr,${s.nrNci},$nrRsrpStr,$nrRsrqStr," +
                            "$nrSinrStr,${s.lteBand},$ltePciStr,${s.lteEarfcn},$lteRsrpStr,$lteRsrqStr," +
                            "$lteSinrStr,${s.gatewayIp},$latMsStr,$jitMsStr,${s.packetLossPct}," +
                            "${s.probeMethod},$dlStr,$ulStr\n"
                )
            }
        }
    }

    fun exportToGeoJson(session: TestSession, samples: List<MeasurementSample>): ExportResult {
        val fileName = "P5G_Session_${session.id}_${fileDateFormat.format(Date(session.startTime))}.geojson"
        return writeExportFile(fileName, "text/plain") { writer ->
            writer.write("{\n  \"type\": \"FeatureCollection\",\n")
            writer.write("  \"properties\": {\n")
            writer.write("    \"sessionId\": ${session.id},\n")
            writer.write("    \"sessionName\": \"${session.name}\",\n")
            writer.write("    \"startTime\": \"${dateFormat.format(Date(session.startTime))}\",\n")
            writer.write("    \"sampleCount\": ${samples.size},\n")
            writer.write("    \"dominantNetwork\": \"${session.dominantNetworkType}\"\n")
            writer.write("  },\n")
            writer.write("  \"features\": [\n")

            samples.forEachIndexed { index, s ->
                val isLast = index == samples.size - 1
                val dateStr = dateFormat.format(Date(s.timestamp))
                writer.write("    {\n")
                writer.write("      \"type\": \"Feature\",\n")
                writer.write("      \"geometry\": {\n")
                writer.write("        \"type\": \"Point\",\n")
                writer.write("        \"coordinates\": [${s.longitude}, ${s.latitude}, ${s.altitude}]\n")
                writer.write("      },\n")
                writer.write("      \"properties\": {\n")
                writer.write("        \"sampleId\": ${s.id},\n")
                writer.write("        \"timestamp\": \"$dateStr\",\n")
                writer.write("        \"speedKmh\": ${s.speedKmh},\n")
                writer.write("        \"accuracyM\": ${s.accuracyMeters},\n")
                writer.write("        \"networkType\": \"${s.networkType}\",\n")
                writer.write("        \"operator\": \"${s.operatorName}\",\n")
                writer.write("        \"nrBand\": \"${s.nrBand}\",\n")
                writer.write("        \"nrArfcn\": ${s.nrArfcn},\n")
                writer.write("        \"nrPci\": ${s.nrPci},\n")
                writer.write("        \"nrNci\": ${s.nrNci},\n")
                writer.write("        \"ssRsrp\": ${s.nrSsRsrp},\n")
                writer.write("        \"ssRsrq\": ${s.nrSsRsrq},\n")
                writer.write("        \"ssSinr\": ${s.nrSsSinr},\n")
                writer.write("        \"lteRsrp\": ${s.lteRsrp},\n")
                writer.write("        \"displayRsrp\": ${s.displayRsrp},\n")
                writer.write("        \"displaySinr\": ${s.displaySinr},\n")
                writer.write("        \"gatewayIp\": \"${s.gatewayIp}\",\n")
                writer.write("        \"gatewayLatencyMs\": ${s.gatewayLatencyMs},\n")
                writer.write("        \"gatewayJitterMs\": ${s.gatewayJitterMs},\n")
                writer.write("        \"packetLossPct\": ${s.packetLossPct},\n")
                writer.write("        \"probeMethod\": \"${s.probeMethod}\",\n")
                writer.write("        \"iperfDlMbps\": ${s.iperfDlMbps},\n")
                writer.write("        \"iperfUlMbps\": ${s.iperfUlMbps}\n")
                writer.write("      }\n")
                writer.write("    }${if (isLast) "" else ","}\n")
            }

            writer.write("  ]\n}\n")
        }
    }

    fun createShareIntent(uri: Uri, mimeType: String): Intent {
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun writeExportFile(
        fileName: String,
        mimeType: String,
        writeContent: (Writer) -> Unit
    ): ExportResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/P5G_Logs")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            var insertedUri: Uri? = null
            return try {
                insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                    ?: return ExportResult(false, "", null, "Failed to create file in Downloads/P5G_Logs")

                resolver.openOutputStream(insertedUri)?.use { os ->
                    BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8)).use { writer ->
                        writeContent(writer)
                        writer.flush()
                    }
                } ?: return ExportResult(false, "", null, "Failed to open output stream")

                contentValues.clear()
                contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(insertedUri, contentValues, null, null)

                ExportResult(true, "${Environment.DIRECTORY_DOWNLOADS}/P5G_Logs/$fileName", insertedUri)
            } catch (e: Exception) {
                insertedUri?.let {
                    try {
                        resolver.delete(it, null, null)
                    } catch (_: Exception) {}
                }
                ExportResult(false, "", null, e.message)
            }
        }

        return try {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val p5gDir = File(downloadsDir, "P5G_Logs").apply { mkdirs() }
            val file = File(p5gDir, fileName)
            FileWriter(file).use { writer ->
                writeContent(writer)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            ExportResult(true, file.absolutePath, uri)
        } catch (e: Exception) {
            ExportResult(false, "", null, e.message)
        }
    }

    fun exportQoeResultToJson(result: QoeResult): ExportResult {
        val fileName = "P5G_QoE_${result.id}_${fileDateFormat.format(Date(result.timestamp))}.json"
        return writeExportFile(fileName, "application/json") { writer ->
            val root = JSONObject().apply {
                put("qoe_test_id", result.id)
                put("timestamp_epoch", result.timestamp)
                put("datetime_utc", dateFormat.format(Date(result.timestamp)))
                put("location", JSONObject().apply {
                    put("latitude", result.latitude)
                    put("longitude", result.longitude)
                })
                put("video_params", JSONObject().apply {
                    put("video_id", result.videoId)
                    put("name", result.videoName)
                    put("resolution", result.videoResolution)
                    put("fps", result.videoFps)
                    put("codec", result.videoCodec)
                    put("source_bitrate_kbps", result.sourceBitrateKbps)
                    put("duration_sec", result.durationSec)
                })
                put("streaming_params", JSONObject().apply {
                    put("stream_mode", result.streamMode)
                    put("playback_mode", result.playbackMode)
                })
                put("mos_assessment", JSONObject().apply {
                    put("subjective_mos", result.subjectiveMos)
                    put("estimated_mos", result.estimatedMos)
                    put("impairments", JSONObject().apply {
                        put("coding", result.codingImpairment)
                        put("init_delay", result.initImpairment)
                        put("stalls", result.stallImpairment)
                        put("frame_drops", result.dropImpairment)
                    })
                    put("notes", result.notes)
                })
                put("stream_summary", JSONObject().apply {
                    put("startup_delay_ms", result.startupDelayMs)
                    put("stall_count", result.stallCount)
                    put("total_stall_ms", result.totalStallMs)
                    put("dropped_frames", result.droppedFrames)
                    put("total_frames", result.totalFrames)
                    put("avg_bitrate_kbps", result.avgBitrateKbps)
                })
                put("radio_snapshot", JSONObject().apply {
                    put("network_type", result.networkType)
                    put("nr_band", result.nrBand)
                    put("nr_ss_rsrp_dbm", result.nrRsrp)
                    put("nr_ss_sinr_db", result.nrSinr)
                })
                val timelineObj = try {
                    JSONObject(result.timelineJson)
                } catch (_: Exception) {
                    JSONObject()
                }
                put("telemetry", timelineObj)
            }
            writer.write(root.toString(2))
        }
    }

    fun exportQoeResultToCsv(result: QoeResult, deviceId: String = ""): ExportResult {
        val fileName = "P5G_QoE_${result.id}_${fileDateFormat.format(Date(result.timestamp))}.csv"
        return exportQoeListToCsv(fileName, listOf(result), deviceId)
    }

    fun exportAllQoeToCsv(results: List<QoeResult>, deviceId: String = ""): ExportResult {
        val fileName = "P5G_QoE_All_${fileDateFormat.format(Date())}.csv"
        return exportQoeListToCsv(fileName, results, deviceId)
    }

    private fun exportQoeListToCsv(
        fileName: String,
        results: List<QoeResult>,
        deviceId: String = ""
    ): ExportResult {
        return writeExportFile(fileName, "text/plain") { writer ->
            writer.write(
                "QoE_ID,Device_ID,Timestamp_Epoch,DateTime_UTC,Latitude,Longitude,Video_ID,Video_Name,Resolution,FPS,Codec," +
                        "Source_Bitrate_kbps,Duration_s,Stream_Mode,Playback_Mode,Startup_Delay_ms," +
                        "Stall_Count,Total_Stall_ms,Dropped_Frames,Total_Frames,Avg_Bitrate_kbps," +
                        "Subjective_MOS,Estimated_MOS,I_Coding,I_Init,I_Stall,I_Drop," +
                        "Network_Type,NR_Band,NR_SS_RSRP_dBm,NR_SS_SINR_dB,Notes\n"
            )
            val safeDeviceId = deviceId.replace("\"", "\"\"")
            for (r in results) {
                val dateStr = dateFormat.format(Date(r.timestamp))
                val safeNotes = r.notes.replace("\"", "\"\"")
                val safeName = r.videoName.replace("\"", "\"\"")
                val latStr = if (abs(r.latitude) > 0.1) r.latitude.toString() else ""
                val lonStr = if (abs(r.longitude) > 0.1) r.longitude.toString() else ""
                val rsrpStr = if (r.nrRsrp in -139..-20) r.nrRsrp.toString() else ""
                val sinrStr = if (r.nrSinr in -22..60) r.nrSinr.toString() else ""

                writer.write(
                    "${r.id},\"$safeDeviceId\",${r.timestamp},$dateStr,$latStr,$lonStr,${r.videoId},\"$safeName\",${r.videoResolution}," +
                            "${r.videoFps},${r.videoCodec},${r.sourceBitrateKbps},${r.durationSec}," +
                            "${r.streamMode},${r.playbackMode},${r.startupDelayMs},${r.stallCount}," +
                            "${r.totalStallMs},${r.droppedFrames},${r.totalFrames},${r.avgBitrateKbps}," +
                            "${r.subjectiveMos},${String.format(Locale.US, "%.2f", r.estimatedMos)}," +
                            "${String.format(Locale.US, "%.3f", r.codingImpairment)}," +
                            "${String.format(Locale.US, "%.3f", r.initImpairment)}," +
                            "${String.format(Locale.US, "%.3f", r.stallImpairment)}," +
                            "${String.format(Locale.US, "%.3f", r.dropImpairment)}," +
                            "${r.networkType},${r.nrBand},$rsrpStr,$sinrStr,\"$safeNotes\"\n"
                )
            }
        }
    }
}