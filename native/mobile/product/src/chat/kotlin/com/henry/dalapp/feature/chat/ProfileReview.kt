package com.henry.dalapp.feature.chat

import com.henry.dalapp.R
import com.henry.dalapp.designsystem.R as Design
import com.henry.dalapp.contract.resident.WireProfileField
import com.henry.dalapp.contract.resident.WireReviewedChange
import com.henry.dalapp.contract.resident.WireReviewedSkill

internal fun MutableList<Material>.presentChange(requester: String, change: WireReviewedChange) {
    add(Material.Label(R.string.review_requester, requester))
    fun value(text: String, blank: Int) {
        if (text.isEmpty()) add(Material.Label(blank)) else plain(text)
    }
    fun skill(doc: WireReviewedSkill) {
        add(Material.Label(R.string.skills_name))
        val body = when (doc) {
            is WireReviewedSkill.Library -> with(doc.draft) {
                plain(name)
                add(Material.Label(R.string.skills_id))
                plain(id)
                add(Material.Label(R.string.skills_description))
                value(description, R.string.review_blank)
                body
            }
            is WireReviewedSkill.Individual -> {
                plain(doc.name)
                doc.body
            }
        }
        add(Material.Label(R.string.skills_body))
        plain(body)
    }
    when (change) {
        is WireReviewedChange.Profile -> for (pair in change.fields) {
            val label = when (pair.field) {
                WireProfileField.Name -> Design.string.persona_name
                WireProfileField.Identity -> Design.string.persona_identity
                WireProfileField.Soul -> Design.string.persona_soul
                WireProfileField.Gender -> Design.string.persona_gender
                WireProfileField.Appearance -> Design.string.persona_appearance
                WireProfileField.User -> R.string.review_profile_user
            }
            add(Material.Label(label))
            add(Material.Label(R.string.resident_previous))
            value(pair.before, R.string.review_blank)
            add(Material.Label(R.string.resident_replacement))
            value(pair.after, R.string.review_clear)
        }
        is WireReviewedChange.DeleteSkill -> {
            add(Material.Label(R.string.review_skill_delete))
            skill(change.before)
        }
        is WireReviewedChange.CreateSkill -> {
            add(Material.Label(R.string.review_skill_new))
            add(Material.Label(R.string.resident_replacement))
            skill(change.after)
        }
        is WireReviewedChange.UpdateSkill -> {
            add(Material.Label(R.string.review_skill_changed))
            add(Material.Label(R.string.resident_previous))
            skill(change.before)
            add(Material.Label(R.string.resident_replacement))
            skill(change.after)
        }
    }
}
