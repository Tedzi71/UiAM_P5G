package uiam.p5g.data.model

data class QoeResult(
    val id: Long = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val videoId: String,
    val videoName: String,
    val videoResolution: String,
    val videoFps: Double,
    val videoCodec: String,
    val sourceBitrateKbps: Int,
    val durationSec: Double,
    val streamMode: String,       // "ABR" or "SOURCE"
    val playbackMode: String,     // "SEQUENTIAL" or "STREAM_ONLY"
    val startupDelayMs: Long,
    val stallCount: Int,
    val totalStallMs: Long,
    val droppedFrames: Int,
    val totalFrames: Int,
    val avgBitrateKbps: Int,
    val subjectiveMos: Int,       // 1..5 ACR
    val estimatedMos: Double,     // 1.0..5.0
    val codingImpairment: Double,
    val initImpairment: Double,
    val stallImpairment: Double,
    val dropImpairment: Double,
    val networkType: String,
    val nrRsrp: Int,
    val nrSinr: Int,
    val nrBand: String,
    val timelineJson: String = "{}",
    val notes: String = ""
)
