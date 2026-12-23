package com.henry.dalapp.host

import com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.SkillProposal
import com.henry.dalapp.agent.UpdateProfileTool
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Only the phone can save these proposals. Assistant persona fields are never sent back as device configuration. */
sealed interface PhoneProposal {
    data class User(val before: String, val text: String) : PhoneProposal
    data class Skill(val proposal: SkillProposal) : PhoneProposal
}

fun HostRun.phoneProposal(): PhoneProposal? {
    val call = approvalCall ?: return null
    return when (call.name) {
        UpdateProfileTool.TOOL_NAME -> {
            val diff = HostWire.json.parseToJsonElement(preview).jsonObject
            val next = diff[UpdateProfileTool.USER]?.jsonPrimitive?.content ?: return null
            val before = diff.getValue(UpdateProfileTool.BEFORE).jsonObject.getValue(UpdateProfileTool.USER)
            PhoneProposal.User(before.jsonPrimitive.content, next)
        }
        SKILL_SAVE_TOOL_NAME -> PhoneProposal.Skill(requireNotNull(SkillProposal.parse(HostWire.json.parseToJsonElement(call.argumentsJson).jsonObject)))
        else -> null
    }
}

/** A new, disabled skill stays on the phone. Only an already shared skill carries a replica payload. */
@Serializable
data class HostPhoneEdit(val saved: Boolean, val revision: Long = 0, val skill: SkillDocument? = null)
