package com.henry.dalapp.desktop

import com.henry.dalapp.host.DesktopModel
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.selectModelRequest

/** Addressing and authentication belong to the selected home, not to the model menu. */
internal object DesktopModels {
    fun create(id: String, name: String): HostRequest = HostRequest("create", assistantId = id, name = name.trim())

    fun select(owner: HostAssistant, model: DesktopModel): HostRequest = owner.selectModelRequest(model.id, model.grant)
}
