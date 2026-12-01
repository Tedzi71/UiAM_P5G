package uiam.p5g.qoe

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import uiam.p5g.data.model.RadioMetrics

data class LivePlayerTelemetry(
    val resolution: String,
    val bitrateKbps: Int,
    val fps: Float,
    val startupDelayMs: Long,
    val stallCount: Int,
    val totalStallMs: Long,
    val droppedFrames: Int,
    val bufferedMs: Long
)

@OptIn(UnstableApi::class)
class QoePlayerController(private val context: Context) {

    private var player: ExoPlayer? = null

    private var prepareStartElapsedMs: Long = 0L
    private var firstFrameRendered: Boolean = false
    private var startupDelayMs: Long = 0L

    private var isCurrentlyStalling: Boolean = false
    private var stallStartElapsedMs: Long = 0L
    private var stallCount: Int = 0
    private var totalStallMs: Long = 0L

    private var currentBitrateKbps: Int = 0
    private var currentHeight: Int = 0
    private var currentWidth: Int = 0
    private var currentFps: Float = 0f

    private var lastBitrateChangeMs: Long = 0L
    private var bitrateWeightedSum: Long = 0L
    private var bitrateTotalDurationMs: Long = 0L
    private var heightWeightedSum: Long = 0L

    private var droppedFrames: Int = 0
    private var renderedFrames: Int = 0

    private val eventsArray = JSONArray()
    private val timelineArray = JSONArray()

    var onPlaybackEnded: (() -> Unit)? = null
    var onPlaybackError: ((String) -> Unit)? = null
    var onTelemetryUpdated: ((LivePlayerTelemetry) -> Unit)? = null

    fun attachToView(playerView: PlayerView) {
        release()
        player = ExoPlayer.Builder(context).build().also { exo ->
            playerView.player = exo
            exo.addListener(playerListener)
            exo.addAnalyticsListener(analyticsListener)
        }
    }

    fun playUri(uri: Uri, resetMetrics: Boolean = true) {
        if (resetMetrics) {
            resetTelemetry()
        }
        val exo = player ?: return
        prepareStartElapsedMs = SystemClock.elapsedRealtime()
        lastBitrateChangeMs = prepareStartElapsedMs
        exo.setMediaItem(MediaItem.fromUri(uri))
        exo.prepare()
        exo.playWhenReady = true
    }

    fun stop() {
        player?.stop()
    }

    fun release() {
        player?.release()
        player = null
    }

    fun resetTelemetry() {
        prepareStartElapsedMs = 0L
        firstFrameRendered = false
        startupDelayMs = 0L
        isCurrentlyStalling = false
        stallStartElapsedMs = 0L
        stallCount = 0
        totalStallMs = 0L
        currentBitrateKbps = 0
        currentHeight = 0
        currentWidth = 0
        currentFps = 0f
        lastBitrateChangeMs = 0L
        bitrateWeightedSum = 0L
        bitrateTotalDurationMs = 0L
        heightWeightedSum = 0L
        droppedFrames = 0
        renderedFrames = 0
        while (eventsArray.length() > 0) eventsArray.remove(0)
        while (timelineArray.length() > 0) timelineArray.remove(0)
    }

    fun recordTimelineTick(radio: RadioMetrics?) {
        val exo = player ?: return
        val relMs = if (prepareStartElapsedMs > 0L) SystemClock.elapsedRealtime() - prepareStartElapsedMs else 0L
        val bufferedMs = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        val obj = JSONObject().apply {
            put("t_ms", relMs)
            put("bitrate_kbps", currentBitrateKbps)
            put("resolution", if (currentWidth > 0) "${currentWidth}x${currentHeight}" else "")
            put("buffer_ms", bufferedMs)
            put("stalling", isCurrentlyStalling)
            put("dropped_frames", droppedFrames)
            if (radio != null) {
                put("network_type", radio.networkType)
                put("nr_ss_rsrp", radio.nrSsRsrp)
                put("nr_ss_sinr", radio.nrSsSinr)
                put("nr_band", radio.nrBand)
            }
        }
        timelineArray.put(obj)
        emitTelemetry()
    }

    fun buildPlaybackStats(sourceBitrateKbps: Int, sourceHeight: Int): QoePlaybackStats {
        finalizeBitrateWindow()
        val totalPlayMs = if (prepareStartElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - prepareStartElapsedMs - startupDelayMs).coerceAtLeast(1000L)
        } else 1000L

        val avgBitrate = if (bitrateTotalDurationMs > 0L) {
            (bitrateWeightedSum / bitrateTotalDurationMs).toInt()
        } else currentBitrateKbps

        val avgHeight = if (bitrateTotalDurationMs > 0L) {
            (heightWeightedSum / bitrateTotalDurationMs).toInt()
        } else currentHeight

        val totalFrames = (renderedFrames + droppedFrames).coerceAtLeast(1)

        return QoePlaybackStats(
            startupDelayMs = startupDelayMs,
            stallCount = stallCount,
            totalStallMs = totalStallMs,
            playbackDurationMs = totalPlayMs,
            avgBitrateKbps = avgBitrate,
            sourceBitrateKbps = sourceBitrateKbps,
            deliveredHeight = avgHeight,
            sourceHeight = sourceHeight,
            droppedFrames = droppedFrames,
            totalFrames = totalFrames
        )
    }

    fun buildTimelineJson(): String {
        return JSONObject().apply {
            put("events", eventsArray)
            put("timeline_1hz", timelineArray)
        }.toString()
    }

    private fun finalizeBitrateWindow() {
        val now = SystemClock.elapsedRealtime()
        if (lastBitrateChangeMs > 0L && currentBitrateKbps > 0) {
            val dt = (now - lastBitrateChangeMs).coerceAtLeast(0L)
            bitrateWeightedSum += currentBitrateKbps.toLong() * dt
            heightWeightedSum += currentHeight.toLong() * dt
            bitrateTotalDurationMs += dt
        }
        lastBitrateChangeMs = now
    }

    private fun emitTelemetry() {
        val exo = player
        val bufferedMs = if (exo != null) (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) else 0L
        val res = if (currentWidth > 0 && currentHeight > 0) "${currentWidth}x${currentHeight}" else "--"
        onTelemetryUpdated?.invoke(
            LivePlayerTelemetry(
                resolution = res,
                bitrateKbps = currentBitrateKbps,
                fps = currentFps,
                startupDelayMs = startupDelayMs,
                stallCount = stallCount,
                totalStallMs = totalStallMs,
                droppedFrames = droppedFrames,
                bufferedMs = bufferedMs
            )
        )
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val now = SystemClock.elapsedRealtime()
            val relMs = if (prepareStartElapsedMs > 0L) now - prepareStartElapsedMs else 0L

            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (firstFrameRendered && !isCurrentlyStalling) {
                        isCurrentlyStalling = true
                        stallStartElapsedMs = now
                        stallCount += 1
                    }
                }
                Player.STATE_READY -> {
                    if (isCurrentlyStalling) {
                        val dur = (now - stallStartElapsedMs).coerceAtLeast(0L)
                        totalStallMs += dur
                        isCurrentlyStalling = false
                        eventsArray.put(JSONObject().apply {
                            put("type", "stall")
                            put("t_ms", relMs)
                            put("duration_ms", dur)
                        })
                    }
                }
                Player.STATE_ENDED -> {
                    if (isCurrentlyStalling) {
                        val dur = (now - stallStartElapsedMs).coerceAtLeast(0L)
                        totalStallMs += dur
                        isCurrentlyStalling = false
                    }
                    finalizeBitrateWindow()
                    emitTelemetry()
                    onPlaybackEnded?.invoke()
                }
                Player.STATE_IDLE -> Unit
            }
            emitTelemetry()
        }

        override fun onPlayerError(error: PlaybackException) {
            onPlaybackError?.invoke(error.message ?: "Playback error (${error.errorCodeName})")
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            if (!firstFrameRendered && prepareStartElapsedMs > 0L) {
                firstFrameRendered = true
                startupDelayMs = (SystemClock.elapsedRealtime() - prepareStartElapsedMs).coerceAtLeast(0L)
                lastBitrateChangeMs = SystemClock.elapsedRealtime()
                emitTelemetry()
            }
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
        ) {
            finalizeBitrateWindow()
            val newBitrateKbps = if (format.bitrate != Format.NO_VALUE) format.bitrate / 1000 else currentBitrateKbps
            val newWidth = if (format.width != Format.NO_VALUE) format.width else currentWidth
            val newHeight = if (format.height != Format.NO_VALUE) format.height else currentHeight
            val newFps = if (format.frameRate != Format.NO_VALUE.toFloat()) format.frameRate else currentFps

            if (newBitrateKbps != currentBitrateKbps || newHeight != currentHeight) {
                val relMs = if (prepareStartElapsedMs > 0L) SystemClock.elapsedRealtime() - prepareStartElapsedMs else 0L
                eventsArray.put(JSONObject().apply {
                    put("type", "abr_switch")
                    put("t_ms", relMs)
                    put("bitrate_kbps", newBitrateKbps)
                    put("resolution", "${newWidth}x${newHeight}")
                })
            }

            currentBitrateKbps = newBitrateKbps
            currentWidth = newWidth
            currentHeight = newHeight
            currentFps = newFps
            emitTelemetry()
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            this@QoePlayerController.droppedFrames += droppedFrames
            emitTelemetry()
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            renderedFrames += decoderCounters.renderedOutputBufferCount
        }
    }
}
