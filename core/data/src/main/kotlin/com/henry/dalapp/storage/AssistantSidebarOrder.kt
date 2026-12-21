package com.henry.dalapp.storage

/** Device-local navigation order. Keys identify assistants, never their names or connection state. */
object AssistantSidebarOrder {
    fun reconcile(previous: List<String>, available: List<String>): List<String> {
        val known = available.toHashSet()
        return (previous.filter(known::contains) + available).distinct()
    }

    /** Swap visible neighbors without disturbing a temporarily unavailable assistant's saved slot. */
    internal fun move(order: List<String>, visible: Set<String>, id: String, upward: Boolean): List<String> {
        val origin = order.indexOf(id)
        if (origin < 0 || id !in visible) return order
        val candidates = if (upward) origin - 1 downTo 0 else origin + 1 until order.size
        val neighbor = candidates.firstOrNull { order[it] in visible } ?: return order
        return order.toMutableList().also { next ->
            next[origin] = order[neighbor]
            next[neighbor] = id
        }
    }

    /** A portable backup can reorder its own local assistants only. Other entries keep their relative order. */
    internal fun restore(order: List<String>, portable: List<String>): List<String> {
        val restored = portable.toHashSet()
        val ranks = portable.iterator()
        return order.map { if (it in restored) ranks.next() else it } + ranks.asSequence().toList()
    }
}
