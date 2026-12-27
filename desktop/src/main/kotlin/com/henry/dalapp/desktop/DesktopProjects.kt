package com.henry.dalapp.desktop

import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.HostProject
import com.henry.dalapp.host.HostProjectActions
import com.henry.dalapp.host.HostRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.GridLayout
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.*

/**
 * The same project list the management phone edits. Folders are chosen on this computer; each edit carries
 * the revision it was based on, so a change made on the phone meanwhile is reread instead of overwritten.
 */
internal class DesktopProjects(
    private val scope: CoroutineScope,
    private val home: DesktopHome,
    private val owner: Component,
) {
    private val list = panel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val status = label(size = 13, muted = true)
    private val add = button("＋ 登记文件夹") { choose() }
    private var busy = false

    fun show() {
        val body = panel(BorderLayout(0, 10), x = 12, y = 12).apply {
            add(panel(GridLayout(0, 1, 0, 6)).apply {
                add(text("登记这台电脑上已有的文件夹（例如 Git 仓库）。勾选的好友可以在这里读写文件、运行命令，按好友自己的审批设置确认。"))
                add(text("命令以运行 Dalapp 的 Windows 账户执行，可以访问该账户能访问的其他位置。移除登记不会删除文件夹。"))
                add(row(add, button("刷新") { call(HostProjectActions.LIST) }))
                add(status)
            }, BorderLayout.NORTH)
            add(scroll(list).apply { preferredSize = Dimension(520, 360) })
        }
        call(HostProjectActions.LIST)
        JOptionPane.showMessageDialog(owner, body, "项目文件夹 · 这台电脑", JOptionPane.PLAIN_MESSAGE)
    }

    private fun text(value: String) = JTextArea(value).apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; isOpaque = false; font = face(13)
    }

    private fun choose() {
        val picker = JFileChooser().apply {
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            dialogTitle = "选择项目文件夹"
        }
        if (picker.showOpenDialog(owner) != JFileChooser.APPROVE_OPTION) return
        val folder = picker.selectedFile ?: return
        call(HostProjectActions.SAVE, HostProject(name = "", path = folder.absolutePath, toolDirs = installedToolDirs()))
    }

    private fun chooseTool(project: HostProject) {
        val picker = JFileChooser().apply {
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            dialogTitle = "选择程序所在的文件夹"
        }
        if (picker.showOpenDialog(owner) != JFileChooser.APPROVE_OPTION) return
        val folder = picker.selectedFile ?: return
        call(HostProjectActions.SAVE, project.copy(toolDirs = project.toolDirs + folder.absolutePath))
    }

    private fun call(action: String, project: HostProject? = null) {
        if (busy) return
        busy = true
        add.isEnabled = false
        status.text = "正在同步…"
        scope.launch {
            try {
                val reply = home.call(HostRequest(action, project = project))
                paint(checkNotNull(reply.projects))
                status.text = ""
            } catch (e: Exception) {
                ensureActive()
                status.text = when ((e as? Rejected)?.code) {
                    HostProjectActions.MISSING -> "找不到这个文件夹。"
                    HostProjectActions.RESERVED -> "不能登记磁盘根目录，或与 Dalapp 自身数据重叠的文件夹。"
                    HostProjectActions.DUPLICATE -> "这个文件夹已经登记过了。"
                    HostProjectActions.FULL -> "最多登记 ${HostProject.MAX_PROJECTS} 个项目文件夹。"
                    // This window edits no names, so a refused record is about its tool locations.
                    "INVALID" -> "工具位置不可用：请选择这台电脑上已有的文件夹，不要重复，最多 ${HostProject.MAX_TOOL_DIRS} 个。"
                    "STALE", "NOT_FOUND" -> "内容已在别处修改，请刷新后再改。"
                    else -> "未确认结果，请刷新后核对。"
                }
            } finally {
                busy = false
                add.isEnabled = true
            }
        }
    }

    private fun paint(projects: List<HostProject>) {
        val friends = home.friends.map { it.owner }
        val names = friends.associate { friend ->
            val same = friends.filter { it.name == friend.name }.map { it.id }
            friend.id to (identityMarker(friend.id, same)?.let { "${friend.name} · $it" } ?: friend.name)
        }
        list.removeAll()
        if (projects.isEmpty()) list.add(label("还没有登记项目文件夹。", 13, muted = true))
        for (project in projects) {
            list.add(panel(BorderLayout(0, 4), y = 8).apply {
                add(panel(GridLayout(0, 1)).apply {
                    add(label(project.name, 15, true))
                    add(label(project.path, 12, muted = true))
                }, BorderLayout.NORTH)
                add(panel(GridLayout(0, 1)).apply {
                    if (names.isEmpty()) add(label("这台电脑上还没有好友。", 13, muted = true))
                    names.forEach { (id, name) ->
                        add(JCheckBox(name, id in project.assistants).apply {
                            font = face(13); isOpaque = false
                            addActionListener {
                                val next = if (isSelected) project.assistants + id else project.assistants - id
                                call(HostProjectActions.SAVE, project.copy(assistants = next))
                            }
                        })
                    }
                    add(label("命令可用的工具位置", 13, true))
                    add(label("Git、Java 等程序装在哪里。好友在这个文件夹里运行命令时，会先到这些位置找程序。", 12, muted = true))
                    if (project.toolDirs.isEmpty()) add(label("还没有添加。", 12, muted = true))
                    project.toolDirs.forEach { dir ->
                        add(row(label(dir, 12), button("移除") {
                            call(HostProjectActions.SAVE, project.copy(toolDirs = project.toolDirs - dir))
                        }))
                    }
                })
                add(row(button("＋ 添加工具位置") { chooseTool(project) }, button("移除登记") {
                    val confirm = JOptionPane.showConfirmDialog(owner, "从列表中移除「${project.name}」？文件夹本身不会被删除。",
                        "移除登记", JOptionPane.OK_CANCEL_OPTION)
                    if (confirm == JOptionPane.OK_OPTION) call(HostProjectActions.REMOVE, project)
                }), BorderLayout.SOUTH)
            })
        }
        list.revalidate(); list.repaint()
    }
}

/**
 * Where git and Java are installed for this Windows user, offered when a folder is registered so the
 * project's commands find them. Java prefers JAVA_HOME\bin, then the first java.exe on PATH.
 */
internal fun installedToolDirs(env: (String) -> String? = System::getenv): List<String> {
    fun folder(value: String): Path? = try {
        Path.of(value.trim().removeSurrounding("\"")).takeIf { it.isAbsolute }
    } catch (_: InvalidPathException) { null }
    val path = env("PATH").orEmpty().split(';').filter { it.isNotBlank() }.mapNotNull(::folder)
    fun onPath(executable: String) = path.firstOrNull { Files.isRegularFile(it.resolve(executable)) }
    val git = onPath("git.exe")
    val java = env("JAVA_HOME")?.let(::folder)?.resolve("bin")?.takeIf { Files.isRegularFile(it.resolve("java.exe")) }
        ?: onPath("java.exe")
    return listOfNotNull(git, java).map(Path::toString).distinct()
}
