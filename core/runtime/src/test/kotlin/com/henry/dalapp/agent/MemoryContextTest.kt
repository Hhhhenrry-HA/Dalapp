package com.henry.dalapp.agent

import org.junit.Assert.*
import org.junit.Test

class MemoryContextTest {
    @Test fun directoryProjectionRespectsDeviceGrantsAndKeepsBodiesOutOfContext() {
        val body = MemoryDescription.compose("shared-summary-037", "private-body-314", "")
        val shared = MemoryDirectory.from(listOf("common-481.md")) { MemoryDescription.parse(body) }
        val mine = MemoryDirectory.from(listOf("mine-062.md"))
        for (tools in listOf(false, true)) {
            val withoutGrant = DalappPrompts.buildSystemPrompt(directory = mine, supportsTools = tools, home = DalappPrompts.Home.Server())
            assertTrue("mine-062.md" in withoutGrant)
            assertFalse("common-481.md" in withoutGrant || "shared-summary-037" in withoutGrant)
            for (home in listOf(DalappPrompts.Home.Phone) + DalappPrompts.ServerSystem.entries.map {
                DalappPrompts.Home.Server(sharedPending = true, system = it)
            }) {
                val context = DalappPrompts.buildSystemPrompt(directory = mine, supportsTools = tools,
                    home = home, sharedDirectory = shared)
                assertTrue("mine-062.md" in context && "common-481.md" in context && "shared-summary-037" in context)
                assertFalse("private-body-314" in context)
            }
        }
    }
}
