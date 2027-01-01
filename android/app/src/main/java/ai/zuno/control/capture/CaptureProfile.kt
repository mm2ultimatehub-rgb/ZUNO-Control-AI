package ai.zuno.control.capture

/**
 * Capture pacing presets. These are JPEG inspection profiles, not a promise of
 * continuous video FPS; device load, Android scheduling, and network latency vary.
 */
enum class CaptureProfile(
    val wireName: String,
    val frameIntervalMs: Long,
    val maxImageSide: Int,
    val jpegQuality: Int,
    val maxFrameBytes: Int
) {
    BALANCED("balanced", 166L, 1440, 66, 1_500_000),
    RESPONSIVE("responsive", 100L, 1280, 58, 1_100_000),
    GAME("game", 83L, 960, 48, 700_000);

    companion object {
        fun fromWireName(value: String): CaptureProfile? =
            values().firstOrNull { it.wireName == value.trim().lowercase() }
    }
}
