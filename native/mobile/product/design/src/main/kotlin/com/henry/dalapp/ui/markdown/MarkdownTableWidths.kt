package com.henry.dalapp.ui.markdown

/** Short columns stop at their natural width. A viewport smaller than the readable widths scrolls. */
internal fun markdownTableColumnWidths(preferred: IntArray, viewport: Int, readable: Int): IntArray {
    val minimums = IntArray(preferred.size) { minOf(preferred[it], readable) }
    if (minimums.sum() >= viewport) return minimums
    if (preferred.sum() <= viewport) return preferred

    // Release unused shares from short columns to columns that can use them.
    var remaining = viewport
    val widths = IntArray(preferred.size)
    preferred.indices.sortedBy { preferred[it] }.forEachIndexed { index, column ->
        val width = minOf(preferred[column], remaining / (preferred.size - index))
        widths[column] = width
        remaining -= width
    }
    return widths
}
