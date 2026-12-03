package uiam.p5g.ui.iperf

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uiam.p5g.data.db.DatabaseManager
import uiam.p5g.data.model.MeasurementSample
import uiam.p5g.data.preferences.SettingsManager
import uiam.p5g.databinding.ActivityIperfTestBinding
import uiam.p5g.location.LocationProvider
import uiam.p5g.qos.IperfClient
import uiam.p5g.telemetry.RadioCollector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class IperfTestActivity : AppCompatActivity() {

    private lateinit var binding: ActivityIperfTestBinding
    private lateinit var settingsManager: SettingsManager
    private lateinit var dbManager: DatabaseManager
    private lateinit var radioCollector: RadioCollector
    private lateinit var locationProvider: LocationProvider
    private val iperfClient = IperfClient()

    private var iperfJob: Job? = null
    private var previewJob: Job? = null
    private val nameDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private val pendingSamples = mutableListOf<MeasurementSample>()
    private var pendingDefaultName: String = ""
    private var pendingEndTime: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityIperfTestBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.iperfRoot) { view, windowInsets ->
            val statusBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.setPadding(statusBars.left, statusBars.top, statusBars.right, navBars.bottom)
            windowInsets
        }

        settingsManager = SettingsManager.getInstance(this)
        dbManager = DatabaseManager.getInstance(this)
        radioCollector = RadioCollector(this)
        locationProvider = LocationProvider(this)

        radioCollector.startListening()
        locationProvider.startTracking(minTimeMs = 1000L, minDistanceMeters = 0f)

        binding.tvIperfTargetInfo.text =
            "Target: ${settingsManager.iperfServerIp}:${settingsManager.iperfServerPort} (${settingsManager.iperfProtocol}, ${settingsManager.iperfDurationSec}s)"

        binding.btnBack.setOnClickListener { finish() }
        binding.btnQuitIperf.setOnClickListener { finish() }
        binding.btnRunIperfDl.setOnClickListener { runIperfTest(isDownload = true) }
        binding.btnRunIperfUl.setOnClickListener { runIperfTest(isDownload = false) }
        binding.btnSaveIperfResult.setOnClickListener { savePendingResults() }

        startLiveTelemetryPreview()
    }

    private fun startLiveTelemetryPreview() {
        previewJob?.cancel()
        previewJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val radio = radioCollector.pollCurrentState()
                val loc = locationProvider.lastKnownLocation
                withContext(Dispatchers.Main) {
                    val band = radio.nrBand.ifBlank { radio.lteBand }.ifBlank { "--" }
                    val rfStr = "RF: ${radio.networkType} | Band: $band | RSRP: ${radio.nrSsRsrp} dBm | SINR: ${radio.nrSsSinr} dB"
                    val gpsStr = if (loc != null) {
                        String.format(
                            Locale.US,
                            "GPS: %.5f, %.5f (±%.1fm)",
                            loc.latitude,
                            loc.longitude,
                            loc.accuracy
                        )
                    } else {
                        "GPS: Acquiring fix..."
                    }
                    binding.tvIperfLiveRfGps.text = "$rfStr\n$gpsStr"
                }
                delay(1000L)
            }
        }
    }

    private fun runIperfTest(isDownload: Boolean) {
        val serverIp = settingsManager.iperfServerIp
        val serverPort = settingsManager.iperfServerPort
        val duration = settingsManager.iperfDurationSec
        val mode = if (isDownload) "Download" else "Upload"
        val modeTag = if (isDownload) "DL" else "UL"

        pendingSamples.clear()
        pendingDefaultName = "iperf3_${modeTag}_${nameDateFormat.format(Date())}"
        pendingEndTime = 0L

        binding.btnRunIperfDl.isEnabled = false
        binding.btnRunIperfUl.isEnabled = false
        binding.btnSaveIperfResult.visibility = View.GONE
        binding.pbIperfProgress.visibility = View.VISIBLE
        binding.tvIperfLiveRate.visibility = View.VISIBLE
        binding.tvIperfLiveRate.text = "Connecting..."
        binding.tvIperfResults.text = "Connecting to iperf3 server at $serverIp:$serverPort ($mode)..."

        iperfJob = lifecycleScope.launch(Dispatchers.IO) {
            var lastRecordedSecond = -1

            val result = iperfClient.runTest(
                serverIp = serverIp,
                serverPort = serverPort,
                isDownload = isDownload,
                durationSec = duration,
                onProgress = { progress ->
                    if (progress.elapsedSec > lastRecordedSecond && progress.currentMbps > 0.0) {
                        lastRecordedSecond = progress.elapsedSec
                        val sample = buildSample(
                            sessionId = 0L,
                            dlMbps = if (isDownload) progress.currentMbps else 0.0,
                            ulMbps = if (!isDownload) progress.currentMbps else 0.0
                        )
                        synchronized(pendingSamples) {
                            pendingSamples.add(sample)
                        }
                    }

                    lifecycleScope.launch(Dispatchers.Main) {
                        binding.tvIperfLiveRate.text = "${progress.currentMbps} Mbps"
                        binding.tvIperfResults.text =
                            "iperf3 $mode in progress: ${progress.elapsedSec}s / ${progress.totalSec}s (${progress.status})\nRate: ${progress.currentMbps} Mbps"
                    }
                }
            )

            if (pendingSamples.isEmpty() || result.isSuccess) {
                val finalSample = buildSample(
                    sessionId = 0L,
                    dlMbps = result.dlThroughputMbps,
                    ulMbps = result.ulThroughputMbps
                )
                synchronized(pendingSamples) {
                    pendingSamples.add(finalSample)
                }
            }
            pendingEndTime = System.currentTimeMillis()

            withContext(Dispatchers.Main) {
                binding.btnRunIperfDl.isEnabled = true
                binding.btnRunIperfUl.isEnabled = true
                binding.pbIperfProgress.visibility = View.GONE

                val finalRate = if (isDownload) result.dlThroughputMbps else result.ulThroughputMbps
                binding.tvIperfLiveRate.text = "$finalRate Mbps"

                val sampleCount = synchronized(pendingSamples) { pendingSamples.size }
                val sb = StringBuilder()
                sb.appendLine("iperf3 $mode Result (Not saved yet):")
                sb.appendLine("Status: ${if (result.isSuccess) "SUCCESS" else "FAILED"}")
                sb.appendLine("Average Throughput: $finalRate Mbps")
                sb.appendLine(String.format(Locale.US, "Total Transferred: %.2f MB", result.totalBytesTransferred / (1024.0 * 1024.0)))
                sb.appendLine("Duration: ${result.durationSec}s | Samples Captured: $sampleCount")
                sb.appendLine("Message: ${result.statusMessage}")
                binding.tvIperfResults.text = sb.toString()

                binding.btnSaveIperfResult.visibility = View.VISIBLE
                binding.btnSaveIperfResult.isEnabled = true
                binding.btnSaveIperfResult.text = "Save Results to History"
            }
        }
    }

    private fun savePendingResults() {
        val samplesToSave = synchronized(pendingSamples) { pendingSamples.toList() }
        if (samplesToSave.isEmpty()) {
            Toast.makeText(this, "No test samples to save", Toast.LENGTH_SHORT).show()
            return
        }

        val customName = binding.etIperfSessionName.text?.toString()?.trim()
        val sessionName = if (!customName.isNullOrBlank()) customName else pendingDefaultName
        val endTime = if (pendingEndTime > 0L) pendingEndTime else System.currentTimeMillis()

        binding.btnSaveIperfResult.isEnabled = false

        lifecycleScope.launch(Dispatchers.IO) {
            val sessionId = dbManager.createSession(sessionName)
            for (sample in samplesToSave) {
                dbManager.insertSample(sample.copy(sessionId = sessionId))
            }
            dbManager.closeSession(sessionId, endTime)

            withContext(Dispatchers.Main) {
                binding.btnSaveIperfResult.text = "Saved to History"
                Toast.makeText(
                    this@IperfTestActivity,
                    "Saved '$sessionName' (${samplesToSave.size} samples) to QoS History",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun buildSample(sessionId: Long, dlMbps: Double, ulMbps: Double): MeasurementSample {
        val radio = radioCollector.pollCurrentState()
        val loc = locationProvider.lastKnownLocation
        return MeasurementSample(
            sessionId = sessionId,
            timestamp = System.currentTimeMillis(),
            latitude = loc?.latitude ?: 0.0,
            longitude = loc?.longitude ?: 0.0,
            altitude = loc?.altitude ?: 0.0,
            speedKmh = if (loc != null && loc.hasSpeed()) loc.speed * 3.6f else 0f,
            accuracyMeters = loc?.accuracy ?: 0f,
            bearingDegrees = if (loc != null && loc.hasBearing()) loc.bearing else 0f,
            networkType = radio.networkType,
            operatorName = radio.operatorName,
            mccMnc = radio.mccMnc,
            nrBand = radio.nrBand,
            nrArfcn = radio.nrArfcn,
            nrPci = radio.nrPci,
            nrNci = radio.nrNci,
            nrSsRsrp = radio.nrSsRsrp,
            nrSsRsrq = radio.nrSsRsrq,
            nrSsSinr = radio.nrSsSinr,
            lteBand = radio.lteBand,
            ltePci = radio.ltePci,
            lteEarfcn = radio.lteEarfcn,
            lteRsrp = radio.lteRsrp,
            lteRsrq = radio.lteRsrq,
            lteSinr = radio.lteRssnr,
            probeMethod = "IPERF3",
            iperfDlMbps = dlMbps,
            iperfUlMbps = ulMbps
        )
    }

    override fun onDestroy() {
        previewJob?.cancel()
        iperfJob?.cancel()
        radioCollector.stopListening()
        locationProvider.stopTracking()
        super.onDestroy()
    }
}
