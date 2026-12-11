package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.LocalShellPort
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.ui.AttachmentImporter
import com.henry.dalapp.ui.GallerySaver
import com.henry.dalapp.ui.SpeechOutput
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
    lateinit var webTools: WebToolsClient
        private set
    lateinit var imageGen: ImageGenClient
        private set
    lateinit var attachmentImporter: AttachmentImporter
        private set
    lateinit var gallerySaver: GallerySaver
        private set
    lateinit var speechOutput: SpeechOutput
        private set
    lateinit var workspace: LocalDirectoryWorkspace
        private set
    lateinit var localShell: LocalShellPort
        private set

    override fun onCreate() {
        super.onCreate()
        val memoryDir = File(filesDir, "memories")
        val skillsDir = File(filesDir, "skills")
        val attachmentsDir = File(filesDir, "attachments")
        val workspaceDir = File(filesDir, "workspace")
        repository = DalappRepository.create(this, memoryDir, skillsDir, attachmentsDir)
        llmClient = DirectLlmClient()
        agentRunner = AgentRunner(llmClient)
        compactor = ContextCompactor(llmClient)
        mcpClient = McpHttpClient()
        webTools = WebToolsClient()
        imageGen = ImageGenClient(repository.attachmentStore.root)
        attachmentImporter = AttachmentImporter(contentResolver, repository.attachmentStore)
        gallerySaver = GallerySaver(contentResolver, repository.attachmentStore)
        speechOutput = SpeechOutput(this)
        workspace = LocalDirectoryWorkspace(workspaceDir)
        localShell = LocalShellPort(workspaceDir, displayName = workspace.status.name)
    }
}
