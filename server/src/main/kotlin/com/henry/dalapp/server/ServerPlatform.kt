package com.henry.dalapp.server

import com.henry.dalapp.agent.DalappPrompts
import java.nio.file.Path

/** One daemon, one OS. Neither the peer nor a stored assistant can select individual adapters. */
internal interface ServerPlatform {
    val endpoint: ServerEndpoint
    val storage: PrivateStorage
    val workspace: WorkspaceAccess
    val commands: ServerCommands
    fun providerKey(path: Path): ProviderKeyFile
    fun home(sharedPending: Boolean): DalappPrompts.Home
}

// Resolve inside the launcher's guarded startup, before opening the data directory or any listener.
internal val serverPlatform: ServerPlatform by lazy {
    val system = System.getProperty("os.name")
    when {
        system == "Linux" -> LinuxPlatform
        system.startsWith("Windows ") && System.getProperty("sun.arch.data.model") == "64" -> WindowsPlatform
        else -> error("Unsupported Dalapp host system")
    }
}

private object WindowsPlatform : ServerPlatform {
    override val endpoint = WindowsEndpoint
    override val storage = WindowsStorage
    override val workspace = WindowsWorkspaceAccess
    override val commands = ServerCommands(::WindowsShell, WINDOWS_SHELL_NOTE, ::windowsRuntimeTool)
    override fun providerKey(path: Path) = WindowsProviderKey(path)
    override fun home(sharedPending: Boolean) = DalappPrompts.Home.Server(sharedPending, DalappPrompts.ServerSystem.WINDOWS)
}

private object LinuxPlatform : ServerPlatform {
    override val endpoint = LinuxEndpoint
    override val storage = LinuxStorage
    override val workspace = LinuxWorkspaceAccess
    override val commands = ServerCommands(LinuxCommands, null, ::linuxRuntimeTool)
    override fun providerKey(path: Path) = LinuxProviderKey(path)
    override fun home(sharedPending: Boolean) = DalappPrompts.Home.Server(sharedPending)
}
