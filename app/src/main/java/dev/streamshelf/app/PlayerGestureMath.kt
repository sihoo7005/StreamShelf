package dev.streamshelf.app

import kotlin.math.max

/** Pixel-space bounds for zoomed, centered video surfaces. */
object PlayerGestureMath {
    fun clampPan(value: Float, surfaceSize: Int, zoom: Float): Float {
        val limit = max(0f, surfaceSize.toFloat() * (zoom - 1f) / 2f)
        return value.coerceIn(-limit, limit)
    }

    /** duration <= 0 means unknown/live; negative positions are always prevented. */
    fun seekTarget(positionMs: Long, durationMs: Long, deltaSeconds: Int): Long {
        val candidate = (positionMs + deltaSeconds * 1000L).coerceAtLeast(0L)
        return if (durationMs > 0) candidate.coerceAtMost(durationMs) else candidate
    }
}
