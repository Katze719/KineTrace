package dev.kinetrace

import android.os.PowerManager
import android.util.Range
import kotlin.math.abs
import kotlin.math.roundToInt

// Only regular capture sessions can deliver the YUV analysis stream alongside
// the preview. High-speed recording ranges alone do not qualify.
internal fun previewRate(ranges: Array<Range<Int>>, normal: Range<Int>,
                         previewNs: Long, analysisNs: Long): Range<Int> {
    if (previewNs <= 0 || analysisNs <= 0) return normal
    val limit = (1e9 / maxOf(previewNs,analysisNs)).roundToInt().coerceAtMost(60)
    // Prefer a flexible exposure range when the camera also offers fixed 60.
    return ranges.filter { it.upper > normal.upper && it.upper <= limit }
        .minWithOrNull(compareByDescending<Range<Int>> { it.upper }.thenBy { abs(it.lower-30) })
        ?: normal
}

internal fun maskIntervalMs(thermal: Int, quality: Float): Long = when {
    thermal >= PowerManager.THERMAL_STATUS_SEVERE -> 500L
    thermal >= PowerManager.THERMAL_STATUS_MODERATE || quality >= 2 -> 300L
    thermal >= PowerManager.THERMAL_STATUS_LIGHT || quality >= 1 -> 150L
    else -> 67L
}

// Camera handler only. If the main thread regularly coalesces frames, leave
// CPU/GPU time for the preview between mask passes. Optical flow continues
// on every available camera frame.
internal class MaskPacer {
    private var averageMs = 0L
    private var frames = 0
    private var skipped = 0
    private var limited = false

    fun measured(ms: Long) {
        averageMs = if (averageMs == 0L) ms else (3*averageMs + ms)/4
    }

    fun preview(queued: Boolean) {
        if (!queued) skipped++
        if (++frames < 30) return
        if (skipped >= 6) limited = true
        if (skipped <= 2) limited = false
        frames = 0
        skipped = 0
    }

    fun interval(thermal: Int, quality: Float): Long {
        val minimum = maskIntervalMs(thermal,quality)
        return if (limited) maxOf(minimum,(averageMs*5/4).coerceAtMost(150L)) else minimum
    }
}
