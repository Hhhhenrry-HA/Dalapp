package com.henry.dalapp.desktop

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.host.DesktopModel
import com.henry.dalapp.host.HOST_SELECT_MODEL
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopModelsTest {
    @Test fun `creation leaves the choice to the home and selection sends no cached profile or draft`() {
        val owner = HostAssistant("friend", "Friend", "", ApprovalMode.AUTO, identity = "private", soul = "private", revision = 14)
        val model = DesktopModel("choice", "Name", "Provider", HostModelGrant("service", 6))
        assertEquals(HostRequest("create", assistantId = owner.id, name = owner.name),
            DesktopModels.create(owner.id, "  ${owner.name}  "))
        assertEquals(HostRequest(HOST_SELECT_MODEL, assistantId = owner.id, revision = 15, modelId = model.id,
            modelGrant = model.grant), DesktopModels.select(owner, model))
    }
}
