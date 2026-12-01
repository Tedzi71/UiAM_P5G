package uiam.p5g

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uiam.p5g.qoe.QoeMosModel
import uiam.p5g.qoe.QoePlaybackStats

class QoeMosModelTest {

    @Test
    fun idealPlaybackScoresNearFive() {
        val stats = QoePlaybackStats(
            startupDelayMs = 400L,
            stallCount = 0,
            totalStallMs = 0L,
            playbackDurationMs = 30_000L,
            avgBitrateKbps = 20_000,
            sourceBitrateKbps = 20_000,
            deliveredHeight = 2160,
            sourceHeight = 2160,
            droppedFrames = 0,
            totalFrames = 900
        )
        val result = QoeMosModel.estimateMos(stats)
        assertEquals(5.0, result.estimatedMos, 0.01)
        assertEquals(0.0, result.stallImpairment, 0.001)
        assertEquals(0.0, result.initImpairment, 0.001)
    }

    @Test
    fun heavyStallsDropMosSignificantly() {
        val stats = QoePlaybackStats(
            startupDelayMs = 4500L,
            stallCount = 4,
            totalStallMs = 9000L,
            playbackDurationMs = 30_000L,
            avgBitrateKbps = 3000,
            sourceBitrateKbps = 20_000,
            deliveredHeight = 720,
            sourceHeight = 2160,
            droppedFrames = 45,
            totalFrames = 900
        )
        val result = QoeMosModel.estimateMos(stats)
        assertTrue("Expected MOS <= 2.0 for heavy stalls, got ${result.estimatedMos}", result.estimatedMos <= 2.0)
        assertTrue(result.estimatedMos >= 1.0)
    }

    @Test
    fun mosIsAlwaysClampedToOneThroughFive() {
        val extreme = QoePlaybackStats(
            startupDelayMs = 60_000L,
            stallCount = 20,
            totalStallMs = 25_000L,
            playbackDurationMs = 30_000L,
            avgBitrateKbps = 500,
            sourceBitrateKbps = 50_000,
            deliveredHeight = 480,
            sourceHeight = 4320,
            droppedFrames = 500,
            totalFrames = 900
        )
        val result = QoeMosModel.estimateMos(extreme)
        assertEquals(1.0, result.estimatedMos, 0.001)
    }
}
