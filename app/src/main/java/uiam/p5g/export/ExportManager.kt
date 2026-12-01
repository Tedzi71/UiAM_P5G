package uiam.p5g.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import uiam.p5g.data.model.MeasurementSample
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

    fun exportToCsv(session: TestSession, samples: List<MeasurementSample>): ExportResult {
        val fileName = "P5G_Session_${session.id}_${fileDateFormat.format(Date(session.startTime))}.csv"
        return writeExportFile(fileName, "text/plain") { writer ->
            writer.write(
                "Sample_ID,Session_ID,Timestamp_Epoch,DateTime_UTC,Latitude,Longitude,Altitude_m," +
                        "Speed_kmh,Accuracy_m,Bearing_deg,Network_Type,Operator,MCC_MNC,NR_Band," +
                        "NR_ARFCN,NR_PCI,NR_NCI,SS_RSRP_dBm,SS_RSRQ_dB,SS_SINR_dB,LTE_Band,LTE_PCI," +
                        "LTE_EARFCN,LTE_RSRP_dBm,LTE_RSRQ_dB,LTE_SINR_dB,Gateway_IP,Gateway_Latency_ms," +
                        "Gateway_Jitter_ms,Packet_Loss_pct,Probe_Method,iperf_DL_Mbps,iperf_UL_Mbps\n"
            )

            for (s in samples) {
                val dateStr = dateFormat.format(Date(s.timestamp))
                writer.write(
                    "${s.id},${s.sessionId},${s.timestamp},$dateStr,${s.latitude},${s.longitude},${s.altitude}," +
                            "${s.speedKmh},${s.accuracyMeters},${s.bearingDegrees},${s.networkType},\"${s.operatorName}\"," +
                            "${s.mccMnc},${s.nrBand},${s.nrArfcn},${s.nrPci},${s.nrNci},${s.nrSsRsrp},${s.nrSsRsrq}," +
                            "${s.nrSsSinr},${s.lteBand},${s.ltePci},${s.lteEarfcn},${s.lteRsrp},${s.lteRsrq}," +
                            "${s.lteSinr},${s.gatewayIp},${s.gatewayLatencyMs},${s.gatewayJitterMs},${s.packetLossPct}," +
                            "${s.probeMethod},${s.iperfDlMbps},${s.iperfUlMbps}\n"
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
}
