package dev.streamshelf.app

import kotlin.math.abs

internal object MiniPlayerGestures {
    fun dismiss(dx: Float, dy: Float, playerY: Float, parentHeight: Int, playerHeight: Int, density: Float): Boolean =
        dy > 56 * density && dy > abs(dx) &&
            playerY >= (parentHeight - playerHeight - 16 * density).coerceAtLeast(0f)

    fun hiddenEdge(x: Float, width: Int, parentWidth: Int, velocityX: Float, flingSpeed: Int): Int = when {
        x < -width * .25f || velocityX < -flingSpeed && x < parentWidth * .2f -> -1
        x + width > parentWidth + width * .25f || velocityX > flingSpeed && x + width > parentWidth * .8f -> 1
        else -> 0
    }
}
