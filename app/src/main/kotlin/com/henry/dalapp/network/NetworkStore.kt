package com.henry.dalapp.network

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.storage.SecretCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

internal val networkJson = Json { ignoreUnknownKeys = true }

@Serializable
internal data class NetworkNode(
    val id: String, val name: String, val sourceId: String, val config: JsonObject,
    // Only a successful compatibility check sets this value. It is not part of the imported outbound.
    val realityPq: Boolean? = null,
)

@Serializable
internal data class NetworkSource(val id: String, val name: String, val url: String?) {
    val subscription get() = url != null
}

@Serializable
internal data class NetworkState(
    val enabled: Boolean = false,
    val domesticDirect: Boolean = false,
    val selectedId: String? = null,
    val nodes: List<NetworkNode> = emptyList(),
    val sources: List<NetworkSource> = emptyList(),
    @Transient val error: String? = null,
    @Transient val skippedNodes: Int = 0,
) {
    val selected get() = nodes.firstOrNull { it.id == selectedId }

    fun requiresRouteSwitch(previous: NetworkState) = enabled != previous.enabled || enabled &&
        (selectedId != previous.selectedId || domesticDirect != previous.domesticDirect)

    fun learnRealityPq(expected: NetworkNode, mode: Boolean): NetworkState? {
        val live = selected ?: return null
        if (!enabled || live.id != expected.id || live.realityPq != expected.realityPq || !canLearnRealityPq(live)) return null
        if (live.realityPq == mode) return this
        return copy(nodes = nodes.map { if (it.id == live.id) it.copy(realityPq = mode) else it })
    }

    fun replace(sourceId: String, replacement: List<NetworkNode>): NetworkState {
        val previous = nodes.filter { it.sourceId == sourceId }.associateBy { it.id }
        val updated = nodes.filterNot { it.sourceId == sourceId } + replacement.distinctBy { it.id }.map { node ->
            previous[node.id]?.realityPq?.let { node.copy(realityPq = it) } ?: node
        }
        return copy(nodes = updated, selectedId = selectedId?.takeIf { id -> updated.any { it.id == id } })
    }
}

/** Device-only: credentials and signed subscription URLs are never part of portable backups. */
internal class NetworkStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "network.enc"))

    fun read(): NetworkState {
        val bytes = try { file.readFully() } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return NetworkState()
        }
        return networkJson.decodeFromString<NetworkState>(SecretCipher.decrypt(bytes.decodeToString()))
    }

    fun save(state: NetworkState) {
        val bytes = SecretCipher.encrypt(networkJson.encodeToString(state)).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}
