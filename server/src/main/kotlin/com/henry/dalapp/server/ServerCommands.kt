package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.createShellAgentTool
import com.henry.dalapp.host.CommandScope
import com.henry.dalapp.host.HostCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Path

internal fun interface ServerCommandFactory {
    fun open(scope: CommandScope, root: Path): ShellExecutionPort
}

internal val LinuxCommands = ServerCommandFactory { scope, root ->
    when (scope) {
        CommandScope.OFF -> error("Commands are disabled")
        CommandScope.WORKSPACE -> ServerShell.workspace(root)
        CommandScope.ACCOUNT -> ServerShell.authorizedAccount(root)
    }
}

internal suspend fun ServerCommandFactory.available(scope: CommandScope, root: Path): Boolean = try {
    val probe = open(scope, root).prepareCommand(":", timeoutMs = 3_000).execute()
    !probe.timedOut && probe.exitCode == 0
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    false
}

internal fun ServerCommandFactory.tool(grant: HostCommands, root: Path): AgentTool? {
    if (grant.scope == CommandScope.OFF) return null
    val shell = createShellAgentTool(open(grant.scope, root))
    return object : AgentTool by shell {
        override fun requiresApproval(mode: ApprovalMode) = grant.approval == ApprovalMode.ASK
    }
}
