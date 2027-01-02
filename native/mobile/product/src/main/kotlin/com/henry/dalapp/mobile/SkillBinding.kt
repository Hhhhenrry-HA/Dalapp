package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

internal class SkillBinding(private val resident: AndroidResident, private val friend: String?, private val thread: Long? = null) {
    suspend fun catalog() = resident.read {
        WireSkillLibrary.read(command(Command.Skills(friend?.let { recipient(it) }, thread)))
    }

    suspend fun identifier(name: String, custom: String?) = resident.read {
        WireSkillName.read(command(Command.SkillIdentifier(name, custom)))
    }

    suspend fun importMarkdown(filename: String, markdown: String) = resident.read {
        WireSkillDraft.read(command(Command.ImportSkill(filename, markdown)))
    }

    suspend fun open(doc: WireSkill) = resident.read {
        WireSkill.read(command(Command.Skill(doc.source)))
    }

    suspend fun save(original: WireSkill?, draft: WireSkillDraft) = resident.change {
        WireSkill.read(command(Command.SaveSkill(original?.source, draft)))
    }

    suspend fun enable(doc: WireSkill, enabled: Boolean) = resident.change {
        command(Command.EnableSkill(doc.source, enabled))
    }

    suspend fun delete(doc: WireSkill) = resident.change {
        command(Command.DeleteSkill(doc.source))
    }
}
