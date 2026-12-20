package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.createShellAgentTool
import java.nio.file.Path

/** Commands follow the assistant's single approval mode, like every other write tool. */
internal fun interface ServerCommandFactory {
    fun open(root: Path): ShellExecutionPort
}

internal val LinuxCommands = ServerCommandFactory { root -> ServerShell(root) }

internal fun ServerCommandFactory.tool(root: Path): AgentTool = createShellAgentTool(open(root))
