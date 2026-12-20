package com.henry.dalapp.agent

import java.io.File
import java.security.MessageDigest

/** The two starter documents become ordinary, editable user files after the first installation. */
internal object StarterSkills {
    fun install(directory: File, repository: MarkdownSkillRepository) {
        // Per-install marker outside the catalog. Deleting or renaming a starter is a durable choice.
        val marker = directory.resolve(".starters-v2")
        if (marker.exists()) return
        for (id in listOf("generate-skill", "deploy-dsh")) {
            if (directory.resolve("$id.md").exists()) continue
            val text = checkNotNull(javaClass.getResourceAsStream("/dalapp/skills/$id.md")) {
                "Missing bundled skill $id"
            }.bufferedReader().use { it.readText() }
            repository.saveSkill(null, SkillMarkdownCodec.parse(id, text))
        }
        marker.createNewFile()
    }
}

internal fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") {
    (it.toInt() and 0xff).toString(16).padStart(2, '0')
}
