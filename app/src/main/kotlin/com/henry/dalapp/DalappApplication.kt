package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.env.LocalDirectoryWorkspace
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
    lateinit var workspace: LocalDirectoryWorkspace
        private set

    override fun onCreate() {
        super.onCreate()
        val memoryDir = File(filesDir, "memories")
        val workspaceDir = File(filesDir, "workspace")
        repository = DalappRepository.create(this, memoryDir)
        llmClient = DirectLlmClient()
        agentRunner = AgentRunner(llmClient)
        compactor = ContextCompactor(llmClient)
        workspace = LocalDirectoryWorkspace(workspaceDir)
    }
}
