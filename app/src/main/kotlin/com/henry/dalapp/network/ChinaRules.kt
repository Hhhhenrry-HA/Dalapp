package com.henry.dalapp.network

import android.content.Context
import java.net.IDN
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale

// Pinned LF snapshots; origins and upstream licenses are in assets/china-rules/NOTICE.txt.
private const val DOMAIN_SHA256 = "4da5aadbd4b50dda93443018650a8cdfc4fa1a03063826f3dc3d51a013da4c87"
private const val CIDR_SHA256 = "d4e42235fe50d2ee20ed60522776d99ad055ae4175a5ee485720214ed645bfe9"

/** Only classifiers: no DNS lookup, network access or routing side effects. */
internal class ChinaRules private constructor(
    private val full: Set<String>,
    private val suffix: Set<String>,
    private val ipv4: PrefixTrie,
    private val ipv6: PrefixTrie,
) {
    fun matchesDomain(host: String): Boolean {
        val domain = canonicalDomain(host) ?: return false
        // A single label is not a public destination; let the caller handle local names.
        if ('.' !in domain) return false
        if (domain in full) return true
        var candidate = domain
        while (true) {
            if (candidate in suffix) return true
            val dot = candidate.indexOf('.')
            if (dot < 0) return false
            candidate = candidate.substring(dot + 1)
        }
    }

    fun matchesAddress(address: InetAddress): Boolean {
        // IPv4-mapped IPv6 objects can be supplied directly by callers even though the JDK
        // usually converts their textual form to Inet4Address before returning it.
        val bytes = address.address
        return when {
            bytes.size == 4 -> ipv4.matches(bytes, 0)
            bytes.size != 16 -> false
            bytes[10] == (-1).toByte() && bytes[11] == (-1).toByte() && (0 until 10).all { bytes[it] == 0.toByte() } ->
                ipv4.matches(bytes, 12)
            else -> ipv6.matches(bytes, 0)
        }
    }

    companion object {
        /** Call on IO. An absent, damaged or incompatible snapshot aborts the entire load. */
        fun load(context: Context): ChinaRules {
            fun read(name: String, expected: String): String {
                val text = context.assets.open("china-rules/$name").use { it.readBytes() }
                    .decodeToString(throwOnInvalidSequence = true).replace("\r\n", "\n")
                val hash = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
                    .joinToString("") { "%02x".format(it) }
                check(hash == expected) { "Unexpected China rule asset: $name" }
                return text
            }
            return parse(read("domains.txt", DOMAIN_SHA256), read("cidr.txt", CIDR_SHA256))
        }

        internal fun parse(domains: String, cidrs: String): ChinaRules {
            val full = HashSet<String>()
            val suffix = HashSet<String>()
            for (line in domains.lineSequence().filter(String::isNotEmpty)) {
                val rule = line.substring(2)
                require(canonicalDomain(rule) == rule) { "Invalid domain rule" }
                when (line.take(2)) {
                    "F " -> full.add(rule)
                    "D " -> suffix.add(rule)
                    else -> throw IllegalArgumentException("Unknown domain rule type")
                }
            }
            val ipv4 = PrefixTrie()
            val ipv6 = PrefixTrie()
            for (line in cidrs.lineSequence().filter(String::isNotEmpty)) {
                val address = line.substringBefore('/')
                val limit = line.substringAfter('/', "").toIntOrNull() ?: error("Invalid CIDR length")
                val bytes = if (':' in address) {
                    ipv6Bytes(address)
                } else {
                    val parts = address.split('.')
                    require(parts.size == 4)
                    ByteArray(4) { i ->
                        val part = parts[i]
                        require(part.length in 1..3 && part.all { it in '0'..'9' })
                        requireNotNull(part.toIntOrNull()?.takeIf { it in 0..255 }).toByte()
                    }
                }
                require(limit in 1..bytes.size * 8)
                require((limit until bytes.size * 8).none { bit(bytes, it, 0) != 0 }) { "Noncanonical CIDR" }
                (if (bytes.size == 4) ipv4 else ipv6).add(bytes, limit)
            }
            require((full.isNotEmpty() || suffix.isNotEmpty()) && !ipv4.isEmpty && !ipv6.isEmpty) { "Incomplete China rules" }
            return ChinaRules(full, suffix, ipv4, ipv6)
        }
    }
}

private fun canonicalDomain(value: String): String? {
    if (value.isEmpty() || value.length > 254 || ':' in value) return null
    val ascii = try {
        if (value.any { it.code > 127 }) IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES) else value
    } catch (_: IllegalArgumentException) {
        return null
    }
    val domain = ascii.removeSuffix(".").lowercase(Locale.ROOT)
    if (domain.length !in 1..253 || domain.all { it in "0123456789." }) return null
    return domain.takeIf { name -> name.split('.').all { label ->
        label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    } }
}

// The asset uses hexadecimal IPv6 only, with optional :: compression. Parse directly so
// invalid snapshot rows cannot reach the platform's hostname resolver.
private fun ipv6Bytes(value: String): ByteArray {
    fun groups(side: String): List<Int> = if (side.isEmpty()) emptyList() else side.split(':').map { it ->
        require(it.length in 1..4 && it.all { c -> c in "0123456789abcdefABCDEF" }) { "Invalid IPv6 group" }
        it.toInt(16)
    }
    val split = value.split("::", limit = 2)
    val left = groups(split[0])
    val right = if (split.size == 2) groups(split[1]) else emptyList()
    if (split.size == 2) require(left.size + right.size < 8) else require(left.size == 8)
    val bytes = ByteArray(16)
    fun write(values: List<Int>, offset: Int) {
        for ((index, group) in values.withIndex()) {
            bytes[(index + offset) * 2] = (group ushr 8).toByte()
            bytes[(index + offset) * 2 + 1] = group.toByte()
        }
    }
    write(left, 0)
    write(right, 8 - right.size)
    return bytes
}

private fun bit(bytes: ByteArray, index: Int, offset: Int) =
    (bytes[offset + (index ushr 3)].toInt() ushr (7 - (index and 7))) and 1

/** Two primitive child slots per node. A negative node ID denotes a covered prefix. */
private class PrefixTrie {
    private var children = IntArray(64)
    private var size = 1
    val isEmpty get() = children[0] == 0 && children[1] == 0

    fun add(bytes: ByteArray, limit: Int) {
        var node = 0
        for (i in 0 until limit) {
            val slot = node * 2 + bit(bytes, i, 0)
            var child = children[slot]
            if (child < 0) return
            if (i == limit - 1) {
                children[slot] = -1
                return
            }
            if (child == 0) {
                child = size++
                if (size * 2 > children.size) children = children.copyOf(children.size * 2)
                children[slot] = child
            }
            node = child
        }
    }

    fun matches(bytes: ByteArray, offset: Int): Boolean {
        var node = 0
        for (i in 0 until (bytes.size - offset) * 8) {
            node = children[node * 2 + bit(bytes, i, offset)]
            if (node <= 0) return node < 0
        }
        return false
    }
}
