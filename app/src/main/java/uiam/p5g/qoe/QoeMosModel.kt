package uiam.p5g.qoe

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

data class QoePlaybackStats(
    val startupDelayMs: Long,
    val stallCount: Int,
    val totalStallMs: Long,
    val playbackDurationMs: Long,
    val avgBitrateKbps: Int,
    val sourceBitrateKbps: Int,
    val deliveredHeight: Int,
    val sourceHeight: Int,
    val droppedFrames: Int,
    val totalFrames: Int
)

data class QoeMosBreakdown(
    val estimatedMos: Double,
    val codingImpairment: Double,
    val initImpairment: Double,
    val stallImpairment: Double,
    val dropImpairment: Double
)

/**
 * Parametric ITU-T P.1203-inspired Video QoE MOS estimator.
 * Maps objective playback telemetry into a 1.0 - 5.0 Mean Opinion Score.
 */
object QoeMosModel {

    fun estimateMos(stats: QoePlaybackStats): QoeMosBreakdown {
        // 1. Coding / resolution impairment (0.0 to ~1.6)
        val effectiveSourceBitrate = max(stats.sourceBitrateKbps, 1000)
        val effectiveAvgBitrate = if (stats.avgBitrateKbps > 0) stats.avgBitrateKbps else effectiveSourceBitrate
        val bitrateRatio = (effectiveAvgBitrate.toDouble() / effectiveSourceBitrate.toDouble()).coerceIn(0.05, 1.0)

        val resRatio = if (stats.sourceHeight > 0 && stats.deliveredHeight > 0) {
            (stats.deliveredHeight.toDouble() / stats.sourceHeight.toDouble()).coerceIn(0.2, 1.0)
        } else {
            1.0
        }
        val codingImpairment = (1.1 * (1.0 - bitrateRatio) + 0.6 * (1.0 - resRatio)).coerceIn(0.0, 1.7)

        // 2. Initial buffering / startup delay impairment (grace period <= 1.0s)
        val startupSec = stats.startupDelayMs / 1000.0
        val initImpairment = if (startupSec <= 1.0) {
            0.0
        } else {
            (0.32 * ln(startupSec)).coerceIn(0.0, 1.1)
        }

        // 3. Rebuffering / stall impairment (human perception penalizes stalls heavily)
        val totalDurationSec = max(stats.playbackDurationMs / 1000.0, 1.0)
        val stallSec = stats.totalStallMs / 1000.0
        val stallRatio = (stallSec / totalDurationSec).coerceIn(0.0, 1.0)
        val stallImpairment = if (stats.stallCount == 0 && stats.totalStallMs == 0L) {
            0.0
        } else {
            (0.45 * stats.stallCount + 2.8 * stallRatio).coerceIn(0.0, 2.8)
        }

        // 4. Dropped frames impairment (grace <= 1% dropped)
        val dropRatio = if (stats.totalFrames > 0) {
            (stats.droppedFrames.toDouble() / stats.totalFrames.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val dropImpairment = if (dropRatio <= 0.01) {
            0.0
        } else {
            (2.0 * (dropRatio - 0.01)).coerceIn(0.0, 1.0)
        }

        val rawMos = 5.0 - codingImpairment - initImpairment - stallImpairment - dropImpairment
        val clampedMos = min(5.0, max(1.0, rawMos))

        return QoeMosBreakdown(
            estimatedMos = clampedMos,
            codingImpairment = codingImpairment,
            initImpairment = initImpairment,
            stallImpairment = stallImpairment,
            dropImpairment = dropImpairment
        )
    }
}
