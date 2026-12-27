package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.createCommandTools
import java.nio.file.Path

/** Commands follow the assistant's single approval mode, like every other write tool. */
internal fun interface ServerCommandFactory {
    /** [toolDirs] are a project's registered tool folders; the assistant's own workspace passes none. */
    fun open(root: Path, toolDirs: List<Path>): ShellExecutionPort
}

internal val LinuxCommands = ServerCommandFactory(::ServerShell)

/**
 * One interpreter per host for the assistant's own workspace and every project workspace.
 * The runtime tool prepares software beside the assistant's own workspace, so it is bound to that shell only.
 */
internal class ServerCommands(
    val shell: ServerCommandFactory,
    /** Prepended to the shell description on this host. */
    val shellNote: String?,
    private val runtime: (AgentTool) -> AgentTool,
) {
    fun runtimeTool(own: ShellExecutionPort, session: CommandSession): AgentTool =
        runtime(createCommandTools(own, session).single { it.definition.name == ToolNames.SHELL })
    fun withShell(factory: ServerCommandFactory) = ServerCommands(factory, shellNote, runtime)
}
