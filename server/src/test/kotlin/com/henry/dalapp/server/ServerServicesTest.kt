package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerServicesTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun grantsAreIndependentAndOnlyDeliverableJournalsGenerateMedia() {
        ServerStore(root.newFolder().toPath()).use { store ->
            val services = ServerServices()
            val source = HostService(TtsConfig(TtsProvider.OPENAI, apiKey = "fixture"),
                ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "fixture"),
                WebSearchConfig(WebSearchProvider.EXA, "fixture"), web = true)
            val main = HostRun("run", "running")
            fun tools(kinds: List<HostServiceKind>, run: HostRun = main): List<AgentTool> {
                val config = store.config().copy(services = kinds.associate { it.wireId to Revision(1L, it.project(source)) })
                return services.tools(config, "owner", run, store, emptyList())
            }
            assertTrue(tools(emptyList()).isEmpty())
            val web = tools(listOf(HostServiceKind.WEB))
            assertEquals(setOf(WEB_FETCH_TOOL, WEB_READ_MORE_TOOL), web.map { it.definition.name }.toSet())
            assertEquals(WEB_SEARCH_TOOL, tools(listOf(HostServiceKind.SEARCH)).single().definition.name)
            val media = listOf(HostServiceKind.SPEECH, HostServiceKind.IMAGE)
            for (run in listOf(main, main.copy(taskId = "scheduled"))) {
                val generated = tools(media, run)
                assertEquals(setOf(GENERATE_SPEECH_TOOL, IMAGE_GENERATE_TOOL_NAME), generated.map { it.definition.name }.toSet())
                assertTrue(generated.all { it.requiresApproval(ApprovalMode.ASK) && !it.requiresApproval(ApprovalMode.AUTO) })
            }
            assertTrue(tools(media, main.copy(groupId = "group")).isEmpty())
            assertTrue(tools(media, main.copy(issuer = "delegated")).isEmpty())
        }
    }

    @Test fun publicPageReadsRejectPrivateAndMetadataDestinations() {
        for (address in listOf("::1", "127.0.0.1", "fd00::1", "10.0.0.10", "169.254.169.254", "100.100.100.200",
                "192.168.1.1", "172.16.1.1", "168.63.129.16", "::ffff:127.0.0.1")) {
            assertFalse(address, PublicPageSockets.allowed(InetAddress.getByName(address)))
        }
        assertTrue(PublicPageSockets.allowed(InetAddress.getByName("1.1.1.1")))
    }
}
