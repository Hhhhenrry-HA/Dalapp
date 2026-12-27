package com.henry.dalapp.desktop

import com.henry.dalapp.host.FamilyInvite
import com.henry.dalapp.host.FamilySession
import com.henry.dalapp.host.validClientName
import com.henry.dalapp.server.WindowsClientKey
import com.henry.dalapp.server.WindowsClientKeys
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.GridLayout
import java.nio.file.FileAlreadyExistsException
import javax.swing.*

/** User-initiated enrollment only. A pending record recovers by checking the roster, not by
 * keeping the invitation, reusing the manager's pairing or creating another application. */
internal class FamilyPage(
    private val scope: CoroutineScope, private val localId: String, private val keys: WindowsClientKeys,
    private val attach: (DesktopHome) -> Unit, private val forget: (DesktopHome) -> Unit,
    back: () -> Unit, pairLocal: (() -> Unit)?, private val palette: () -> Ink,
) : JPanel(BorderLayout(0, 12)) {
    private val sessions = linkedMapOf<DesktopHome, FamilySession>()
    private val rows = panel(GridLayout(0, 1, 0, 10))
    private val add = button("＋ 连接其他设备") { invite() }
    private val notice = label(size = 13, muted = true)
    private var busy = false
    private var applying: DesktopHome? = null
    // Only this window can show a not-yet-forwarded application; no invitation goes to disk.
    private val applications = mutableMapOf<DesktopHome, String>()
    private val localPair = pairLocal?.let { row(button("让这台电脑也能运行好友", it)) }
    fun paired() { localPair?.isVisible = false }

    init {
        putClientProperty("tone", "paper")
        border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
        add(panel(GridLayout(0, 1, 0, 6)).apply {
            add(row(button("‹ 消息", back), label("受邀访问", 20, true)))
            add(row(add))
            localPair?.let { add(it) }
            add(notice)
        }, BorderLayout.NORTH)
        add(scroll(panel().apply { add(rows, BorderLayout.NORTH) }))
        add(label("好友和聊天记录仍留在各自的设备上。", 13, muted = true), BorderLayout.SOUTH)
    }

    fun restore() = operate("正在核对已保存的连接…", "读取连接失败，请检查当前 Windows 账号和存储。") {
        val restored = withContext(Dispatchers.IO) { keys.load() }
        for (key in restored) connect(key, session(key))
        notice.text = if (restored.isEmpty()) "这里只接收其他设备的邀请。自己的电脑用手机扫码配对即可。" else ""
    }

    private fun session(key: WindowsClientKey) = FamilySession(key.endpoint, key.clientId, key.key, key.login)

    private fun connect(key: WindowsClientKey, link: FamilySession, application: String? = null) {
        val serverId = key.endpoint.serverId
        if (serverId == localId) { link.close(); return }
        val home = DesktopHome(serverId, key.label, link::request, key.clientId, key.confirmed,
            onConfirmed = { withContext(Dispatchers.IO) { keys.confirm(serverId, key.clientId) } },
            closeTransport = link::close, awaitManager = link.viaSsh && !key.confirmed)
        sessions[home] = link
        if (application != null) {
            applications[home] = application
            scope.launch {
                delay(com.henry.dalapp.host.ClientInvitation.LIFETIME_SECONDS * 1000L)
                if (applications.remove(home) != null) refresh()
            }
        }
        if (!key.confirmed) applying = home
        attach(home)
    }

    fun refresh() {
        rows.removeAll()
        add.isEnabled = !busy
        for ((home, session) in sessions) {
            if (home === applying && home.confirmed && !busy) {
                notice.text = "已获授权。返回消息即可查看好友。"
                applying = null
            }
            if (home.confirmed) applications.remove(home)
            val status = when (home.state) {
                HomeState.CONNECTING -> "正在连接…"
                HomeState.WAITING -> when {
                    !session.viaSsh -> "请在管理手机上核对下方代码并授权。"
                    home in applications -> "请把申请交给管理手机。授权后点「重新核对」。"
                    else -> "已授权请点「重新核对」。未交给手机请移除后重邀。"
                }
                HomeState.CHECK_ACCESS -> "未能确认服务器登录。请在管理手机上核对授权和连接设置。"
                HomeState.UNCONFIRMED -> "仍未确认。请核对授权，过期后请移除重邀。"
                HomeState.ONLINE -> "已连接  ·  ${home.friends.size} 位好友"
                HomeState.OFFLINE -> "原设备离线，请检查网络与设备。"
                HomeState.IDENTITY_CHANGED -> "设备身份不符，已停止访问。请在管理手机上核对。"
                HomeState.DENIED -> "授权已失效，请移除并重新邀请。"
                HomeState.CLOSED -> continue
            }
            rows.add(panel(GridLayout(0, 1, 0, 4), "card", 12, 10).apply {
                add(label(home.device, 15, true))
                add(label(status, 13, muted = true).apply { toolTipText = status })
                add(label("核对码   ${session.checkCode}", 14, true))
                add(row().apply {
                    if (home in applications) add(button("复制申请") { copyApplication(home) }.apply { isEnabled = !busy })
                    if (home.state != HomeState.ONLINE) add(button("重新核对") { attach(home) }.apply { isEnabled = !busy })
                    add(button("从本机移除") { removeConnection(home) }.apply { isEnabled = !busy })
                })
            })
        }
        tint(this, palette())
        revalidate(); repaint()
    }

    private fun operate(progress: String, failure: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true; notice.text = progress; refresh()
        scope.launch {
            try { task() }
            catch (e: Exception) {
                ensureActive()
                notice.text = if (e is FileAlreadyExistsException) "已保存过这台设备，请先核对原连接。" else failure
            } finally { busy = false; refresh() }
        }
    }

    private fun copyApplication(home: DesktopHome) {
        val value = applications[home] ?: return
        notice.text = try {
            toolkit.systemClipboard.setContents(java.awt.datatransfer.StringSelection(value), null)
            "申请已复制，请在管理手机的邀请页粘贴并核对。"
        } catch (_: IllegalStateException) { "剪贴板暂不可用，请稍后再复制。" }
    }

    private fun invite() {
        val token = JPasswordField(25)
        val display = JTextField()
        val me = JTextField("我的电脑")
        val form = panel(GridLayout(0, 1, 0, 5)).apply {
            add(label("粘贴管理手机发出的使用端邀请")); add(token)
            add(label("对方设备的备注，如「我的手机」或「家里的电脑」")); add(display)
            add(label("这台电脑的名称，供管理手机辨认")); add(me)
            add(label("只使用你本人创建的邀请。提交后请核对两端的核对码。", 12))
        }
        if (JOptionPane.showConfirmDialog(this, form, "连接其他设备", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != 0) return
        val value = token.password
        token.text = ""
        val offer = try { FamilyInvite.parse(String(value).trim()) }
            catch (_: IllegalArgumentException) { notice.text = "邀请格式不对。请复制完整的使用端邀请。"; return }
            finally { value.fill('\u0000') }
        val label = display.text.trim()
        val name = me.text.trim()
        if (!validClientName(name) || !validClientName(label) || label == LOCAL_DEVICE) {
            notice.text = "请填写容易区分的名称，最多 64 个字符。"; return
        }
        if (offer.endpoint.serverId == localId || sessions.keys.any { it.serverId == offer.endpoint.serverId }) {
            notice.text = "已在本机或设备列表中，无需重复连接。"; return
        }
        operate("正在准备使用申请…", "未能保存新连接，请检查本机存储。") {
            val key = withContext(Dispatchers.IO) { keys.create(offer.endpoint, offer.invitation.id, label) }
            val link = session(key)
            var application: String? = null
            try {
                if (link.viaSsh) {
                    application = withContext(Dispatchers.IO) {
                        com.henry.dalapp.host.VpsApplication.create(offer, name, key.key, checkNotNull(key.login)).encode()
                    }
                    notice.text = "申请已生成。请点「复制申请」，在管理手机的邀请页粘贴。"
                } else {
                    val response = link.join(offer.invitation, name)
                    notice.text = if (response.ok) "已申请。请确认两端的核对码完全一致。" else "邀请无效或已过期，请移除后重邀。"
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                notice.text = if (link.viaSsh) "未能生成申请，请移除后重新邀请。" else "未收到申请回执。请在管理手机上核对申请。"
            } finally {
                if (scope.isActive) connect(key, link, application) else link.close()
            }
        }
    }

    private fun removeConnection(home: DesktopHome) {
        val message = "移除「${home.device}」的本机密钥和未发送草稿？\n不会删除原设备上的聊天或停止任务。\n若要撤销授权，请在管理手机上操作。"
        if (JOptionPane.showConfirmDialog(this, message, "从本机移除", JOptionPane.OK_CANCEL_OPTION) != 0) return
        operate("正在移除…", "移除失败，连接已保留。请检查本机存储。") {
            withContext(Dispatchers.IO) { keys.remove(home.serverId, checkNotNull(home.clientId)) }
            sessions.remove(home)
            applications.remove(home)
            if (home === applying) applying = null
            forget(home)
            notice.text = "已从这台电脑移除。"
        }
    }
}
