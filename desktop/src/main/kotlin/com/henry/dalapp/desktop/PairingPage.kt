package com.henry.dalapp.desktop

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.host.LocalPairing
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagLayout
import java.awt.image.BufferedImage
import javax.swing.*

internal fun pairingCode(payload: String): BufferedImage {
    val pixels = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
    return BufferedImage(pixels.width, pixels.height, BufferedImage.TYPE_BYTE_BINARY).apply {
        for (y in 0 until height) for (x in 0 until width) setRGB(x, y, if (pixels[x, y]) 0 else 0xffffff)
    }
}

/** Never cache or log the invite. Redraw only when the host has issued a different code. */
internal class PairingPage : JPanel(GridBagLayout()) {
    private val heading = line("正在连接这台电脑…", 22, true)
    private val instruction = line("", 14)
    private val image = JLabel().apply { alignmentX = Component.CENTER_ALIGNMENT }
    private val status = line("", 13)
    private val addresses = JComboBox<String>().apply {
        maximumSize = Dimension(200, 30)
        accessibleContext.accessibleName = "电脑的局域网地址"
    }
    private val refresh = JButton("刷新二维码").apply {
        alignmentX = Component.CENTER_ALIGNMENT
        addActionListener { request() }
    }
    private var selected: List<String> = emptyList()
    private var rendering = false
    private var previous: String? = null
    var requested: String? = null
    val displayedCode get() = previous?.let { LanInvite.parse(it).code }
    var usageRequested = false
    private val useFamily = JButton("使用其他设备上的好友").apply {
        alignmentX = Component.CENTER_ALIGNMENT
        addActionListener { usageRequested = true }
    }

    init {
        background = Color(0xfffdf9)
        addresses.addActionListener { if (!rendering) request() }
        add(JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            listOf(heading, instruction, image, status, addresses, refresh, useFamily).forEachIndexed { index, item ->
                if (index > 0) add(Box.createVerticalStrut(if (index == 2) 18 else 10))
                add(item)
            }
        })
        hideCode()
    }

    private fun request() {
        requested = addresses.selectedItem as? String
        refresh.isEnabled = false
        status.text = "正在更新…"
        image.icon = null
        previous = null
    }

    private fun line(text: String, size: Int, bold: Boolean = false) = JLabel(text).apply {
        alignmentX = Component.CENTER_ALIGNMENT
        font = Font("Microsoft YaHei UI", if (bold) Font.BOLD else Font.PLAIN, size)
        foreground = Color(if (bold) 0x2b2622 else 0x5b534b)
    }

    private fun hideCode() {
        addresses.isVisible = false
        refresh.isVisible = false
        previous = null
        image.icon = null
        status.text = ""
    }

    fun unavailable() {
        hideCode()
        heading.text = "正在连接这台电脑…"
        instruction.text = "如果一直无法连接，请重新打开 Dalapp。"
    }

    fun display(page: LocalPairing) {
        if (page.paired || page.addresses.isEmpty()) {
            hideCode()
            heading.text = if (page.paired) "已与手机配对" else "请先连接局域网"
            instruction.text = if (page.paired) "在手机上同步模型服务，再为这台电脑添加好友。" else "请把手机和电脑连到同一个网络。"
            return
        }
        heading.text = "用手机扫码添加这台电脑"
        instruction.text = "手机 Dalapp → 我 → 设备管理 → 添加设备 → 扫码连接电脑"
        val payload = page.invite
        rendering = true
        try {
            if (selected != page.addresses) {
                selected = page.addresses
                addresses.model = DefaultComboBoxModel(selected.toTypedArray())
            }
            if (previous != payload) {
                image.icon = payload?.let { ImageIcon(pairingCode(it)) }
                if (payload != null) addresses.selectedItem = LanInvite.parse(payload).address
                previous = payload
            }
        } finally { rendering = false }
        addresses.isVisible = selected.size > 1
        refresh.isVisible = true
        refresh.isEnabled = true
        status.text = if (payload == null) "二维码已失效，请刷新。" else "请在 ${page.remainingSeconds} 秒内扫码，仅限本人使用。"
    }
}
