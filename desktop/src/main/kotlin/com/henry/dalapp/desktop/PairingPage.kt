package com.henry.dalapp.desktop

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.host.LocalPairing
import java.awt.Component
import java.awt.GridBagLayout
import java.awt.image.BufferedImage
import javax.swing.*

private const val UPDATING = "正在更新二维码…"

internal fun pairingCode(payload: String): BufferedImage {
    val pixels = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
    return BufferedImage(pixels.width, pixels.height, BufferedImage.TYPE_BYTE_BINARY).apply {
        for (y in 0 until height) for (x in 0 until width) setRGB(x, y, if (pixels[x, y]) 0 else 0xffffff)
    }
}

/** Only the local window requests a code. An expired or dismissed code on the same network
 * stays invalid until an explicit refresh; changing networks never reuses the previous code. */
internal class PairingPage : JPanel(GridBagLayout()) {
    private val heading = label(size = 22, bold = true)
    private val instruction = label(size = 14).apply { putClientProperty("sub", true) }
    private val guide = label("我 → 设备管理 → 添加设备 → 扫码连接电脑", 13)
    private val image = JLabel().apply { accessibleContext.accessibleName = "连接这台电脑的二维码" }
    private val status = label(size = 13, muted = true)
    private val refresh = button("刷新二维码") { requestRefresh() }.apply { putClientProperty("tone", "pill") }
    private val otherDevice = button("我有其他设备的邀请  ›") { usageRequested = true }.apply { putClientProperty("sub", true) }
    private var lastAddress: String? = null
    private var displayed: LanInvite? = null
    private var refreshing = false
    val displayedCode get() = displayed?.code
    var usageRequested = false

    init {
        add(stack().apply {
            listOf(heading, instruction, guide, image, status, refresh, otherDevice).forEachIndexed { index, item ->
                if (index > 0) add(Box.createVerticalStrut(if (item === image) 14 else 8))
                item.alignmentX = Component.CENTER_ALIGNMENT
                add(item)
            }
        })
        unavailable()
    }

    fun issueAddress(page: LocalPairing): String? {
        if (page.paired || usageRequested) return null
        val address = page.addresses.singleOrNull() ?: return null
        return address.takeIf { refreshing || page.invite == null && it != lastAddress }
    }

    fun requestRefresh() {
        refreshing = true
        refresh.isEnabled = false
        status.text = UPDATING
        // Keep the code until the host responds: switching to an invitation must still dismiss it.
        image.icon = null
    }

    private fun hideCode() {
        guide.isVisible = false
        refresh.isVisible = false
        image.icon = null
        status.text = ""
    }

    fun unavailable() {
        hideCode()
        heading.text = "正在连接这台电脑…"
        instruction.text = "如果一直无法连接，请重新打开 Dalapp。"
    }

    fun display(page: LocalPairing) {
        val address = page.addresses.singleOrNull()
        if (page.paired || address == null) {
            hideCode()
            displayed = null
            lastAddress = null
            refreshing = false
            heading.text = if (page.paired) "已与手机配对" else "等待连接局域网"
            instruction.text = if (page.paired) "正在打开消息…" else "请接入网线或 Wi-Fi，连接后会自动显示二维码。"
            return
        }
        heading.text = "用手机扫码连接这台电脑"
        instruction.text = "手机和电脑连到同一网络，打开手机 Dalapp"
        guide.isVisible = true
        val invite = page.invite?.let { LanInvite.parse(it) }
        if (invite != displayed || invite != null && image.icon == null) {
            image.icon = invite?.let { ImageIcon(pairingCode(it.encode())) }
            displayed = invite
        }
        if (invite != null) {
            lastAddress = invite.address
            refreshing = false
        }
        status.text = when {
            invite != null -> "仅限本人  ·  只需配对一次  ·  ${page.remainingSeconds} 秒后失效"
            lastAddress != address -> UPDATING
            else -> "二维码已失效，请刷新。"
        }
        refresh.isVisible = !refreshing && lastAddress == address
        refresh.isEnabled = true
    }
}
