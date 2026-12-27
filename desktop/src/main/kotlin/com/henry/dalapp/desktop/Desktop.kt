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
    DesktopIcon.identifyProcess()
    EventQueue.invokeLater {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        val window = JFrame("Dalapp").apply {
            setIconImages(DesktopIcon.windowImages())
            defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        }
        val prefs = java.util.prefs.Preferences.userNodeForPackage(Messages::class.java)
        val appearance = readAppearance(prefs)
        val frame = DesktopFrame(window, appearance)
        window.contentPane = frame
        val scope = CoroutineScope(SupervisorJob() + WindowDispatcher)
        window.addWindowListener(object : WindowAdapter() {
            override fun windowClosed(event: WindowEvent) = scope.cancel()
        })
        val host = LocalSession(WindowsLocalHost(), hostMain)
        val pairing = PairingPage()
        tint(pairing, appearance)
        frame.showPage(pairing)
        window.isVisible = true
        scope.launch {
            var wasPaired: Boolean? = null
            var messages: Messages? = null
            var messageScope: CoroutineScope? = null
            var pairOnly = true
            var currentAppearance = appearance
            val tray by lazy { installTray(window) }
            val keys = com.henry.dalapp.server.WindowsClientKeys()
            while (isActive) {
                try {
                    host.connect()
                    var page = checkNotNull(host.call(HostRequest(LOCAL_PAIRING)).localPairing)
                    if (!page.paired && wasPaired == true) {
                        messageScope?.cancel()
                        messageScope = null
                        messages = null
                        pairOnly = true
                        wasPaired = false
                        pairing.unavailable()
                        frame.showPage(pairing)
                    }
                    if (!page.paired && wasPaired == null) {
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
                    if (pairOnly && window.isVisible && window.extendedState and Frame.ICONIFIED == 0) {
                        val address = pairing.issueAddress(page)
                        if (address != null) page = checkNotNull(host.call(HostRequest(LOCAL_PAIRING, text = address)).localPairing)
                    }
                    if (page.paired || !pairOnly) {
                        if (messages == null) {
                            val pair: (() -> Unit)? = if (page.paired) null else ({
                                pairOnly = true
                                pairing.unavailable()
                                frame.showPage(pairing)
                            })
                            val views = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
                            messageScope = views
                            messages = Messages(views, host::call, currentAppearance.dark, { ink ->
                                currentAppearance = ink
                                frame.theme(ink); tint(pairing, ink)
                                try { saveAppearance(prefs, ink) }
                                catch (_: SecurityException) { JOptionPane.showMessageDialog(window, "本次外观已更换，但未能保存。") }
                            }, tray, host.serverId, keys, pair, UpdateOffer(views, host::stopHost), currentAppearance)
                            messages.start()
                        } else if (page.paired && wasPaired != true) messages.paired()
                        if (messages.parent == null) {
                            pairing.display(com.henry.dalapp.host.LocalPairing(page.paired))
                            frame.showPage(messages)
                        }
                    } else pairing.display(page)
                    wasPaired = page.paired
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
    if (!SystemTray.isSupported()) return null
    val tray = SystemTray.getSystemTray()
    val icon = TrayIcon(DesktopIcon.scaled(tray.trayIconSize.width), "Dalapp").apply { isImageAutoSize = true }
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
