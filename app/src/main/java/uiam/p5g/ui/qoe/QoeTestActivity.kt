package uiam.p5g.ui.qoe

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uiam.p5g.R
import uiam.p5g.data.db.DatabaseManager
import uiam.p5g.data.model.QoeResult
import uiam.p5g.data.model.RadioMetrics
import uiam.p5g.data.preferences.SettingsManager
import uiam.p5g.databinding.ActivityQoeTestBinding
import uiam.p5g.qoe.QoeApiClient
import uiam.p5g.qoe.QoeMosBreakdown
import uiam.p5g.qoe.QoeMosModel
import uiam.p5g.qoe.QoePlaybackStats
import uiam.p5g.qoe.QoePlayerController
import uiam.p5g.qoe.QoeReferenceCache
import uiam.p5g.qoe.ServerVideo
import uiam.p5g.telemetry.AutoSyncManager
import uiam.p5g.telemetry.RadioCollector
import java.util.Locale

class QoeTestActivity : AppCompatActivity() {

    private enum class TestPhase { IDLE, REFERENCE, STREAM, RATING }

    private lateinit var binding: ActivityQoeTestBinding
    private lateinit var settingsManager: SettingsManager
    private lateinit var dbManager: DatabaseManager
    private lateinit var radioCollector: RadioCollector
    private lateinit var refCache: QoeReferenceCache
    private lateinit var playerController: QoePlayerController
    private lateinit var videoAdapter: QoeVideoAdapter
    private val apiClient = QoeApiClient()

    private var currentPhase = TestPhase.IDLE
    private var activeVideo: ServerVideo? = null
    private var activeStreamMode: String = "ABR"
    private var activePlaybackMode: String = "SEQUENTIAL"

    private var lastStats: QoePlaybackStats? = null
    private var lastBreakdown: QoeMosBreakdown? = null
    private var lastTimelineJson: String = "{}"
    private var lastRadioSnapshot: RadioMetrics? = null
    private var telemetryJob: Job? = null

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            uploadSelectedVideo(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQoeTestBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.qoeRoot) { view, windowInsets ->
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
        refCache = QoeReferenceCache(this)
        playerController = QoePlayerController(this)
        playerController.attachToView(binding.playerView)

        setupRecyclerView()
        setupListeners()
        setupPlayerCallbacks()
        refreshServerAndVideos()
    }

    private fun setupRecyclerView() {
        videoAdapter = QoeVideoAdapter(
            refCache = refCache,
            onDownloadClick = { video -> downloadReferenceVideo(video) },
            onDeleteLocalClick = { video ->
                refCache.deleteLocalRef(video.id)
                videoAdapter.notifyDataSetChanged()
                Toast.makeText(this, "Local reference cleared", Toast.LENGTH_SHORT).show()
            },
            onDeleteServerClick = { video -> confirmDeleteServerVideo(video) },
            onRunTestClick = { video -> handleRunTest(video) }
        )
        binding.rvQoeVideos.layoutManager = LinearLayoutManager(this)
        binding.rvQoeVideos.adapter = videoAdapter
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnQuitQoe.setOnClickListener { finish() }
        binding.btnRefreshServer.setOnClickListener { refreshServerAndVideos() }

        binding.btnUploadVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnSkipPhase.setOnClickListener {
            when (currentPhase) {
                TestPhase.REFERENCE -> startStreamPhase()
                TestPhase.STREAM -> finishStreamPhase()
                else -> Unit
            }
        }

        binding.btnStopPlayback.setOnClickListener {
            abortPlayback()
        }

        binding.btnDiscardQoe.setOnClickListener {
            showUiPhase(TestPhase.IDLE)
        }

        binding.btnSaveQoeResult.setOnClickListener {
            saveCurrentQoeResult()
        }
    }

    private fun setupPlayerCallbacks() {
        playerController.onPlaybackEnded = {
            runOnUiThread {
                when (currentPhase) {
                    TestPhase.REFERENCE -> startStreamPhase()
                    TestPhase.STREAM -> finishStreamPhase()
                    else -> Unit
                }
            }
        }

        playerController.onPlaybackError = { errMsg ->
            runOnUiThread {
                Toast.makeText(this, "Playback error: $errMsg", Toast.LENGTH_LONG).show()
                if (currentPhase == TestPhase.REFERENCE) {
                    startStreamPhase()
                } else if (currentPhase == TestPhase.STREAM) {
                    finishStreamPhase()
                }
            }
        }

        playerController.onTelemetryUpdated = { t ->
            runOnUiThread {
                val bitrateMbps = t.bitrateKbps / 1000.0
                binding.tvLiveStreamTelemetry.text = String.format(
                    Locale.US,
                    "Res: %s | %.1f Mbps | Init: %dms | Stalls: %d (%dms) | Drop: %d",
                    t.resolution,
                    bitrateMbps,
                    t.startupDelayMs,
                    t.stallCount,
                    t.totalStallMs,
                    t.droppedFrames
                )
            }
        }
    }

    private fun refreshServerAndVideos() {
        val baseUrl = settingsManager.qoeServerUrl
        binding.tvServerUrlInfo.text = "Server: $baseUrl"
        binding.tvServerBadge.text = "CHECKING"

        lifecycleScope.launch(Dispatchers.IO) {
            val health = apiClient.checkHealth(baseUrl)
            val videos = if (health.isReachable) {
                try {
                    apiClient.listVideos(baseUrl)
                } catch (_: Exception) {
                    emptyList()
                }
            } else emptyList()

            withContext(Dispatchers.Main) {
                if (health.isReachable) {
                    binding.tvServerBadge.text = if (health.nvencAvailable) "ONLINE (GPU)" else "ONLINE (CPU)"
                    binding.tvServerBadge.background?.mutate()?.setTint(
                        ContextCompat.getColor(this@QoeTestActivity, R.color.color_excellent)
                    )
                    binding.tvServerBadge.setTextColor(ContextCompat.getColor(this@QoeTestActivity, R.color.white))
                } else {
                    binding.tvServerBadge.text = "OFFLINE"
                    binding.tvServerBadge.background?.mutate()?.setTint(
                        ContextCompat.getColor(this@QoeTestActivity, R.color.color_bad)
                    )
                    binding.tvServerBadge.setTextColor(ContextCompat.getColor(this@QoeTestActivity, R.color.white))
                }

                videoAdapter.submitList(videos)
                binding.tvEmptyVideos.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun uploadSelectedVideo(uri: Uri) {
        val baseUrl = settingsManager.qoeServerUrl
        binding.btnUploadVideo.isEnabled = false
        binding.pbUploadProgress.visibility = View.VISIBLE
        binding.pbUploadProgress.progress = 0
        binding.tvUploadStatus.visibility = View.VISIBLE
        binding.tvUploadStatus.text = "Uploading video to server..."

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val uploaded = apiClient.uploadVideo(baseUrl, uri, contentResolver) { pct ->
                    runOnUiThread {
                        binding.pbUploadProgress.progress = pct
                        binding.tvUploadStatus.text = "Uploading... $pct%"
                    }
                }
                withContext(Dispatchers.Main) {
                    binding.tvUploadStatus.text = "Caching local reference..."
                }
                refCache.saveFromUri(uploaded.id, uri, contentResolver)

                withContext(Dispatchers.Main) {
                    binding.btnUploadVideo.isEnabled = true
                    binding.pbUploadProgress.visibility = View.GONE
                    binding.tvUploadStatus.text = "Uploaded & cached locally. Server is packaging ABR ladder..."
                    refreshServerAndVideos()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding.btnUploadVideo.isEnabled = true
                    binding.pbUploadProgress.visibility = View.GONE
                    binding.tvUploadStatus.text = "Upload failed: ${e.message}"
                    Toast.makeText(this@QoeTestActivity, "Upload failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun downloadReferenceVideo(video: ServerVideo) {
        val baseUrl = settingsManager.qoeServerUrl
        val destFile = refCache.getLocalRefFile(video.id)
        videoAdapter.setDownloadProgress(video.id, 0)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                apiClient.downloadVideo(baseUrl, video.id, destFile) { pct ->
                    runOnUiThread {
                        videoAdapter.setDownloadProgress(video.id, pct)
                    }
                }
                withContext(Dispatchers.Main) {
                    videoAdapter.setDownloadProgress(video.id, null)
                    Toast.makeText(this@QoeTestActivity, "Reference downloaded", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    videoAdapter.setDownloadProgress(video.id, null)
                    Toast.makeText(this@QoeTestActivity, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDeleteServerVideo(video: ServerVideo) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Server Video")
            .setMessage("Delete '${video.filename}' and its HLS streams from the server? Any local cached reference on this phone will also be cleared.")
            .setPositiveButton("Delete") { _, _ ->
                val baseUrl = settingsManager.qoeServerUrl
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        apiClient.deleteVideo(baseUrl, video.id)
                        refCache.deleteLocalRef(video.id)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@QoeTestActivity, "Deleted from server", Toast.LENGTH_SHORT).show()
                            refreshServerAndVideos()
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@QoeTestActivity, "Delete failed: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleRunTest(video: ServerVideo) {
        val isSequential = binding.togglePlaybackMode.checkedButtonId == R.id.btnModeSequential
        activeStreamMode = if (binding.toggleStreamMode.checkedButtonId == R.id.btnStreamAbr) "ABR" else "SOURCE"
        activePlaybackMode = if (isSequential) "SEQUENTIAL" else "STREAM_ONLY"
        activeVideo = video

        if (isSequential && !refCache.hasLocalRef(video.id)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Local Reference Not Found")
                .setMessage("This video is currently Server Only. Download the local reference first for Sequential comparison, or run Stream Only?")
                .setPositiveButton("Download Ref") { _, _ -> downloadReferenceVideo(video) }
                .setNegativeButton("Stream Only") { _, _ ->
                    activePlaybackMode = "STREAM_ONLY"
                    startStreamPhase()
                }
                .show()
            return
        }

        if (isSequential) {
            startReferencePhase()
        } else {
            startStreamPhase()
        }
    }

    private fun startReferencePhase() {
        val video = activeVideo ?: return
        val localFile = refCache.getLocalRefFile(video.id)
        showUiPhase(TestPhase.REFERENCE)
        binding.tvPlaybackPhase.text = "Phase 1/2: Original Reference (Local)"
        binding.btnSkipPhase.text = "Skip to 5G Stream"
        binding.tvLiveRf.text = "Playing local reference file (${video.resolutionLabel})..."
        binding.tvLiveStreamTelemetry.text = "Local playback — no network telemetry"
        playerController.playUri(Uri.fromFile(localFile), resetMetrics = true)
    }

    private fun startStreamPhase() {
        val video = activeVideo ?: return
        val baseUrl = settingsManager.qoeServerUrl.trimEnd('/')
        val streamPath = if (activeStreamMode == "ABR") video.abrUrl else video.sourceUrl
        val streamUri = Uri.parse("$baseUrl$streamPath")

        showUiPhase(TestPhase.STREAM)
        val phaseLabel = if (activePlaybackMode == "SEQUENTIAL") {
            "Phase 2/2: 5G Network Stream ($activeStreamMode)"
        } else {
            "5G Network Stream ($activeStreamMode)"
        }
        binding.tvPlaybackPhase.text = phaseLabel
        binding.btnSkipPhase.text = "Finish & Rate MOS"

        playerController.playUri(streamUri, resetMetrics = true)
        startTelemetryTicker()
    }

    private fun startTelemetryTicker() {
        telemetryJob?.cancel()
        telemetryJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && currentPhase == TestPhase.STREAM) {
                val radio = radioCollector.pollCurrentState()
                lastRadioSnapshot = radio
                withContext(Dispatchers.Main) {
                    playerController.recordTimelineTick(radio)
                    val band = radio.nrBand.ifBlank { radio.lteBand }.ifBlank { "--" }
                    binding.tvLiveRf.text = String.format(
                        Locale.US,
                        "RF: %s | Band: %s | SS-RSRP: %d dBm | SS-SINR: %d dB",
                        radio.networkType,
                        band,
                        radio.nrSsRsrp,
                        radio.nrSsSinr
                    )
                }
                delay(1000L)
            }
        }
    }

    private fun finishStreamPhase() {
        telemetryJob?.cancel()
        val video = activeVideo ?: return
        val stats = playerController.buildPlaybackStats(video.bitrateKbps, video.height)
        val breakdown = QoeMosModel.estimateMos(stats)
        val timelineJson = playerController.buildTimelineJson()
        playerController.stop()

        lastStats = stats
        lastBreakdown = breakdown
        lastTimelineJson = timelineJson

        showUiPhase(TestPhase.RATING)
        binding.tvRatingVideoTitle.text = "${video.filename} (${video.resolutionLabel})"
        binding.tvEstimatedMosValue.text = String.format(
            Locale.US,
            "Estimated Objective MOS: %.2f / 5.00",
            breakdown.estimatedMos
        )
        binding.tvObjectiveBreakdown.text = String.format(
            Locale.US,
            "Startup Delay: %d ms (I_init: -%.2f)\n" +
                "Stalls: %d (%d ms total, I_stall: -%.2f)\n" +
                "Avg Bitrate: %.1f / %.1f Mbps (I_coding: -%.2f)\n" +
                "Dropped Frames: %d / %d (I_drop: -%.2f)",
            stats.startupDelayMs, breakdown.initImpairment,
            stats.stallCount, stats.totalStallMs, breakdown.stallImpairment,
            stats.avgBitrateKbps / 1000.0, stats.sourceBitrateKbps / 1000.0, breakdown.codingImpairment,
            stats.droppedFrames, stats.totalFrames, breakdown.dropImpairment
        )
    }

    private fun abortPlayback() {
        telemetryJob?.cancel()
        playerController.stop()
        showUiPhase(TestPhase.IDLE)
    }

    private fun saveCurrentQoeResult() {
        val video = activeVideo ?: return
        val stats = lastStats ?: return
        val breakdown = lastBreakdown ?: return
        val radio = lastRadioSnapshot ?: radioCollector.pollCurrentState()

        val subjectiveMos = when (binding.toggleMosScore.checkedButtonId) {
            R.id.btnMos1 -> 1
            R.id.btnMos2 -> 2
            R.id.btnMos3 -> 3
            R.id.btnMos4 -> 4
            R.id.btnMos5 -> 5
            else -> 4
        }

        val result = QoeResult(
            timestamp = System.currentTimeMillis(),
            videoId = video.id,
            videoName = video.filename,
            videoResolution = video.resolutionLabel,
            videoFps = video.fps,
            videoCodec = video.codec,
            sourceBitrateKbps = video.bitrateKbps,
            durationSec = video.durationSec,
            streamMode = activeStreamMode,
            playbackMode = activePlaybackMode,
            startupDelayMs = stats.startupDelayMs,
            stallCount = stats.stallCount,
            totalStallMs = stats.totalStallMs,
            droppedFrames = stats.droppedFrames,
            totalFrames = stats.totalFrames,
            avgBitrateKbps = stats.avgBitrateKbps,
            subjectiveMos = subjectiveMos,
            estimatedMos = breakdown.estimatedMos,
            codingImpairment = breakdown.codingImpairment,
            initImpairment = breakdown.initImpairment,
            stallImpairment = breakdown.stallImpairment,
            dropImpairment = breakdown.dropImpairment,
            networkType = radio.networkType,
            nrRsrp = radio.nrSsRsrp,
            nrSinr = radio.nrSsSinr,
            nrBand = radio.nrBand.ifBlank { radio.lteBand },
            timelineJson = lastTimelineJson,
            notes = binding.etQoeNotes.text?.toString()?.trim() ?: ""
        )

        lifecycleScope.launch(Dispatchers.IO) {
            dbManager.insertQoeResult(result)
            AutoSyncManager.requestSync(this@QoeTestActivity, "QoE result saved")
            withContext(Dispatchers.Main) {
                Toast.makeText(this@QoeTestActivity, "QoE result saved to History", Toast.LENGTH_SHORT).show()
                binding.etQoeNotes.setText("")
                showUiPhase(TestPhase.IDLE)
            }
        }
    }

    private fun showUiPhase(phase: TestPhase) {
        currentPhase = phase
        binding.layoutSetup.visibility = if (phase == TestPhase.IDLE) View.VISIBLE else View.GONE
        binding.layoutPlayback.visibility =
            if (phase == TestPhase.REFERENCE || phase == TestPhase.STREAM) View.VISIBLE else View.GONE
        binding.layoutRating.visibility = if (phase == TestPhase.RATING) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        telemetryJob?.cancel()
        playerController.release()
        super.onDestroy()
    }
}
