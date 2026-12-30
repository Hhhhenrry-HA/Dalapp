package com.henry.dalapp.feature.chat

import com.henry.dalapp.R
import com.henry.dalapp.designsystem.R as Design
import com.henry.dalapp.mobile.string
import kotlinx.serialization.json.*

internal fun MutableList<Material>.presentChange(requester: String, change: JsonObject) {
    add(Material.Label(R.string.review_requester, requester))
    fun value(text: String, blank: Int) {
        if (text.isEmpty()) add(Material.Label(blank)) else plain(text)
    }
    fun skill(doc: JsonObject) {
        add(Material.Label(R.string.skills_name))
        plain(doc.string("name"))
        if ("description" in doc) {
            add(Material.Label(R.string.skills_id))
            plain(doc.string("id"))
            add(Material.Label(R.string.skills_description))
            value(doc.string("description"), R.string.review_blank)
        }
        add(Material.Label(R.string.skills_body))
        plain(doc.string("body"))
    }
    when (change.string("kind")) {
        "profile" -> for (field in change.getValue("fields").jsonArray) {
            val pair = field.jsonObject
            val label = when (pair.string("field")) {
                "name" -> Design.string.persona_name
                "identity" -> Design.string.persona_identity
                "soul" -> Design.string.persona_soul
                "gender" -> Design.string.persona_gender
                "appearance" -> Design.string.persona_appearance
                "user" -> R.string.review_profile_user
                else -> error("profile field")
            }
            add(Material.Label(label))
            add(Material.Label(R.string.resident_previous))
            value(pair.string("before"), R.string.review_blank)
            add(Material.Label(R.string.resident_replacement))
            value(pair.string("after"), R.string.review_clear)
        }
        "delete_skill" -> {
            add(Material.Label(R.string.review_skill_delete))
            skill(change.getValue("before").jsonObject)
        }
        "skill", "entry" -> {
            val before = change["before"] as? JsonObject
            add(Material.Label(if (before == null) R.string.review_skill_new else R.string.review_skill_changed))
            if (before != null) {
                add(Material.Label(R.string.resident_previous))
                skill(before)
            }
            add(Material.Label(R.string.resident_replacement))
            skill(change.getValue("after").jsonObject)
        }
        else -> error("review type")
    }
}
