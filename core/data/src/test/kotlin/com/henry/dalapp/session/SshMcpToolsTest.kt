package com.henry.dalapp.session

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SshMcpToolsTest {
    private val device = SshEnvironmentConfig(id = "phone-ssh", name = "Orange Pi", host = "device.invalid", username = "demo",
        assistantHostKey = "SHA256:" + "x".repeat(43), password = "not-in-record")
    private val item = McpInstallation("a".repeat(32), McpDevice.of(device), "@test/service", "1.2.3", "serve", emptyList(), true)
    private val catalog = sshCatalog(item, Json.parseToJsonElement("""[
        {"name":"get.file","description":"Read","inputSchema":{"type":"object"}},
        {"name":"get_file","description":"Other","inputSchema":{"type":"object"}}
    ]""").jsonArray)

    @Test fun phoneOnlyRecordDoesNotTransferSshOrAssistantRights() {
        assertFalse(device.assistantAllowed)
        val stored = Json.encodeToString(item)
        assertFalse(stored.contains(device.password))
        val restored = McpDeviceService(Json.decodeFromString<McpInstallation>(stored))
        assertFalse(restored.enabled)
        assertTrue(restored.allowed.isEmpty())
        assertTrue(restored.installation.target.matches(device))
        assertFalse(restored.installation.target.matches(device.copy(assistantHostKey = null)))
        assertFalse(restored.installation.target.matches(device.copy(username = "root")))
        assertFalse(restored.installation.target.matches(device.copy(host = "another.invalid")))
    }

    @Test fun revokingOrReplacingGrantInvalidatesAlreadyPreparedAccess() {
        val grant = McpGrant(99L)
        val live = McpDeviceService(item, catalog, mapOf("A" to grant))
        assertTrue(live.permits("A", grant, catalog.first()))
        assertFalse(live.permits("B", grant, catalog.first()))
        assertFalse(live.updated(grants = emptyMap()).permits("A", grant, catalog.first()))
        assertFalse(live.updated(grants = mapOf("A" to McpGrant(99L))).permits("A", grant, catalog.first()))
        assertFalse(live.updated(catalog = emptyList()).permits("A", grant, catalog.first()))
    }

    @Test fun automaticModeCannotStartProcessAndApprovalCannotBeReplayed() = runBlocking {
        var count = 0
        val tool = sshMcpTool(item, catalog.first()) { count++; ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}") }
        assertNotEquals(tool.definition.name, catalog.last().descriptor.qualifiedName)
        assertTrue(tool.requiresApproval(ApprovalMode.AUTO))
        val args = buildJsonObject {}
        val prepared = tool.prepare(args)
        assertTrue(prepared.requiresExplicitApproval)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args).status)
        assertEquals(0, count)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, prepared().status)
        assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
        assertEquals(1, count)
    }
}
