package com.smartcast.tvreceiver.model

/** Active casting protocol for the current playback session. */
enum class CastProtocol {
    NONE,
    DLNA,
    QR_DIRECT,
    DEMO
}

/** User-selectable black-bar cropping / scaling mode. */
enum class CropMode {
    /** Automatically detects uniform letterbox/pillarbox margins and scales active content to fill screen. */
    AUTO,
    /** Keeps original aspect ratio with fit-center display (no distortion, no cropping). */
    ORIGINAL,
    /** Center-crops to force-fill the full TV viewport. */
    FILL_CROP
}

/** UPnP AVTransport-aligned playback states. */
enum class PlaybackState(val upnpValue: String) {
    STOPPED("STOPPED"),
    TRANSITIONING("TRANSITIONING"),
    PLAYING("PLAYING"),
    PAUSED("PAUSED_PLAYBACK"),
    NO_MEDIA("NO_MEDIA_PRESENT")
}

/** Normalized detected black-bar margins in range [0f, 0.35f] on each edge of the frame. */
data class BlackBarBounds(
    val topRatio: Float = 0f,
    val bottomRatio: Float = 0f,
    val leftRatio: Float = 0f,
    val rightRatio: Float = 0f,
    val confidence: Float = 0f
) {
    val activeWidthRatio: Float get() = (1f - leftRatio - rightRatio).coerceIn(0.1f, 1f)
    val activeHeightRatio: Float get() = (1f - topRatio - bottomRatio).coerceIn(0.1f, 1f)

    fun hasSignificantBars(threshold: Float = 0.025f): Boolean {
        return topRatio >= threshold || bottomRatio >= threshold ||
            leftRatio >= threshold || rightRatio >= threshold
    }

    fun isCloseTo(other: BlackBarBounds, epsilon: Float = 0.02f): Boolean {
        return kotlin.math.abs(topRatio - other.topRatio) <= epsilon &&
            kotlin.math.abs(bottomRatio - other.bottomRatio) <= epsilon &&
            kotlin.math.abs(leftRatio - other.leftRatio) <= epsilon &&
            kotlin.math.abs(rightRatio - other.rightRatio) <= epsilon
    }

    companion object {
        val NONE = BlackBarBounds(0f, 0f, 0f, 0f, 1f)
    }
}
