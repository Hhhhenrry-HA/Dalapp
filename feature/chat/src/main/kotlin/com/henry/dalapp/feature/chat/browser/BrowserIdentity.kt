package com.henry.dalapp.feature.chat.browser

/** One phone login. A missing name is allocated on first use; empty means the user opted out. */
internal class BrowserIdentity(
    private val read: () -> String?,
    private val store: (String?) -> Unit,
    private val fresh: () -> String,
) {
    val enabled get() = read() != ""
    val current get() = read()?.takeIf { it.isNotEmpty() }

    fun persistent(): String? {
        val name = read() ?: fresh().also(store)
        return name.ifEmpty { null }
    }

    /** Revoke the mapping before returning the old profile for erasure. */
    fun reset(keep: Boolean): String? {
        val previous = current
        store(if (keep) null else "")
        return previous
    }
}

/** Only these names are owned by a run. The shared profile never enters the cleanup set. */
internal class BrowserRun(val owner: String) {
    private val temporary = mutableMapOf<Partition, String>()
    enum class Partition { OFFLINE, PUBLIC, PRIVATE }

    fun profile(mode: BrowserMode, identity: BrowserIdentity, fresh: () -> String): String {
        val partition = when (mode) {
            BrowserMode.OFFLINE -> Partition.OFFLINE
            BrowserMode.STATIC, BrowserMode.PUBLIC -> Partition.PUBLIC
            BrowserMode.INCOGNITO -> Partition.PRIVATE
            BrowserMode.INTERACTIVE -> identity.persistent()?.let { return it } ?: Partition.PRIVATE
        }
        return temporary.getOrPut(partition, fresh)
    }

    fun release(include: (Partition) -> Boolean = { true }): List<String> =
        temporary.keys.filter(include).mapNotNull(temporary::remove)
}
