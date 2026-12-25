package com.orion.playback.capability

import kotlin.math.abs
import kotlin.math.roundToInt

/** Chooses a display mode for automatic frame rate and resolution matching (AFR). */
object FrameRateMatching {
    fun choose(
        modes: List<DisplayMode>,
        current: DisplayMode?,
        videoWidth: Int?,
        videoHeight: Int?,
        frameRate: Float?,
        matchRate: Boolean,
        matchResolution: Boolean,
    ): DisplayMode? {
        if (modes.isEmpty() || (!matchRate && !matchResolution)) return null
        val sizes = modes.map { it.width to it.height }.distinct()
        val size = when {
            matchResolution && videoHeight != null -> sizes
                .filter { (w, h) -> h >= videoHeight - 16 && (videoWidth == null || w >= videoWidth - 16) }
                .minByOrNull { (w, h) -> w * h } ?: sizes.maxByOrNull { (w, h) -> w * h }
            current != null -> current.width to current.height
            else -> null
        } ?: return null
        val sameSize = modes.filter { it.width == size.first && it.height == size.second }
        val rated = if (matchRate && frameRate != null && frameRate > 1f) bestRate(sameSize, frameRate) else null
        val chosen = rated
            ?: sameSize.firstOrNull { current != null && abs(it.refreshRate - current.refreshRate) < 0.01f }
            ?: sameSize.maxByOrNull { it.refreshRate }
            ?: return null
        return chosen.takeIf { it.id != current?.id }
    }

    private fun bestRate(modes: List<DisplayMode>, fps: Float): DisplayMode? {
        fun multiple(mode: DisplayMode): Pair<Int, Float>? {
            val factor = (mode.refreshRate / fps).roundToInt()
            if (factor !in 1..5) return null
            return factor to abs(mode.refreshRate - fps * factor) / (fps * factor)
        }
        val exact = modes.mapNotNull { mode -> multiple(mode)?.takeIf { it.second < 0.0005f }?.let { mode to it.first } }
        exact.minByOrNull { it.second }?.let { return it.first }
        val close = modes.mapNotNull { mode -> multiple(mode)?.takeIf { it.second < 0.002f }?.let { mode to it } }
        return close.minWithOrNull(compareBy<Pair<DisplayMode, Pair<Int, Float>>> { it.second.second }.thenBy { it.second.first })?.first
    }
}
