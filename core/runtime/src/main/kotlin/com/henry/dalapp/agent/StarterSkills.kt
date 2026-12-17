package com.henry.dalapp.agent

import java.io.File
import java.security.MessageDigest

/** The two starter documents become ordinary, editable user files after the first installation. */
internal object StarterSkills {
    private val oldSamples = mapOf(
        "shell-ops" to "bbf0f20b5332fb459ebffff4f9eb280a9943505727c2d43f8f4d6b5a571d5875",
        "writing-polish" to "087d37c380fa8d16f9fa41cde73de20659a010312367adc37d593e1d98cb68db",
    )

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
        for ((id, hash) in oldSamples) {
            val file = directory.resolve("$id.md")
            if (file.isFile && file.readBytes().sha256() == hash) {
                java.nio.file.Files.delete(file.toPath())
            }
        }
        marker.createNewFile()
    }
}

internal fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") {
    (it.toInt() and 0xff).toString(16).padStart(2, '0')
}
