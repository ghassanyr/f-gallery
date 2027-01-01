package app.fgallery.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What is kept of a picture, as fractions of it. [turns] are quarter turns clockwise, and the edges are those of the
 * picture after turning, as it is seen on the screen.
 */
data class Crop(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f, val turns: Int = 0) {
    val whole get() = left < TINY && top < TINY && right > 1 - TINY && bottom > 1 - TINY
    val changed get() = !whole || turns != 0

    /** Another quarter turn clockwise. The same part stays. */
    fun turn() = Crop(1 - bottom, left, 1 - top, right, (turns + 1) % 4)

    /** Moves the edges in [edges], or everything if there are none. Never smaller than [minW] and [minH]. */
    fun drag(edges: Int, dx: Float, dy: Float, minW: Float, minH: Float): Crop {
        if (edges == 0) {
            val x = dx.coerceIn(-left, 1 - right)
            val y = dy.coerceIn(-top, 1 - bottom)
            return copy(left = left + x, right = right + x, top = top + y, bottom = bottom + y)
        }
        return copy(
            left = if (edges and LEFT != 0) (left + dx).coerceIn(0f, max(0f, right - minW)) else left,
            right = if (edges and RIGHT != 0) (right + dx).coerceIn(min(1f, left + minW), 1f) else right,
            top = if (edges and TOP != 0) (top + dy).coerceIn(0f, max(0f, bottom - minH)) else top,
            bottom = if (edges and BOTTOM != 0) (bottom + dy).coerceIn(min(1f, top + minH), 1f) else bottom,
        )
    }

    /** Left, top, right and bottom in pixels of a picture that is [w] x [h] before turning. */
    fun pixels(w: Int, h: Int): IntArray {
        var c = this
        while (c.turns != 0) c = c.turn()
        val l = (c.left * w).roundToInt().coerceIn(0, w - 1)
        val t = (c.top * h).roundToInt().coerceIn(0, h - 1)
        return intArrayOf(l, t, (c.right * w).roundToInt().coerceIn(l + 1, w), (c.bottom * h).roundToInt().coerceIn(t + 1, h))
    }

    companion object {
        const val LEFT = 1
        const val TOP = 2
        const val RIGHT = 4
        const val BOTTOM = 8
        private const val TINY = .002f
        private val UPRIGHT = listOf(1, 6, 3, 8)
        private val MIRRORED = listOf(2, 7, 4, 5)

        /** The Exif orientation of a picture that is turned clockwise some more. */
        fun orientation(now: Int, turns: Int): Int {
            val ring = if (now in MIRRORED) MIRRORED else UPRIGHT
            return ring[(max(0, ring.indexOf(now)) + turns) % 4]
        }
    }
}
