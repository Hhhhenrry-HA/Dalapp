package com.henry.dalapp.server

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer

internal data class LanDefaultRoute(val metric: Long, val gateway: Inet4Address)

internal data class LanCandidate(
    val ip: Inet4Address, val prefixLength: Int, val index: Int,
    val type: Int, val hardware: Boolean, val up: Boolean,
    val interfaceMetric: Long, val route: LanDefaultRoute?,
) {
    // A physical adapter can carry multiple private subnets. Prefer the one containing its gateway.
    fun onGatewaySubnet(): Boolean {
        val gateway = route?.gateway ?: return false
        if (prefixLength !in 1..32) return false
        val different = ByteBuffer.wrap(ip.address).int xor ByteBuffer.wrap(gateway.address).int
        return different ushr (32 - prefixLength) == 0
    }
}

private const val ETHERNET = 6
private const val IEEE_802_11 = 71

/** Default routes use the Windows cost (route + interface). A LAN without a gateway is still usable.
 * Neither enumeration order, adapter names, nor particular RFC 1918 ranges imply a real LAN. */
internal fun selectLanAddress(candidates: List<LanCandidate>): Inet4Address? = candidates.asSequence()
    .filter { it.up && it.hardware && (it.type == ETHERNET || it.type == IEEE_802_11) && it.ip.isSiteLocalAddress }
    .minWithOrNull(compareBy<LanCandidate>(
        { it.route == null }, { it.interfaceMetric + (it.route?.metric ?: 0L) },
        { it.index }, { !it.onGatewaySubnet() }, { it.ip.hostAddress },
    ))?.ip

/** IP Helper reads local kernel tables only. In particular, no DNS, test socket or public destination.
 * Match by interface LUID across snapshots, not a localized display name or a recycled index. */
internal fun windowsLanAddress(): Inet4Address? {
    val routes = ipv4Rows(104, ipHelper::GetIpForwardTable2) { row -> // MIB_IPFORWARD_ROW2
        // DestinationPrefix.PrefixLength == 0, non-expired, not a loopback route.
        if (row.getByte(40).toInt() != 0 || row.getInt(76) == 0 || row.getByte(92).toInt() != 0) null
        else row.getLong(0) to LanDefaultRoute(row.uint(84), row.ipv4(48))
    }.groupBy({ it.first }, { it.second }).mapValues { (_, routes) -> routes.minBy { it.metric } }

    val candidates = ipv4Rows(80, ipHelper::GetUnicastIpAddressTable) { row -> // MIB_UNICASTIPADDRESS_ROW
        val ip = row.ipv4(4)
        // SkipAsSource and DadState: do not advertise an alias, tentative or duplicate address.
        if (!ip.isSiteLocalAddress || row.getByte(61).toInt() != 0 || row.getInt(64) != 4) return@ipv4Rows null
        val luid = row.getLong(32)
        Memory(1352).use { entry -> // MIB_IF_ROW2, then reuse the buffer for the smaller MIB_IPINTERFACE_ROW.
            entry.clear()
            entry.setLong(0, luid)
            if (!interfacePresent(ipHelper.GetIfEntry2(entry))) return@ipv4Rows null
            val type = entry.getInt(1128)
            val hardware = entry.getByte(1152).toInt() and 1 != 0 // InterfaceAndOperStatusFlags.HardwareInterface
            val up = entry.getInt(1156) == 1 // IfOperStatusUp
            entry.clear()
            entry.setShort(0, AF_INET)
            entry.setLong(8, luid)
            if (!interfacePresent(ipHelper.GetIpInterfaceEntry(entry))) return@ipv4Rows null
            LanCandidate(ip, row.getByte(60).toInt(), row.getInt(40), type, hardware, up, entry.uint(148), routes[luid])
        }
    }
    return selectLanAddress(candidates)
}

private const val AF_INET: Short = 2
private val ipHelper by lazy { Native.load("iphlpapi", LanIpHelper::class.java) }
private interface LanIpHelper : StdCallLibrary {
    fun GetIpForwardTable2(family: Short, table: PointerByReference): Int
    fun GetUnicastIpAddressTable(family: Short, table: PointerByReference): Int
    fun FreeMibTable(table: Pointer)
    fun GetIfEntry2(row: Pointer): Int
    fun GetIpInterfaceEntry(row: Pointer): Int
}

private fun interfacePresent(status: Int): Boolean = when (status) {
    0 -> true
    2, 1168 -> false // ERROR_FILE_NOT_FOUND / ERROR_NOT_FOUND: unplugged since the address snapshot.
    else -> throw IOException("Windows LAN interface query failed ($status)")
}

private fun Pointer.uint(offset: Long) = Integer.toUnsignedLong(getInt(offset))
private fun Pointer.ipv4(offset: Long) = InetAddress.getByAddress(getByteArray(offset, 4)) as Inet4Address

// Windows x64 netioapi.h: ULONG NumEntries, alignment padding, then an array of 8-byte-aligned rows.
private inline fun <T : Any> ipv4Rows(
    stride: Long, query: (Short, PointerByReference) -> Int, read: (Pointer) -> T?,
): List<T> {
    val out = PointerByReference()
    val status = query(AF_INET, out)
    if (status != 0) throw IOException("Windows LAN table query failed ($status)")
    val table = out.value
    try {
        return (0 until table.getInt(0)).mapNotNull { read(table.share(8 + it * stride)) }
    } finally { ipHelper.FreeMibTable(table) }
}
