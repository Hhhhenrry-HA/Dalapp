package com.henry.dalapp.desktop

import kotlinx.coroutines.*
import javax.swing.JOptionPane
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes

/** Offers the official Windows release: a button beside Settings once found, and a row on the Settings page. */
internal class UpdateOffer(private val scope: CoroutineScope, private val stopHost: suspend () -> Unit) {
    private var release: WindowsRelease? = null
    private var busy = false
    val banner = button("") { install() }.apply { isVisible = false; putClientProperty("tone", "accent") }
    private val status = label(DesktopUpdate.installed?.let { "当前版本 $it" } ?: "开发版本，不检查更新", 13, muted = true)
    private val check = button("检查更新") { scope.launch { check(manual = true) } }.apply { isEnabled = DesktopUpdate.installed != null }
    private val installButton = button("") { install() }.apply {
        putClientProperty("tone", "accent"); radius = 17; isVisible = false
    }
    val settingsRow = panel().apply {
        add(status, java.awt.BorderLayout.NORTH)
        add(row(check, installButton))
        banner.radius = 17
        // Both entries follow the same in-progress download, including cancellation or failure.
        banner.addPropertyChangeListener("text") { installButton.text = banner.text }
        banner.addPropertyChangeListener("enabled") { installButton.isEnabled = banner.isEnabled }
    }

    fun start() {
        if (DesktopUpdate.installed == null) return
        scope.launch {
            while (isActive) {
                check(manual = false)
                delay(30.minutes)
            }
        }
    }

    private suspend fun check(manual: Boolean) {
        if (busy) return
        if (manual) { status.text = "正在检查…"; check.isEnabled = false }
        val found = try { withContext(Dispatchers.IO) { Result.success(DesktopUpdate.newer()) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        check.isEnabled = true
        if (busy) return
        found.onSuccess { next ->
            release = next
            banner.text = next?.let { "更新到 ${it.version}" }.orEmpty()
            banner.isVisible = next != null
            installButton.isVisible = banner.isVisible
            status.text = next?.let { "当前版本 ${DesktopUpdate.installed}，可更新到 ${it.version}" }
                ?: "当前版本 ${DesktopUpdate.installed}，已是最新"
        }.onFailure { if (manual) status.text = "检查失败，请稍后再试" }
    }

    private fun install() {
        val next = release ?: return
        if (busy) return
        val answer = JOptionPane.showConfirmDialog(banner,
            "更新到 ${next.version}？\n\n下载完成后，这台电脑上的 Dalapp 会停下约一分钟，装好后自动重新打开。\n" +
                "好友正在做的事会被中断，之后会提示你核对。", "更新 Dalapp", JOptionPane.OK_CANCEL_OPTION)
        if (answer != JOptionPane.OK_OPTION) return
        busy = true
        check.isEnabled = false
        banner.isEnabled = false
        scope.launch {
            var stopped = false
            try {
                val msi = withContext(Dispatchers.IO) {
                    DesktopUpdate.download(next) { written ->
                        val percent = (written * 100 / next.size).toInt()
                        javax.swing.SwingUtilities.invokeLater { banner.text = "正在下载 $percent%" }
                    }
                }
                banner.text = "正在准备安装…"
                stopHost()
                stopped = true
                withContext(Dispatchers.IO) { DesktopUpdate.install(msi) }
                exitProcess(0)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                JOptionPane.showMessageDialog(banner, if (stopped) "未能启动安装程序。请关闭窗口后从开始菜单重新打开 Dalapp。"
                    else "更新没有完成，电脑上的 Dalapp 照常运行。请稍后再试。")
                busy = false
                banner.isEnabled = true
                check.isEnabled = true
                banner.text = "更新到 ${next.version}"
            }
        }
    }
}
