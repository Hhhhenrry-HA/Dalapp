package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.createCommandTools
import kotlinx.serialization.json.*

/** The same approved shell owns the cwd snapshot, process group, cancellation and paged output. */
internal fun createLinuxCommandTools(shell: ShellExecutionPort, session: CommandSession): List<AgentTool> {
    val commands = createCommandTools(shell, session)
    return commands + LinuxRuntimeTool(commands.single { it.definition.name == ToolNames.SHELL })
}

private const val INSPECT = "inspect"
private const val PREPARE = "prepare_office"
private const val OFFICE_HOME = "../office-runtime"
private const val INDEX = "https://pypi.org/simple/"
private val wheels = listOf(
    "python-pptx==1.0.2", "python-docx==1.2.0", "openpyxl==3.1.5", "XlsxWriter==3.3.7",
    "Pillow==13.0.0", "lxml==6.2.1", "typing-extensions==4.16.0", "et-xmlfile==2.0.0", "defusedxml==0.7.1",
)

private val runtimeScript by lazy {
    checkNotNull(LinuxRuntimeTool::class.java.getResourceAsStream("workspace-runtime.sh"))
        .bufferedReader(Charsets.UTF_8).use { it.readLines().joinToString("\n") }
}

private class LinuxRuntimeTool(private val shell: AgentTool) : AgentTool {
    override val turnWork get() = shell.turnWork
    override val definition = ToolDefinition("workspace_runtime", """
        Check this Linux server before choosing a script runtime. Inspection reports executable paths and versions, Python library import checks, and setup guidance for missing software in stdout.
        $PREPARE needs Python 3.11+ with venv. After confirmation it creates or verifies this assistant's private Python environment with pinned Office wheels from PyPI. Use the reported interpreter with shell; the system Python and PATH stay unchanged.
        Returns the shell receipt: ok, command_id, state, timedOut, exitCode when known, stdout and stderr previews with byte counts. For a running command use shell_output or shell_stop with the same command_id. Check stderr on failure.
    """.trimIndent(), buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("action") {
                put("type", "string")
                put("enum", JsonArray(listOf(JsonPrimitive(INSPECT), JsonPrimitive(PREPARE))))
                put("description", "Default: $INSPECT. Choose $PREPARE when the required Office libraries are missing.")
            }
        }
    }, readOnly = false)

    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        val install = when (arguments) {
            JsonObject(emptyMap()), buildJsonObject { put("action", INSPECT) } -> false
            buildJsonObject { put("action", PREPARE) } -> true
            else -> return PreparedTool(ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false,"error":"invalid_runtime_arguments"}"""))
        }
        // No model-supplied strings reach the command, package list, working directory or index.
        val action = if (install) PREPARE else INSPECT
        val command = "set -- $action $OFFICE_HOME $INDEX ${wheels.joinToString(" ")}\n$runtimeScript"
        val prepared = shell.prepare(buildJsonObject {
            put("command", command)
            put("timeout_ms", if (install) 300_000 else 30_000)
        })
        if (prepared.failure != null) return prepared
        val preview = buildJsonObject {
            put("summary", if (install) {
                "在此服务器为当前助手准备办公环境（$OFFICE_HOME）。复用已验证的版本；安装中断后重新准备会清理未完成的虚拟环境。" +
                    "不修改系统 Python。下载来源：$INDEX\n${wheels.joinToString("、")}"
            } else "检查此服务器的 Python、Node.js、办公依赖和可用命令，不安装软件。")
            checkNotNull(prepared.preview).forEach { (name, value) -> put(name, value) }
        }
        return PreparedTool(preview, requiresExplicitApproval = install) { prepared() }
    }
}
