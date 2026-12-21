package com.henry.dalapp.update

import java.math.BigInteger

/** Release precedence for GitHub tags and add-on compatibility ranges. Build metadata is not ordered. */
class SemVersion(val raw: String) : Comparable<SemVersion> {
    private val numbers: List<BigInteger>
    private val preview: List<Identifier>

    init {
        val tag = raw.trim().substringBefore('+').trimStart('v', 'V')
        numbers = tag.substringBefore('-').split('.').map { it.toBigIntegerOrNull() ?: BigInteger.ZERO }
            .dropLastWhile { it.signum() == 0 }
        val suffix = tag.substringAfter('-', "")
        preview = if (suffix.isBlank()) emptyList() else suffix.split('.').map { part ->
            if (part.isNotEmpty() && part.all { it in '0'..'9' }) Identifier(number = part.toBigInteger())
            else Identifier(text = part)
        }
    }

    override fun compareTo(other: SemVersion): Int {
        val releaseOrder = numbers.lexicalOrder(other.numbers)
        if (releaseOrder != 0) return releaseOrder
        // A stable release follows every preview with the same core version.
        if (preview.isEmpty() != other.preview.isEmpty()) return if (preview.isEmpty()) 1 else -1
        return preview.lexicalOrder(other.preview)
    }

    override fun equals(other: Any?) = other is SemVersion && numbers == other.numbers && preview == other.preview
    override fun hashCode() = 31 * numbers.hashCode() + preview.hashCode()

    // Numeric identifiers sort before text; comparison must not depend on machine integer width.
    private data class Identifier(val number: BigInteger? = null, val text: String = "") : Comparable<Identifier> {
        override fun compareTo(other: Identifier): Int = when {
            number == null -> if (other.number == null) text.compareTo(other.text) else 1
            other.number == null -> -1
            else -> number.compareTo(other.number)
        }
    }
}

private fun <T : Comparable<T>> List<T>.lexicalOrder(other: List<T>): Int {
    for (index in 0 until minOf(size, other.size)) {
        val order = this[index].compareTo(other[index])
        if (order != 0) return order
    }
    return size.compareTo(other.size)
}
