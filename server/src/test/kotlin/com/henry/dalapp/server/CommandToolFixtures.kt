package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.createCommandTools

/** The command tools a resident turn offers for its own workspace on each host. */
internal fun ServerCommands.ownTools(shell: ShellExecutionPort, session: CommandSession): List<AgentTool> =
    createCommandTools(shell, session) + runtimeTool(shell, session)

internal fun createWindowsCommandTools(shell: ShellExecutionPort, session: CommandSession) =
    ServerCommands(::WindowsShell, WINDOWS_SHELL_NOTE, ::windowsRuntimeTool).ownTools(shell, session)

internal fun createLinuxCommandTools(shell: ShellExecutionPort, session: CommandSession) =
    ServerCommands(LinuxCommands, null, ::linuxRuntimeTool).ownTools(shell, session)
