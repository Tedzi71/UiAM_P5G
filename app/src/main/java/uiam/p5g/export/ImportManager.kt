package uiam.p5g.export

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import uiam.p5g.data.db.DatabaseManager
import uiam.p5g.data.model.MeasurementSample
import uiam.p5g.data.model.QoeResult
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class ImportManager(private val context: Context) {

    data class ImportResult(
        val isSuccess: Boolean,
        val isQoe: Boolean = false,
        val importedName: String = "",
        val recordCount: Int = 0,
        val errorMessage: String? = null
    )

    data class ParsedQosImport(
        val sessionName: String,
        val startTime: Long,
        val endTime: Long,
        val dominantNetwork: String,
        val samples: List<MeasurementSample>
    )

    private val utcFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun importFromUri(uri: Uri, dbManager: DatabaseManager): ImportResult {
        return try {
            val fileName = resolveFileName(uri)
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                it.readText()
            } ?: return ImportResult(false, errorMessage = "Cannot open selected file")

            val trimmed = content.trimStart()
            if (trimmed.isEmpty()) {
                return ImportResult(false, errorMessage = "Selected file is empty")
            }

            if (trimmed.startsWith("{")) {
                val root = JSONObject(trimmed)
                return when {
                    root.has("qoe_test_id") || root.has("video_params") -> {
                        val qoe = parseQoeJson(root)
                        dbManager.insertQoeResult(qoe)
                        ImportResult(true, isQoe = true, importedName = qoe.videoName, recordCount = 1)
                    }
                    root.optString("type") == "FeatureCollection" || root.has("features") -> {
                        val parsed = parseGeoJson(root, fallbackName = stripExt(fileName))
                        dbManager.insertImportedSession(
                            name = parsed.sessionName,
                            startTime = parsed.startTime,
                            endTime = parsed.endTime,
                            dominantNet = parsed.dominantNetwork,
                            notes = "Imported from GeoJSON ($fileName)",
                                                        samples = parsed.samples
                        )
                        ImportResult(
                            true,
                            isQoe = false,
                            importedName = parsed.sessionName,
                            recordCount = parsed.samples.size
                        )
                    }
                    else -> ImportResult(false, errorMessage = "Unrecognized JSON structure")
                }
            }

            // CSV path
            val lines = trimmed.lines().filter { it.isNotBlank() }
            if (lines.size < 2) {
                return ImportResult(false, errorMessage = "CSV has no data rows")
            }
            val header = parseCsvLine(lines.first()).map { it.trim().removePrefix("\uFEFF") }
            if (header.contains("QoE_ID") || header.contains("Estimated_MOS") || header.contains("Video_Name")) {
                val qoeList = parseQoeCsv(lines)
                for (q in qoeList) {
                    dbManager.insertQoeResult(q)
                }
                ImportResult(
                    true,
                    isQoe = true,
                    importedName = fileName,
                    recordCount = qoeList.size
                )
            } else if (header.contains("Sample_ID") || header.contains("Latitude")) {
                val parsed = parseQosCsv(lines, fallbackName = stripExt(fileName))
                dbManager.insertImportedSession(
                    name = parsed.sessionName,
                    startTime = parsed.startTime,
                    endTime = parsed.endTime,
                    dominantNet = parsed.dominantNetwork,
                    notes = "Imported from CSV ($fileName)",
                                                samples = parsed.samples
                )
                ImportResult(
                    true,
                    isQoe = false,
                    importedName = parsed.sessionName,
                    recordCount = parsed.samples.size
                )
            } else {
                ImportResult(false, errorMessage = "Unrecognized CSV header")
            }
        } catch (e: Exception) {
            ImportResult(false, errorMessage = e.message ?: "Import failed")
        }
    }

    internal fun parseGeoJson(root: JSONObject, fallbackName: String): ParsedQosImport {
        val props = root.optJSONObject("properties")
        val sessionName = props?.optString("sessionName")?.takeIf { it.isNotBlank() } ?: fallbackName
        val dominantNetProp = props?.optString("dominantNetwork")?.takeIf { it.isNotBlank() }

        val features = root.optJSONArray("features")
        ?: throw IllegalArgumentException("GeoJSON missing features array")

        val samples = mutableListOf<MeasurementSample>()
        for (i in 0 until features.length()) {
            val feat = features.getJSONObject(i)
            val geom = feat.optJSONObject("geometry")
            val coords = geom?.optJSONArray("coordinates")
            val lon = coords?.optDouble(0, 0.0) ?: 0.0
            val lat = coords?.optDouble(1, 0.0) ?: 0.0
            val alt = coords?.optDouble(2, 0.0) ?: 0.0

            val p = feat.optJSONObject("properties") ?: JSONObject()
            val ts = parseUtcTimestamp(p.optString("timestamp", ""))
            val netType = p.optString("networkType", "UNKNOWN")

            samples.add(
                MeasurementSample(
                    sessionId = 0L,
                    timestamp = ts,
                    latitude = lat,
                    longitude = lon,
                    altitude = alt,
                    speedKmh = p.optDouble("speedKmh", 0.0).toFloat(),
                                  accuracyMeters = p.optDouble("accuracyM", 0.0).toFloat(),
                                  networkType = netType,
                                  operatorName = p.optString("operator", ""),
                                  nrBand = p.optString("nrBand", ""),
                                  nrArfcn = p.optInt("nrArfcn", 0),
                                  nrPci = p.optInt("nrPci", -1),
                                  nrNci = p.optLong("nrNci", -1L),
                                  nrSsRsrp = p.optInt("ssRsrp", -140),
                                  nrSsRsrq = p.optInt("ssRsrq", -40),
                                  nrSsSinr = p.optInt("ssSinr", -23),
                                  lteRsrp = p.optInt("lteRsrp", -140),
                                  gatewayIp = p.optString("gatewayIp", ""),
                                  gatewayLatencyMs = p.optDouble("gatewayLatencyMs", 0.0),
                                  gatewayJitterMs = p.optDouble("gatewayJitterMs", 0.0),
                                  packetLossPct = p.optDouble("packetLossPct", 0.0),
                                  probeMethod = p.optString("probeMethod", "ICMP"),
                                  iperfDlMbps = p.optDouble("iperfDlMbps", 0.0),
                                  iperfUlMbps = p.optDouble("iperfUlMbps", 0.0)
                )
            )
        }

        if (samples.isEmpty()) {
            throw IllegalArgumentException("GeoJSON contains 0 features")
        }

        val startTime = samples.minOf { it.timestamp }
        val endTime = samples.maxOf { it.timestamp }
        val dominant = dominantNetProp ?: dominantNetworkFrom(samples)
        return ParsedQosImport(sessionName, startTime, endTime, dominant, samples)
    }

    internal fun parseQosCsv(lines: List<String>, fallbackName: String): ParsedQosImport {
        val header = parseCsvLine(lines.first()).map { it.trim().removePrefix("\uFEFF") }
        val idx = header.withIndex().associate { it.value to it.index }

        fun col(row: List<String>, name: String, default: String = ""): String {
            val i = idx[name] ?: return default
            return row.getOrNull(i)?.trim() ?: default
        }

        var parsedSessionName = fallbackName
        val samples = mutableListOf<MeasurementSample>()
        for (lineIdx in 1 until lines.size) {
            val row = parseCsvLine(lines[lineIdx])
            if (row.size < 5) continue

                if (lineIdx == 1) {
                    val sName = col(row, "Session_Name")
                    if (sName.isNotBlank()) parsedSessionName = sName
                }

                val tsEpoch = col(row, "Timestamp_Epoch").toLongOrNull()
                ?: parseUtcTimestamp(col(row, "DateTime_UTC"))

                samples.add(
                    MeasurementSample(
                        sessionId = 0L,
                        timestamp = tsEpoch,
                        latitude = col(row, "Latitude").toDoubleOrNull() ?: 0.0,
                                      longitude = col(row, "Longitude").toDoubleOrNull() ?: 0.0,
                                      altitude = col(row, "Altitude_m").toDoubleOrNull() ?: 0.0,
                                      speedKmh = col(row, "Speed_kmh").toFloatOrNull() ?: 0f,
                                      accuracyMeters = col(row, "Accuracy_m").toFloatOrNull() ?: 0f,
                                      bearingDegrees = col(row, "Bearing_deg").toFloatOrNull() ?: 0f,
                                      networkType = col(row, "Network_Type", "UNKNOWN"),
                                      operatorName = col(row, "Operator"),
                                      mccMnc = col(row, "MCC_MNC"),
                                      nrBand = col(row, "NR_Band"),
                                      nrArfcn = col(row, "NR_ARFCN").toIntOrNull() ?: 0,
                                      nrPci = col(row, "NR_PCI").toIntOrNull() ?: -1,
                                      nrNci = col(row, "NR_NCI").toLongOrNull() ?: -1L,
                                      nrSsRsrp = col(row, "SS_RSRP_dBm").toIntOrNull() ?: -140,
                                      nrSsRsrq = col(row, "SS_RSRQ_dB").toIntOrNull() ?: -40,
                                      nrSsSinr = col(row, "SS_SINR_dB").toIntOrNull() ?: -23,
                                      lteBand = col(row, "LTE_Band"),
                                      ltePci = col(row, "LTE_PCI").toIntOrNull() ?: -1,
                                      lteEarfcn = col(row, "LTE_EARFCN").toIntOrNull() ?: 0,
                                      lteRsrp = col(row, "LTE_RSRP_dBm").toIntOrNull() ?: -140,
                                      lteRsrq = col(row, "LTE_RSRQ_dB").toIntOrNull() ?: -40,
                                      lteSinr = col(row, "LTE_SINR_dB").toIntOrNull() ?: -23,
                                      gatewayIp = col(row, "Gateway_IP"),
                                      gatewayLatencyMs = col(row, "Gateway_Latency_ms").toDoubleOrNull() ?: 0.0,
                                      gatewayJitterMs = col(row, "Gateway_Jitter_ms").toDoubleOrNull() ?: 0.0,
                                      packetLossPct = col(row, "Packet_Loss_pct").toDoubleOrNull() ?: 0.0,
                                      probeMethod = col(row, "Probe_Method", "ICMP"),
                                      iperfDlMbps = col(row, "iperf_DL_Mbps").toDoubleOrNull() ?: 0.0,
                                      iperfUlMbps = col(row, "iperf_UL_Mbps").toDoubleOrNull() ?: 0.0
                    )
                )
        }

        if (samples.isEmpty()) {
            throw IllegalArgumentException("CSV contains 0 valid samples")
        }

        val startTime = samples.minOf { it.timestamp }
        val endTime = samples.maxOf { it.timestamp }
        return ParsedQosImport(parsedSessionName, startTime, endTime, dominantNetworkFrom(samples), samples)
    }

    private fun parseQoeJson(root: JSONObject): QoeResult {
        val loc = root.optJSONObject("location") ?: JSONObject()
        val v = root.optJSONObject("video_params") ?: JSONObject()
        val sp = root.optJSONObject("streaming_params") ?: JSONObject()
        val mos = root.optJSONObject("mos_assessment") ?: JSONObject()
        val imp = mos.optJSONObject("impairments") ?: JSONObject()
        val sum = root.optJSONObject("stream_summary") ?: JSONObject()
        val rf = root.optJSONObject("radio_snapshot") ?: JSONObject()
        val tel = root.optJSONObject("telemetry") ?: JSONObject()

        return QoeResult(
            timestamp = root.optLong("timestamp_epoch", System.currentTimeMillis()),
                         latitude = loc.optDouble("latitude", root.optDouble("latitude", 0.0)),
                         longitude = loc.optDouble("longitude", root.optDouble("longitude", 0.0)),
                         videoId = v.optString("video_id", "imported"),
                         videoName = v.optString("name", "Imported Video"),
                         videoResolution = v.optString("resolution", ""),
                         videoFps = v.optDouble("fps", 30.0),
                         videoCodec = v.optString("codec", ""),
                         sourceBitrateKbps = v.optInt("source_bitrate_kbps", 0),
                         durationSec = v.optDouble("duration_sec", 0.0),
                         streamMode = sp.optString("stream_mode", "ABR"),
                         playbackMode = sp.optString("playback_mode", "SEQUENTIAL"),
                         startupDelayMs = sum.optLong("startup_delay_ms", 0L),
                         stallCount = sum.optInt("stall_count", 0),
                         totalStallMs = sum.optLong("total_stall_ms", 0L),
                         droppedFrames = sum.optInt("dropped_frames", 0),
                         totalFrames = sum.optInt("total_frames", 0),
                         avgBitrateKbps = sum.optInt("avg_bitrate_kbps", 0),
                         subjectiveMos = mos.optInt("subjective_mos", 3),
                         estimatedMos = mos.optDouble("estimated_mos", 3.0),
                         codingImpairment = imp.optDouble("coding", 0.0),
                         initImpairment = imp.optDouble("init_delay", 0.0),
                         stallImpairment = imp.optDouble("stalls", 0.0),
                         dropImpairment = imp.optDouble("frame_drops", 0.0),
                         networkType = rf.optString("network_type", "UNKNOWN"),
                         nrRsrp = rf.optInt("nr_ss_rsrp_dbm", -140),
                         nrSinr = rf.optInt("nr_ss_sinr_db", -23),
                         nrBand = rf.optString("nr_band", ""),
                         timelineJson = tel.toString(),
                         notes = mos.optString("notes", "")
        )
    }

    private fun parseQoeCsv(lines: List<String>): List<QoeResult> {
        val header = parseCsvLine(lines.first()).map { it.trim().removePrefix("\uFEFF") }
        val idx = header.withIndex().associate { it.value to it.index }
        fun col(row: List<String>, name: String, default: String = ""): String {
            val i = idx[name] ?: return default
            return row.getOrNull(i)?.trim() ?: default
        }

        val list = mutableListOf<QoeResult>()
        for (i in 1 until lines.size) {
            val row = parseCsvLine(lines[i])
            if (row.size < 5) continue
                list.add(
                    QoeResult(
                        timestamp = col(row, "Timestamp_Epoch").toLongOrNull() ?: System.currentTimeMillis(),
                              latitude = col(row, "Latitude").toDoubleOrNull() ?: 0.0,
                              longitude = col(row, "Longitude").toDoubleOrNull() ?: 0.0,
                              videoId = col(row, "Video_ID", "imported"),
                              videoName = col(row, "Video_Name", "Imported Video"),
                              videoResolution = col(row, "Resolution"),
                              videoFps = col(row, "FPS").toDoubleOrNull() ?: 30.0,
                              videoCodec = col(row, "Codec"),
                              sourceBitrateKbps = col(row, "Source_Bitrate_kbps").toIntOrNull() ?: 0,
                              durationSec = col(row, "Duration_s").toDoubleOrNull() ?: 0.0,
                              streamMode = col(row, "Stream_Mode", "ABR"),
                              playbackMode = col(row, "Playback_Mode", "SEQUENTIAL"),
                              startupDelayMs = col(row, "Startup_Delay_ms").toLongOrNull() ?: 0L,
                              stallCount = col(row, "Stall_Count").toIntOrNull() ?: 0,
                              totalStallMs = col(row, "Total_Stall_ms").toLongOrNull() ?: 0L,
                              droppedFrames = col(row, "Dropped_Frames").toIntOrNull() ?: 0,
                              totalFrames = col(row, "Total_Frames").toIntOrNull() ?: 0,
                              avgBitrateKbps = col(row, "Avg_Bitrate_kbps").toIntOrNull() ?: 0,
                              subjectiveMos = col(row, "Subjective_MOS").toIntOrNull() ?: 3,
                              estimatedMos = col(row, "Estimated_MOS").toDoubleOrNull() ?: 3.0,
                              codingImpairment = col(row, "I_Coding").toDoubleOrNull() ?: 0.0,
                              initImpairment = col(row, "I_Init").toDoubleOrNull() ?: 0.0,
                              stallImpairment = col(row, "I_Stall").toDoubleOrNull() ?: 0.0,
                              dropImpairment = col(row, "I_Drop").toDoubleOrNull() ?: 0.0,
                              networkType = col(row, "Network_Type", "UNKNOWN"),
                              nrRsrp = col(row, "NR_SS_RSRP_dBm").toIntOrNull() ?: -140,
                              nrSinr = col(row, "NR_SS_SINR_dB").toIntOrNull() ?: -23,
                              nrBand = col(row, "NR_Band"),
                              notes = col(row, "Notes")
                    )
                )
        }
        return list
    }

    internal fun parseCsvLine(line: String): List<String> {
        val result = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    sb.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        result.add(sb.toString())
                        sb.clear()
                    }
                    else -> sb.append(ch)
                }
            }
            i++
        }
        result.add(sb.toString())
        return result
    }

    private fun parseUtcTimestamp(utcStr: String): Long {
        if (utcStr.isBlank()) return System.currentTimeMillis()
            return try {
                utcFormat.parse(utcStr)?.time ?: System.currentTimeMillis()
            } catch (_: Exception) {
                System.currentTimeMillis()
            }
    }

    private fun dominantNetworkFrom(samples: List<MeasurementSample>): String {
        return samples.groupingBy { it.networkType }.eachCount().maxByOrNull { it.value }?.key ?: "5G_SA"
    }

    private fun resolveFileName(uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment ?: "Imported_${System.currentTimeMillis()}"
    }

    private fun stripExt(name: String): String {
        val clean = name.removeSuffix(".csv.txt")
        val dot = clean.lastIndexOf('.')
        return if (dot > 0) clean.substring(0, dot) else clean
    }
}
