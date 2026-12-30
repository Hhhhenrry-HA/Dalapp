package com.henry.dalapp.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class SkillSource(val item: String, val revision: Long)

@Serializable
internal data class SkillDocument(
    val id: String, val name: String, val description: String, val body: String,
    val enabled: Boolean, val source: SkillSource? = null,
)

@Serializable
internal data class SkillLibrary(val entries: List<SkillDocument>, val active: Set<String>, val generate: String)

@Serializable
internal data class Identifier(val id: String, val valid: Boolean)

internal class SkillBinding(private val resident: AndroidResident, private val friend: String?, private val thread: Long? = null) {
    suspend fun catalog() = resident.read {
        Json.decodeFromJsonElement<SkillLibrary>(command("skills") {
            friend?.let { put("target", target(it)) }
            thread?.let { put("thread", it) }
        })
    }

    suspend fun identifier(name: String, custom: String?) = resident.read {
        Json.decodeFromJsonElement<Identifier>(command("skill_identifier") {
            put("name", name)
            custom?.let { put("custom", it) }
        })
    }

    suspend fun importMarkdown(filename: String, markdown: String) = resident.read {
        Json.decodeFromJsonElement<SkillDocument>(command("import_skill") {
            put("filename", filename)
            put("markdown", markdown)
        })
    }

    suspend fun open(doc: SkillDocument) = resident.read {
        Json.decodeFromJsonElement<SkillDocument>(command("skill") {
            put("source", Json.encodeToJsonElement(checkNotNull(doc.source)))
        })
    }

    suspend fun save(original: SkillDocument?, draft: SkillDocument) = resident.change {
        Json.decodeFromJsonElement<SkillDocument>(command("save_skill") {
            original?.let { put("source", Json.encodeToJsonElement(checkNotNull(it.source))) }
            put("draft", Json.encodeToJsonElement(draft))
        })
    }

    suspend fun enable(doc: SkillDocument, enabled: Boolean) = resident.change {
        command("enable_skill") {
            put("source", Json.encodeToJsonElement(checkNotNull(doc.source)))
            put("enabled", enabled)
        }
    }

    suspend fun delete(doc: SkillDocument) = resident.change {
        command("delete_skill") { put("source", Json.encodeToJsonElement(checkNotNull(doc.source))) }
    }
}
