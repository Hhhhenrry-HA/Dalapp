package com.henry.dalapp.mobile

import android.app.Application
import android.util.Base64
import com.henry.dalapp.agent.ProviderProfile
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.*

// Read-only 37 envelope. No generation or repair of the original key.
private fun unseal37(value: String): String {
    if (value.isEmpty()) return value
    if (!value.startsWith("enc:v1:")) throw GeneralSecurityException()
    val raw = Base64.decode(value.substring(7), Base64.NO_WRAP)
    if (raw.size < 28) throw GeneralSecurityException()
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key = store.getKey("dalapp_secret_aes_v1", null) as? SecretKey ?: throw GeneralSecurityException()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
    val bytes = cipher.doFinal(raw, 12, raw.size - 12)
    return try { bytes.decodeToString(throwOnInvalidSequence = true) } finally { bytes.fill(0) }
}

internal class Upgrade37(private val app: Application) {
    private val base get() = File(app.noBackupFilesDir, "dalapp-mobile")
    private val active get() = File(base, "home")
    private val notice get() = File(base, "handover-38")
    private val rosterDone get() = File(base, "handover-vps-rosters")
    private val detailsDone get() = File(base, "handover-phone-details")
    private val pairings get() = File(app.noBackupFilesDir, "dalapp-pairings.json")
    private val originalPairings get() = File(pairings.path + ".bak").takeUnless { OwnerVault.absent(it) } ?: pairings
    private val database get() = app.getDatabasePath("dalapp.db")

    private fun legacy(): Boolean = !OwnerVault.absent(database) ||
        !OwnerVault.absent(app.getDatabasePath("dalapp-services.db")) ||
        listOf("assistants", "skills", "attachments", "datastore/dalapp_preferences.preferences_pb")
            .any { !OwnerVault.absent(File(app.filesDir, it)) } ||
        listOf("chat-presentation.db", "speech-config-v1", "speech-config-v1.bak",
            "mcp-ssh-installations", "mcp-ssh-installations.bak")
            .any { !OwnerVault.absent(File(app.noBackupFilesDir, it)) }

    @Volatile private var incomplete: JsonObject? = null
    val repairFailed get() = incomplete != null

    private fun needsRoster() = OwnerVault.absent(rosterDone) && !OwnerVault.absent(originalPairings)
    private fun repairNeeded() = !OwnerVault.absent(File(base, "handover-v37.lock")) &&
        (OwnerVault.absent(detailsDone) || needsRoster()) && !OwnerVault.absent(active)

    // Frozen HostFleet 35–37. Never pass the old token, secrets or chat previews to the UI.
    private fun restoreRoster(home: PhoneHome) {
        val source = originalPairings.readText()
        val decoded = source.trimStart().takeIf { it.startsWith("[") } ?: unseal37(source)
        val rows = Json.parseToJsonElement(decoded).jsonArray
        val result = home.tools("device_mcp") {
            put("op", "restore_rosters")
            putJsonArray("rows") {
                for (entry in rows) {
                    val old = entry.jsonObject
                    if (old["paired"] != JsonPrimitive(true) || old["lanPort"]?.jsonPrimitive?.contentOrNull != null) continue
                    addJsonObject {
                        put("id", old.string("sshId"))
                        put("pin", old.string("key"))
                        put("server", old.string("serverId"))
                        putJsonArray("people") {
                            old["roster"]?.jsonArray?.forEach { add(it.jsonObject.string("name")) }
                        }
                    }
                }
            }
        }.jsonObject
        check(result.string("status") == "ok")
        check(rosterDone.createNewFile())
    }

    fun pending(): Boolean = !OwnerVault.absent(notice) || (OwnerVault.absent(active) && legacy()) || repairNeeded()

    fun open(): PhoneHome {
        val owner = OwnerVault(base)
        val first = OwnerVault.absent(base)
        val migrate = OwnerVault.absent(active) && legacy()
        val key = if (first) owner.create() else owner.open()
        try {
            val vault = ConnectionVault(base)
            val slots = ProfileSlots(vault, vault::save, vault::discard, vault::forgetBoth)
            if (migrate) {
                // A process killed after publication will still show this notice.
                val atomic = android.util.AtomicFile(notice)
                val names = mutableListOf<String>()
                fun save(report: JsonObject?) {
                    val bytes = buildJsonObject {
                        put("services", JsonArray(names.map { JsonPrimitive(it) }))
                        report?.let { put("summary", it) }
                    }.toString().encodeToByteArray()
                    val out = atomic.startWrite()
                    try {
                        out.write(bytes)
                        out.fd.sync()
                        atomic.finishWrite(out)
                    } catch (failure: Exception) {
                        atomic.failWrite(out)
                        throw failure
                    }
                }
                save(null)
                val report = NativeBinding.upgrade37(
                    NativeBinding.path(active), key, NativeBinding.path(checkNotNull(database.parentFile)),
                    NativeBinding.path(app.filesDir), slots,
                ) { slot, data ->
                    val original = Json.decodeFromString<ProviderProfile>(data.decodeToString())
                    val profile = try {
                        original.copy(apiKey = unseal37(original.apiKey))
                    } catch (_: GeneralSecurityException) {
                        names += original.effectiveName()
                        save(null)
                        original.copy(apiKey = "")
                    }
                    check(slot.decodeToString() == profile.id)
                    val payload = profile.sealInput(profile.connection(1L, false), profile.updatedAt)
                    vault.save(slot, payload.toString().encodeToByteArray())
                }
                save(report.json().jsonObject)
            }
            val resources = ConnectionVault(base, "resources", "dalapp.mobile.resources.v1")
            val repair = repairNeeded()
            if (repair && OwnerVault.absent(detailsDone)) {
                try {
                    val pending = NativeBinding.repair37(
                        NativeBinding.path(active), key, NativeBinding.path(checkNotNull(database.parentFile)),
                        NativeBinding.path(app.filesDir), resources,
                    ) { encrypted ->
                        try {
                            unseal37(encrypted.decodeToString()).encodeToByteArray()
                        } catch (_: GeneralSecurityException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        } finally { encrypted.fill(0) }
                    }
                    incomplete = pending.json().jsonObject.takeIf { it.isNotEmpty() }
                } catch (_: NativeBinding.Failure) {
                    // Keep the current home usable; no completion marker means retry next launch.
                    incomplete = buildJsonObject {}
                }
            }
            return PhoneHome(active, key, first && !migrate, slots, resources,
                if (app.checkSelfPermission(android.Manifest.permission.INTERNET) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) AndroidHttp(context = app) else null).also { home ->
                if (repair && (incomplete == null || incomplete?.isNotEmpty() == true) &&
                    incomplete?.containsKey("ssh") != true && needsRoster()) {
                    try {
                        restoreRoster(home)
                    } catch (failure: Exception) {
                        val reason = when (failure) {
                            is GeneralSecurityException -> "locked"
                            is IllegalArgumentException -> "content"
                            else -> "storage"
                        }
                        incomplete = JsonObject(incomplete.orEmpty() + ("vps" to JsonPrimitive(reason)))
                    }
                }
            }
        } finally {
            key.fill(0)
        }
    }

    fun result(): JsonObject? = when {
        repairFailed -> incomplete
        OwnerVault.absent(notice) -> null
        else -> android.util.AtomicFile(notice).readFully().json().jsonObject
    }
    fun accept() = java.nio.file.Files.deleteIfExists(notice.toPath())
}
