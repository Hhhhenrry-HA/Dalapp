package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.ShellExecutionPort
import java.nio.file.Path

/** Commands follow the assistant's single approval mode, like every other write tool. */
internal fun interface ServerCommandFactory {
    fun open(root: Path): ShellExecutionPort
}

internal val LinuxCommands = ServerCommandFactory { root -> ServerShell(root) }

internal fun ServerCommandFactory.tools(root: Path, session: CommandSession): List<AgentTool> = createLinuxCommandTools(open(root), session)
