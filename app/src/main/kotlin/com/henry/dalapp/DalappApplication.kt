package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.storage.DalappRepository
import java.io.File

class DalappApplication : Application() {

    lateinit var repository: DalappRepository
        private set
    lateinit var llmClient: DirectLlmClient
        private set
    lateinit var agentRunner: AgentRunner
        private set
    lateinit var compactor: ContextCompactor
        private set
    lateinit var mcpClient: McpHttpClient
        private set
    lateinit var workspace: LocalDirectoryWorkspace
        private set
    lateinit var localShell: LocalShellPort
        private set

    override fun onCreate() {
        super.onCreate()
        val memoryDir = File(filesDir, "memories")
        val skillsDir = File(filesDir, "skills")
        val workspaceDir = File(filesDir, "workspace")
        repository = DalappRepository.create(this, memoryDir, skillsDir)
        llmClient = DirectLlmClient()
        agentRunner = AgentRunner(llmClient)
        compactor = ContextCompactor(llmClient)
        mcpClient = McpHttpClient()
        workspace = LocalDirectoryWorkspace(workspaceDir)
        localShell = LocalShellPort(workspaceDir, displayName = workspace.status.name)
    }
}
