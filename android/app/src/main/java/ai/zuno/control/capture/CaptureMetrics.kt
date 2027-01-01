package ai.zuno.control.capture

data class CaptureMetrics(
    val active: Boolean,
    val profile: String,
    val targetIntervalMs: Long,
    val measuredFps: Double,
    val framesCaptured: Long,
    val framesThrottled: Long,
    val framesDroppedOversize: Long,
    val encodeFailures: Long,
    val averageEncodeMs: Double,
    val lastFrameBytes: Int,
    val lastFrameAtMs: Long
)
