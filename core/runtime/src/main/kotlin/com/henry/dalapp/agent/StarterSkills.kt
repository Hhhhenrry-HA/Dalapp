package com.henry.dalapp.agent

import java.io.File
import java.security.MessageDigest

/** Bundled examples become ordinary, editable user files after installation. */
internal object StarterSkills {
    fun install(directory: File, repository: MarkdownSkillRepository) {
        installSet(directory, repository, ".starters-v2", listOf("generate-skill", "deploy-dsh"))
        installSet(directory, repository, ".office-v1", listOf("office"))
    }

    private fun installSet(directory: File, repository: MarkdownSkillRepository, name: String, ids: List<String>) {
        // A deletion or rename after installation is a durable user choice.
        val marker = directory.resolve(name)
        if (marker.exists()) return
        for (id in ids) {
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
