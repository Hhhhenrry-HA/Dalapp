package com.henry.dalapp.env

internal data class PatchQuote(val start: Int, val end: Int, val text: String, val index: Int)

// Numeric values and dotted versions stay indivisible; Han characters align individually.
private val mergeTokens = Regex(
    """[+-]?(?:[0-9]+(?:,[0-9]{3}(?![0-9]))*(?:\.[0-9]+)*|\.[0-9]+)(?:[eE][+-]?[0-9]+)?[A-Za-z0-9_${'$'}-]*|(?:(?!\p{sc=Han})[\p{L}\p{M}\p{N}_${'$'}-])+(?:\.[0-9]+[A-Za-z0-9_${'$'}-]*)*|\r\n|(?s:.)""",
)
private val locationOrder = compareBy<PatchQuote> { it.start }.thenBy { it.end }

internal fun mergePatchQuotes(original: String, quotes: List<PatchQuote>, conflict: (Int, Int) -> Nothing): String {
    val ordered = quotes.filter { original.substring(it.start, it.end) != it.text }.sortedWith(locationOrder)
    for (i in 1 until ordered.size) {
        val a = ordered[i - 1]
        val b = ordered[i]
        if (a.start == b.start && a.end == b.end && a.text != b.text) conflict(a.index, b.index)
    }
    return buildString {
        var pos = 0
        fun write(change: PatchQuote) {
            append(original, pos, change.start).append(change.text)
            pos = change.end
        }
        var i = 0
        while (i < ordered.size) {
            val first = ordered[i++]
            var end = first.end
            var j = i
            while (j < ordered.size && ordered[j].start < end) end = maxOf(end, ordered[j++].end)
            if (j == i) {
                write(first)
                continue
            }
            val edits = ordered.subList(i - 1, j).flatMap { changes(original, it) }
                .sortedWith(locationOrder.thenBy { it.index })
            var previous: PatchQuote? = null
            var witnesses = emptyList<PatchQuote>()
            var n = 0
            while (n < edits.size) {
                var edit = edits[n++]
                val startOfGroup = n - 1
                while (n < edits.size && edits[n].start == edit.start && edits[n].end == edit.end) n++
                val sameLocation = edits.subList(startOfGroup, n)
                val current = sameLocation.map { quotes[it.index] }
                val different = sameLocation.firstOrNull { it.text != edit.text }
                if (different != null) {
                    if (edit.start != edit.end) conflict(edit.index, different.index)
                    var left: PatchQuote? = null
                    var right: PatchQuote? = null
                    for (change in sameLocation) {
                        val source = quotes[change.index]
                        when (edit.start) {
                            source.end -> {
                                left?.let { if (it.text != change.text) conflict(it.index, change.index) }
                                left = change
                            }
                            source.start -> {
                                right?.let { if (it.text != change.text) conflict(it.index, change.index) }
                                right = change
                            }
                            else -> conflict(change.index, sameLocation.first { it.text != change.text }.index)
                        }
                    }
                    // Distinct insertions at a shared boundary must be witnessed on opposite sides.
                    if (left == null || right == null) conflict(edit.index, different.index)
                    edit = edit.copy(text = left.text + right.text)
                }
                if (previous != null) {
                    if (previous.end > edit.start) conflict(previous.index, edit.index)
                    if (previous.end == edit.start && (previous.start == previous.end || edit.start == edit.end)) {
                        val separateLine = if (previous.start == previous.end) previous.text.lastOrNull() in listOf('\r', '\n')
                            else edit.text.firstOrNull() in listOf('\r', '\n')
                        val separateSpans = witnesses.any { a -> current.any { b -> a.end <= b.start || b.end <= a.start } }
                        if (!separateLine && !separateSpans) conflict(previous.index, edit.index)
                    }
                }
                write(edit)
                previous = edit
                witnesses = current
            }
            i = j
        }
        append(original, pos, original.length)
    }
}

private fun changes(original: String, quote: PatchQuote): List<PatchQuote> {
    val before = mergeTokens.findAll(original.substring(quote.start, quote.end)).map { it.value }.toList()
    val after = mergeTokens.findAll(quote.text).map { it.value }.toList()
    val prefix = (0 until minOf(before.size, after.size)).firstOrNull { before[it] != after[it] }
        ?: minOf(before.size, after.size)
    var tailBefore = before.size
    var tailAfter = after.size
    while (tailBefore > prefix && tailAfter > prefix && before[tailBefore - 1] == after[tailAfter - 1]) {
        tailBefore--
        tailAfter--
    }
    val left = before.subList(prefix, tailBefore)
    val right = after.subList(prefix, tailAfter)
    // If diff work would be excessive, keep this verified replacement intact; never guess a merge.
    val alignment = tokenAlignment(left, right) ?: return listOf(quote)
    var pos = quote.start + before.subList(0, prefix).sumOf { it.length }
    var a = 0
    var b = 0
    return buildList {
        fun replaceUntil(i: Int, j: Int) {
            if (a == i && b == j) return
            val end = pos + left.subList(a, i).sumOf { it.length }
            add(PatchQuote(pos, end, right.subList(b, j).joinToString(""), quote.index))
            pos = end
        }
        for ((i, j) in alignment) {
            replaceUntil(i, j)
            pos += left[i].length
            a = i + 1
            b = j + 1
        }
        replaceUntil(left.size, right.size)
    }
}

// Bounded Myers shortest-edit alignment. It only decomposes already verified spans;
// a matching token here is not permission to select a different location in the file.
private fun tokenAlignment(before: List<String>, after: List<String>): List<Pair<Int, Int>>? {
    if (before.isEmpty() || after.isEmpty()) return emptyList()
    val maxDistance = minOf(before.size.toLong() + after.size, 1024).toInt()
    if (kotlin.math.abs(before.size - after.size) > maxDistance) return null
    val trace = ArrayList<IntArray>()
    for (d in 0..maxDistance) {
        val row = IntArray(d + 1)
        val previous = trace.lastOrNull()
        for (i in 0..d) {
            val k = 2 * i - d
            var x = when {
                previous == null -> 0
                i == 0 || (i < d && previous[i - 1] < previous[i]) -> previous[i]
                else -> previous[i - 1] + 1
            }
            var y = x - k
            while (x < before.size && y < after.size && before[x] == after[y]) { x++; y++ }
            row[i] = x
            if (x == before.size && y == after.size) return traceMatches(trace, x, y)
        }
        trace.add(row)
    }
    return null
}

private fun traceMatches(trace: List<IntArray>, endX: Int, endY: Int): List<Pair<Int, Int>> {
    var x = endX
    var y = endY
    val matches = mutableListOf<Pair<Int, Int>>()
    for (d in trace.size downTo 1) {
        val k = x - y
        val i = (k + d) / 2
        val row = trace[d - 1]
        val down = i == 0 || (i < d && row[i - 1] < row[i])
        val previousX = row[if (down) i else i - 1]
        val previousY = previousX - if (down) k + 1 else k - 1
        while (x > previousX && y > previousY) matches.add(--x to --y)
        x = previousX
        y = previousY
    }
    while (x > 0 && y > 0) matches.add(--x to --y)
    return matches.asReversed()
}
