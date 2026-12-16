package com.henry.dalapp.feature.remote

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.henry.dalapp.dsh.DshCredential
import com.henry.dalapp.dsh.DshEndpoint
import com.henry.dalapp.storage.SecretCipher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 保存过的一台远程 AI。
 * 地址与 Cookie 必须一起保存：Cookie 绑定登录时的 host:port，换地址就失效。
 */
data class RemoteConnection(
    val id: String,
    /** 用户起的名字，侧栏与切换菜单里只显示它。 */
    val name: String,
    val endpoint: DshEndpoint,
    val credential: DshCredential,
    /** 上次打开的会话，重新进入时回到这里。 */
    val lastSessionId: String?,
)

/**
 * 远程模式自己的持久数据：保存的连接、当前模式。独立文件 `remote_connections`，删除功能时删掉它即可。
 *
 * - 连接是用户长期事实（手动添加），必须跨重启保留；Cookie 值用 Android Keystore 加密后落盘。
 * - 当前模式（本机 / 哪台远程）是用户选择，重启后保持。
 * - 远程会话的内容不在这里：它们的唯一事实来源是远程那台电脑，每次打开都重新拉取。
 */
class RemoteConnectionStore(context: Context) {
    private val store = context.applicationContext.remotePrefs

    /** 已保存的连接。 */
    val connections: Flow<List<RemoteConnection>> = store.data.map { prefs ->
        prefs[CONNECTIONS]?.let { decode(it) }.orEmpty()
    }

    /** 当前选中的远程连接；null 表示本机模式。 */
    val activeId: Flow<String?> = store.data.map { it[ACTIVE_ID] }

    /** 新增或更新（同一地址视为同一台，重新登录时更新 Cookie 与名字）。返回保存后的 id。 */
    suspend fun upsert(name: String, endpoint: DshEndpoint, credential: DshCredential, newId: () -> String): String {
        var savedId = ""
        store.edit { prefs ->
            val list = prefs[CONNECTIONS]?.let { decode(it) }.orEmpty()
            val existing = list.firstOrNull { it.endpoint == endpoint }
            val saved = existing?.copy(name = name, credential = credential)
                ?: RemoteConnection(newId(), name, endpoint, credential, lastSessionId = null)
            savedId = saved.id
            prefs[CONNECTIONS] = encode(list.filterNot { it.id == saved.id } + saved)
        }
        return savedId
    }

    suspend fun rename(id: String, name: String) = update(id) { it.copy(name = name) }

    suspend fun rememberSession(id: String, sessionId: String) = update(id) { it.copy(lastSessionId = sessionId) }

    suspend fun delete(id: String) {
        store.edit { prefs ->
            val list = prefs[CONNECTIONS]?.let { decode(it) }.orEmpty()
            prefs[CONNECTIONS] = encode(list.filterNot { it.id == id })
            if (prefs[ACTIVE_ID] == id) prefs.remove(ACTIVE_ID)
        }
    }

    suspend fun setActive(id: String?) {
        store.edit { prefs -> if (id == null) prefs.remove(ACTIVE_ID) else prefs[ACTIVE_ID] = id }
    }

    private suspend fun update(id: String, change: (RemoteConnection) -> RemoteConnection) {
        store.edit { prefs ->
            val list = prefs[CONNECTIONS]?.let { decode(it) }.orEmpty()
            prefs[CONNECTIONS] = encode(list.map { if (it.id == id) change(it) else it })
        }
    }

    /** 落盘格式。只在本类内使用；Cookie 值存密文。 */
    @Serializable
    private data class Stored(
        val id: String,
        val name: String,
        val baseUrl: String,
        val cookieName: String,
        val cookieValueEncrypted: String,
        val lastSessionId: String? = null,
    )

    private fun encode(list: List<RemoteConnection>): String = json.encodeToString(
        ListSerializer(Stored.serializer()),
        list.map {
            Stored(it.id, it.name, it.endpoint.baseUrl, it.credential.cookieName, SecretCipher.encrypt(it.credential.cookieValue), it.lastSessionId)
        },
    )

    private fun decode(text: String): List<RemoteConnection> =
        json.decodeFromString(ListSerializer(Stored.serializer()), text).map {
            // 解密失败（例如 Keystore 被清）得到空值：保留连接，服务端会拒绝，界面提示重新登录
            RemoteConnection(it.id, it.name, DshEndpoint(it.baseUrl), DshCredential(it.cookieName, SecretCipher.decrypt(it.cookieValueEncrypted)), it.lastSessionId)
        }

    private companion object {
        val CONNECTIONS = stringPreferencesKey("connections")
        val ACTIVE_ID = stringPreferencesKey("active_id")
        val json = Json { ignoreUnknownKeys = true }
    }
}

private val Context.remotePrefs by preferencesDataStore(name = "remote_connections")
