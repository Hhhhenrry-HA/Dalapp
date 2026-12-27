package com.henry.dalapp.desktop

import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.LOCAL_PAIRING
import com.henry.dalapp.server.WindowsLocalHost
import kotlinx.coroutines.*
import java.awt.*
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.IOException
import java.nio.file.Path
import javax.swing.*
import kotlin.coroutines.CoroutineContext

internal object WindowDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = EventQueue.invokeLater(block)
}

fun main(args: Array<String>) {
    val hostMain = args.single()
    EventQueue.invokeLater {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        val window = JFrame("Dalapp").apply {
            defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
            minimumSize = Dimension(370, 540)
            setSize(980, 710)
            setLocationRelativeTo(null)
        }
        val scope = CoroutineScope(SupervisorJob() + WindowDispatcher)
        window.addWindowListener(object : WindowAdapter() {
            override fun windowClosed(event: WindowEvent) = scope.cancel()
        })
        val host = LocalSession(WindowsLocalHost(), hostMain)
        val pairing = PairingPage()
        window.contentPane = pairing
        window.isVisible = true
        scope.launch {
            var attempted = false
            var messages: Messages? = null
            var pairOnly = true
            val keys = com.henry.dalapp.server.WindowsClientKeys()
            while (isActive) {
                try {
                    host.connect()
                    var page = checkNotNull(host.call(HostRequest(LOCAL_PAIRING)).localPairing)
                    if (!page.paired && !attempted && messages == null) {
                        val hasKeys = try { withContext(Dispatchers.IO) { keys.load().isNotEmpty() } }
                            catch (_: Exception) { ensureActive(); true } // The connections page explains a local storage failure.
                        if (hasKeys) pairing.usageRequested = true
                    }
                    if (pairing.usageRequested) {
                        val displayed = pairing.displayedCode
                        if (!page.paired && displayed != null) {
                            page = checkNotNull(host.call(HostRequest(LOCAL_PAIRING, itemId = displayed)).localPairing)
                        }
                        pairing.usageRequested = false
                        pairOnly = false
                    }
                    if (pairOnly && !page.paired && page.addresses.isNotEmpty() && (!attempted || pairing.requested != null)) {
                        val address = pairing.requested?.takeIf { it in page.addresses } ?: page.addresses.first()
                        pairing.requested = null
                        attempted = true
                        page = checkNotNull(host.call(HostRequest(LOCAL_PAIRING, text = address)).localPairing)
                    }
                    if (page.paired || !pairOnly) {
                        if (messages == null) {
                            val prefs = java.util.prefs.Preferences.userNodeForPackage(Messages::class.java)
                            val pair: (() -> Unit)? = if (page.paired) null else ({
                                pairOnly = true; attempted = false
                                pairing.unavailable()
                                window.contentPane = pairing; window.revalidate(); window.repaint()
                            })
                            messages = Messages(scope, host::call, prefs.getBoolean("dark", false), { dark ->
                                try { prefs.putBoolean("dark", dark) }
                                catch (_: SecurityException) { JOptionPane.showMessageDialog(window, "本次外观已更换，但未能保存。") }
                            }, installTray(window), host.serverId, keys, pair, UpdateOffer(scope, host::stopHost))
                            messages.start()
                        } else if (page.paired) messages.paired()
                        if (window.contentPane !== messages) {
                            pairing.display(com.henry.dalapp.host.LocalPairing(page.paired))
                            window.contentPane = messages
                            window.revalidate(); window.repaint()
                        }
                        if (page.paired) break
                    } else pairing.display(page)
                } catch (e: Exception) { ensureActive(); pairing.unavailable() }
                delay(1_500)
            }
        }
    }
}

/** The client never opens the store. A user launching from Start before login startup may start
 * the same bundled host; the host itself serializes competing launches. */
internal class LocalSession(private val pipe: WindowsLocalHost, private val main: String) {
    private var identity: String? = null
    val serverId get() = checkNotNull(identity)
    private var launch: Process? = null
    suspend fun connect() {
        if (identity != null) return
        val ping = try { pipe.request(HostRequest("ping")) } catch (error: IOException) {
            if (launch == null) {
                val jre = Path.of(System.getProperty("java.home"))
                launch = withContext(Dispatchers.IO) {
                    ProcessBuilder(jre.resolve("bin/javaw.exe").toString(), "-cp", jre.parent.resolve("lib").toString() + "\\*",
                        main, "serve").directory(jre.parent.toFile()).start()
                }
            }
            throw error
        }
        check(ping.ok && ping.serverId.isNotBlank())
        identity = ping.serverId
    }

    suspend fun call(request: HostRequest): HostReply {
        require(request.serverId.isEmpty() && request.token.isEmpty())
        return pipe.request(request.copy(serverId = checkNotNull(identity))).also {
            if (!it.ok) throw Rejected(it.error)
        }
    }

    /** Returns once the host no longer answers, so an installer can replace its files. */
    suspend fun stopHost() {
        call(HostRequest(com.henry.dalapp.host.LOCAL_SHUTDOWN))
        repeat(40) {
            delay(250)
            try { pipe.request(HostRequest("ping")) } catch (_: IOException) { return }
        }
        throw IOException("Dalapp host did not stop")
    }
}

/** Minimize to tray is explicit. Closing the window removes the tray icon, never the host. */
private fun installTray(window: JFrame): (() -> Unit)? {
    val mark = java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = mark.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(0x984b29); g.fillRoundRect(0, 0, 64, 64, 20, 20)
        g.color = Color(0xfff5e5); g.font = Font("Segoe UI", Font.BOLD, 44); g.drawString("D", 15, 48)
    } finally { g.dispose() }
    window.iconImage = mark
    if (!SystemTray.isSupported()) return null
    val tray = SystemTray.getSystemTray()
    val icon = TrayIcon(mark, "Dalapp").apply { isImageAutoSize = true }
    fun restore() {
        tray.remove(icon)
        window.isVisible = true; window.extendedState = window.extendedState and Frame.ICONIFIED.inv(); window.toFront()
    }
    icon.addActionListener { restore() }
    icon.popupMenu = PopupMenu().apply {
        add(MenuItem("打开 Dalapp").apply { addActionListener { restore() } })
        add(MenuItem("关闭窗口，保留后台任务").apply { addActionListener { window.dispose() } })
    }
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosed(event: WindowEvent) = tray.remove(icon)
    })
    return {
        try { tray.add(icon); window.isVisible = false }
        catch (_: AWTException) { JOptionPane.showMessageDialog(window, "无法放入托盘，窗口将保持打开。") }
    }
}
