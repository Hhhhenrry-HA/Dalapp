package com.henry.dalapp.storage

import androidx.room.withTransaction

/**
 * Restore and assistant removal span two files. The repository holds its write mutex and runs
 * non-cancellably until both commits or rollback. Only keep affected, still-encrypted rows in
 * memory. Commit revocations first: a process death must not leave a deleted assistant authorized.
 */
internal suspend fun ServiceDatabase.withServiceChanges(
    change: suspend ServiceChanges.() -> Unit,
    commitBusiness: suspend () -> Unit,
) {
    val edits = ServiceChanges(this)
    withTransaction { edits.change() }
    try {
        commitBusiness()
    } catch (error: Throwable) {
        try {
            withTransaction { edits.rollback() }
        } catch (failure: Throwable) {
            throw RestoreIncompleteException(error).apply { addSuppressed(failure) }
        }
        throw error
    }
}

internal class ServiceChanges(db: ServiceDatabase) {
    private val providers = db.providerProfileDao()
    private val mcp = db.mcpServerDao()
    private val devices = db.sshEnvironmentDao()
    private val undo = mutableListOf<suspend () -> Unit>()

    suspend fun rollback() {
        for (action in undo.asReversed()) action()
    }

    suspend fun revokeAssistant(id: String) {
        for (device in devices.getAll()) {
            val next = device.retainingGrants { it != id }
            if (next != device) {
                undo.add { devices.upsert(device) }
                devices.upsert(next)
            }
        }
    }

    suspend fun restore(payload: DalappBackupPayload) {
        val secrets = payload.includeSecrets
        for (profile in payload.profiles) {
            val old = providers.findProfileById(profile.id)
            val models = providers.getModelsForProfile(profile.id)
            undo.add {
                if (old == null) providers.deleteProfileById(profile.id) else providers.saveProfileWithModels(old, models)
            }
            val entity = (if (secrets) profile else profile.copy(apiKey = "")).toEntity()
            val sameService = old?.takeIf { it.provider == entity.provider && it.baseUrl.readEndpoint() == entity.baseUrl.readEndpoint() }
            providers.saveProfileWithModels(
                if (secrets) entity else entity.copy(apiKey = sameService?.apiKey.orEmpty()),
                profile.models.mapIndexed { index, model -> model.toEntity(profile.id, index) },
            )
        }
        for (server in payload.mcpServers) {
            val old = mcp.findById(server.id)
            undo.add { if (old == null) mcp.deleteById(server.id) else mcp.upsert(old) }
            val entity = (if (secrets) server else server.copy(headers = emptyMap())).toEntity()
            val sameServer = old?.takeIf { it.url.readEndpoint() == entity.url.readEndpoint() }
            mcp.upsert(if (secrets) entity else entity.copy(encryptedHeadersJson = sameServer?.encryptedHeadersJson.orEmpty()))
        }
        for (ssh in payload.sshEnvironments) {
            val old = devices.findById(ssh.id)
            undo.add { if (old == null) devices.deleteById(ssh.id) else devices.upsert(old) }
            val credentials = if (secrets) ssh else ssh.copy(password = "", privateKeyPem = "", passphrase = "")
            val entity = credentials.copy(assistantHostKey = null, assistantIds = emptySet()).toEntity()
            val sameDevice = old?.takeIf {
                it.host == entity.host && it.port == entity.port && it.username == entity.username && it.authType == entity.authType
            }
            // Only retain the local identity for the same endpoint; never import grants.
            val localPin = old?.takeIf { it.host == entity.host && it.port == entity.port }
                ?.retainingGrants { false }?.assistantGrant
            val restored = entity.copy(assistantGrant = localPin)
            devices.upsert(if (secrets) restored else restored.copy(
                encryptedPassword = sameDevice?.encryptedPassword.orEmpty(),
                encryptedPrivateKeyPem = sameDevice?.encryptedPrivateKeyPem.orEmpty(),
                encryptedPassphrase = sameDevice?.encryptedPassphrase.orEmpty(),
            ))
        }
    }
}
