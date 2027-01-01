package app.fgallery.core

/** Places square tiles in rows below a heading for each group. [groups] holds the number of tiles in each. */
class Plan(private val groups: IntArray, val columns: Int, private val width: Int, private val gap: Int, private val heading: Int, private val above: Int) {
    val tile = (width - gap * (columns - 1)) / columns.toFloat()
    val step = tile + gap
    private val starts = IntArray(groups.size + 1)
    private val tops = FloatArray(groups.size + 1)
    val count get() = starts[groups.size]
    val height get() = tops[groups.size]

    init {
        tops[0] = above.toFloat()
        for (g in groups.indices) {
            starts[g + 1] = starts[g] + groups[g]
            tops[g + 1] = tops[g] + heading + rows(g) * step
        }
    }

    private fun rows(g: Int) = (groups[g] + columns - 1) / columns

    /** The last group that starts at or before this. */
    private fun search(test: (Int) -> Boolean): Int {
        var low = 0
        var high = groups.size - 1
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (test(middle)) low = middle else high = middle - 1
        }
        return low
    }

    fun groupAt(y: Float) = search { tops[it] <= y }
    fun groupOf(index: Int) = search { starts[it] <= index }
    fun topOf(group: Int) = tops[group]
    fun startOf(group: Int) = starts[group]

    fun left(index: Int) = (index - starts[groupOf(index)]) % columns * step
    fun top(index: Int): Float {
        val g = groupOf(index)
        return tops[g] + heading + (index - starts[g]) / columns * step
    }

    /** The tile under a point, or -1. */
    fun indexAt(x: Float, y: Float): Int {
        if (count == 0) return -1
        val g = groupAt(y)
        val inside = y - tops[g] - heading
        if (inside < 0 || x < 0) return -1
        val i = (inside / step).toInt() * columns + (x / step).toInt().coerceAtMost(columns - 1)
        return if (i < groups[g]) starts[g] + i else -1
    }

    /** The tile closest to a point, for keeping the place when the columns change. */
    fun nearest(x: Float, y: Float): Int {
        if (count == 0) return -1
        val g = groupAt(y)
        val row = ((y - tops[g] - heading) / step).toInt().coerceIn(0, maxOf(0, rows(g) - 1))
        val i = row * columns + (x / step).toInt().coerceIn(0, columns - 1)
        return starts[g] + i.coerceAtMost(groups[g] - 1)
    }

    /** The first tile of the row that is at or below this height. */
    fun firstFrom(y: Float): Int {
        if (count == 0) return 0
        val g = groupAt(y)
        val row = ((y - tops[g] - heading) / step).toInt().coerceAtLeast(0)
        return (starts[g] + row * columns).coerceAtMost(starts[g + 1])
    }
}
