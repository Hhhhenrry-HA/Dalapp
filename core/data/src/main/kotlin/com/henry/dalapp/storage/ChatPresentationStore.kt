package com.henry.dalapp.storage

import android.content.Context
import android.net.Uri
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal const val UNSEEDED_INCOMING = -1

/**
 * Phone-only preferences. A -1 incoming count means there is no trusted baseline yet;
 * 0/null is a known empty cursor. Update [seenIncoming] and [seenId] together.
 * [hiddenUntilId] is the last visible message anchor captured by “remove from list”, not a tombstone.
 * The inbox owns incoming classification, cursor validity and unhiding when a new message arrives.
 */
data class ChatPreferences(
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val markedUnread: Boolean = false,
    val hiddenUntilId: String? = null,
    val seenIncoming: Int = UNSEEDED_INCOMING,
    val seenId: String? = null,
) {
    internal fun withoutHistory(incoming: Int) = copy(markedUnread = false, hiddenUntilId = null, seenIncoming = incoming, seenId = null)
}

data class ChatPresentationState internal constructor(
    val preferences: Map<String, ChatPreferences> = emptyMap(),
    val avatars: Map<String, File> = emptyMap(),
    val selfNickname: String = "",
    /** At least one authoritative read completed; earlier values survive a later read failure. */
    val loaded: Boolean = false,
    val readFailure: Throwable? = null,
    val photoCleanupFailure: IOException? = null,
) {
    fun forChat(key: String): ChatPreferences = preferences[key] ?: ChatDefaults
}

private val ChatDefaults = ChatPreferences()
private const val SELF = "self"

/**
 * Installation-local UI state, not identity, history, backup data or a synchronization source.
 * Read/write errors are not converted to successful empty state. No read or disk access in [isMuted].
 * Mutations publish only after the changed rows commit; transforms run once and must be side-effect free.
 */
class ChatPresentationStore private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val files = context.noBackupFilesDir.resolve("chat-avatars")
    private val db = Room.databaseBuilder(context, ChatPresentationDatabase::class.java,
        context.noBackupFilesDir.resolve("chat-presentation.db").absolutePath).build()
    private val dao = db.rows()
    private var rows = emptyMap<String, ChatPresentationRow>()
    private val avatarEdits = mutableMapOf<String, Any>()
    private val photoJobs = hashSetOf<Any>()
    private val photoDecode = Mutex()
    private val mutableState = MutableStateFlow(ChatPresentationState())
    val state: StateFlow<ChatPresentationState> = mutableState.asStateFlow()

    init {
        scope.launch {
            try { reload() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* reload publishes the failure for the UI before throwing. */ }
        }
    }

    /** Before the first successful read, returns false so startup never hides notifications. */
    fun isMuted(key: String): Boolean = state.value.forChat(key).muted

    suspend fun reload() = serialized {
        readRows()
        sweepPhotos()
    }

    suspend fun update(key: String, transform: (ChatPreferences) -> ChatPreferences) = mutate {
        requireChatKey(key)
        val row = rows[key] ?: ChatPresentationRow(key)
        val value = transform(row.preferences())
        require(value.seenIncoming >= UNSEEDED_INCOMING)
        require(value.seenIncoming != UNSEEDED_INCOMING || value.seenId == null)
        require(value.hiddenUntilId == null || value.hiddenUntilId.isNotBlank())
        require(value.seenId == null || value.seenId.isNotBlank())
        commit(listOf(row.withPreferences(value)))
    }

    /** Initialize only previously unseen cursors, without overwriting a concurrent user action. */
    suspend fun seedReads(baselines: Map<String, Pair<Int, String?>>) = mutate {
        commit(baselines.mapNotNull { (key, baseline) ->
            requireChatKey(key)
            val (incoming, id) = baseline
            require(incoming >= 0 && (id == null || id.isNotBlank()))
            val row = rows[key] ?: ChatPresentationRow(key)
            row.takeIf { it.seenIncoming == UNSEEDED_INCOMING }?.copy(seenIncoming = incoming, seenId = id)
        })
    }

    /** Pass a picker result immediately; the original URI is neither remembered nor synchronized. */
    suspend fun setAvatar(key: String, photo: Uri?) {
        requireKey(key)
        val token = Any()
        var pending: File? = null
        var failure: Throwable? = null
        try {
            serialized { avatarEdits[key] = token; photoJobs.add(token) }
            // Decode outside the lock: a cloud photo must not delay unrelated cursor writes.
            if (photo != null) withContext(Dispatchers.IO) {
                photoDecode.withLock {
                    mutex.withLock {
                        if (avatarEdits[key] !== token) throw CancellationException("Photo selection was superseded")
                    }
                    pending = prepareChatAvatar(context, photo)
                }
            }
            mutate {
                if (avatarEdits[key] !== token) throw CancellationException("Photo selection was superseded")
                val row = rows[key] ?: ChatPresentationRow(key)
                val selected = pending
                val name = selected?.let { freshAvatarName() }
                if (selected != null && !selected.renameTo(files.resolve(checkNotNull(name)))) {
                    throw IOException("Could not publish the selected photo")
                }
                try { commit(listOf(row.copy(avatar = name))) }
                catch (e: Exception) {
                    if (name != null && rows[key]?.avatar != name) {
                        try { discardFile(files.resolve(name)) }
                        catch (cleanup: IOException) { e.addSuppressed(cleanup) }
                    }
                    throw e
                }
            }
        } catch (e: Exception) {
            failure = e
            throw e
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { pending?.let(::discardFile) }
                catch (e: IOException) { failure?.addSuppressed(e) ?: throw e }
                finally { mutex.withLock { avatarEdits.remove(key, token); photoJobs.remove(token) } }
            }
        }
    }

    suspend fun setSelfNickname(name: String) = mutate {
        val trimmed = name.trim()
        require(validNickname(trimmed))
        commit(listOf((rows[SELF] ?: ChatPresentationRow(SELF)).copy(nickname = trimmed)))
    }

    /** Clear only history-dependent state; leave the avatar, pin and notification preference. */
    suspend fun clearHistory(key: String) = update(key) { it.withoutHistory(incoming = 0) }

    suspend fun remove(key: String) = removeAll(setOf(key))

    /** For confirmed deletions/unpair. Read cursors, preferences and custom photos all go away. */
    suspend fun removeAll(keys: Set<String>) = mutate {
        keys.forEach(::requireChatKey)
        keys.forEach { avatarEdits.remove(it) }
        commit(emptyList(), keys)
        // Include any unreferenced photo left by a previous interrupted commit or cleanup failure.
        sweepPhotos()
    }

    /** Forget every local preference/photo for a confirmed unpair, even if not in the last device roster. */
    suspend fun removeHosted(serverId: String) = mutate {
        fun owned(key: String) = com.henry.dalapp.host.HostedId.parse(key)?.server == serverId
        avatarEdits.keys.removeAll(::owned)
        commit(emptyList(), rows.keys.filterTo(mutableSetOf(), ::owned))
        sweepPhotos()
    }

    /** Do not pass partial or stale rosters (particularly when a VPS is offline). */
    suspend fun retainChats(keys: Set<String>) = mutate {
        avatarEdits.keys.retainAll { it == SELF || it in keys }
        commit(emptyList(), rows.keys.filterTo(mutableSetOf()) { it != SELF && it !in keys })
        sweepPhotos()
    }

    /** Rebase only conversations whose history was replaced by a successful import. */
    suspend fun resetAfterRestore(keys: Set<String>) = mutate {
        keys.forEach(::requireChatKey)
        commit(keys.mapNotNull { key -> rows[key]?.let { it.withPreferences(it.preferences().withoutHistory(UNSEEDED_INCOMING)) } })
    }

    private suspend fun serialized(block: suspend () -> Unit) = withContext(Dispatchers.IO) {
        mutex.withLock { block() }
    }

    // Once a transaction starts, cancellation must not leave the process snapshot behind Room.
    private suspend fun mutate(block: suspend () -> Unit) = serialized {
        if (!state.value.loaded || state.value.readFailure != null) readRows()
        withContext(NonCancellable) { block() }
    }

    private suspend fun readRows() {
        try {
            val loaded = dao.load().associateBy { it.key }
            loaded.values.forEach { row -> row.avatar?.let(::requirePhotoName) }
            rows = loaded
            publish()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            mutableState.value = state.value.copy(readFailure = e)
            throw e
        }
    }

    private suspend fun commit(values: List<ChatPresentationRow>, removed: Set<String> = emptySet()) {
        val changed = values.filter { it != rows[it.key] }
        val updates = changed.filterNot(ChatPresentationRow::isEmpty)
        val deletions = (removed + changed.filter(ChatPresentationRow::isEmpty).map { it.key }).filter { it in rows }
        if (updates.isEmpty() && deletions.isEmpty()) return
        val affected = (updates.map { it.key } + deletions).toSet()
        val previousFiles = affected.mapNotNull { rows[it]?.avatar }.toSet()
        db.withTransaction {
            if (updates.isNotEmpty()) dao.save(updates)
            // Stay under SQLite's bind limit even for large restores.
            deletions.chunked(500).forEach { dao.delete(it) }
        }
        rows = rows - deletions.toSet() + updates.associateBy { it.key }
        publish()
        val inUse = affected.mapNotNull { rows[it]?.avatar }.toSet()
        try { (previousFiles - inUse).forEach { discardFile(files.resolve(it)) } }
        catch (e: IOException) {
            mutableState.value = state.value.copy(photoCleanupFailure = e)
            throw e
        }
    }

    private fun publish() {
        mutableState.value = ChatPresentationState(
            preferences = buildMap {
                for ((key, row) in rows) if (key != SELF) {
                    val preferences = row.preferences()
                    if (preferences != ChatDefaults) put(key, preferences)
                }
            },
            avatars = buildMap {
                for ((key, row) in rows) row.avatar?.let { put(key, files.resolve(it)) }
            },
            selfNickname = rows[SELF]?.nickname.orEmpty(),
            loaded = true,
            photoCleanupFailure = state.value.photoCleanupFailure,
        )
    }

    private fun sweepPhotos() {
        try {
            val referenced = rows.values.mapNotNullTo(hashSetOf()) { it.avatar }
            val entries = if (!files.exists()) emptyArray() else files.listFiles()
                ?: throw IOException("Could not list private photos")
            for (file in entries) {
                if ((photoName.matches(file.name) && file.name !in referenced) ||
                    (photoJobs.isEmpty() && file.name.startsWith("avatar-pending-") && file.extension == "tmp")) {
                    discardFile(file)
                }
            }
            mutableState.value = state.value.copy(photoCleanupFailure = null)
        } catch (e: IOException) {
            mutableState.value = state.value.copy(photoCleanupFailure = e)
            throw e
        }
    }

    companion object {
        const val MAX_NICKNAME_LENGTH = 40
        fun validNickname(name: String): Boolean = name.trim().let {
            it.codePointCount(0, it.length) <= MAX_NICKNAME_LENGTH && it.none(Char::isISOControl)
        }
        @Volatile private var instance: ChatPresentationStore? = null

        // Robolectric recreates the application and its private directory without restarting the JVM.
        internal suspend fun resetForTests() {
            val previous = synchronized(this) { instance.also { instance = null } } ?: return
            val job = previous.scope.coroutineContext[kotlinx.coroutines.Job]!!
            job.cancel()
            job.join()
            previous.db.close()
        }

        fun get(context: Context): ChatPresentationStore = instance ?: synchronized(this) {
            instance ?: ChatPresentationStore(context.applicationContext).also { instance = it }
        }
    }
}

private fun validKey(key: String) = key.isNotBlank() && key.length <= 256 && key.none(Char::isISOControl)
internal fun validChatKey(key: String) = key != SELF && validKey(key)

/** Local assistants have unqualified IDs; colons belong to device, journal and notification keys. */
fun validPhoneAssistantId(id: String): Boolean = validChatKey(id) && id != "." && id != ".." &&
    id.none { it == ':' || it == '/' || it == '\\' || it.isWhitespace() }
private fun requireKey(key: String) = require(validKey(key))
private fun requireChatKey(key: String) = require(validChatKey(key))

@Entity(tableName = "chat_presentation")
internal data class ChatPresentationRow(
    @PrimaryKey val key: String,
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val markedUnread: Boolean = false,
    val hiddenUntilId: String? = null,
    val seenIncoming: Int = UNSEEDED_INCOMING,
    val seenId: String? = null,
    val avatar: String? = null,
    val nickname: String = "",
) {
    fun preferences() = ChatPreferences(pinned, muted, markedUnread, hiddenUntilId, seenIncoming, seenId)
    fun isEmpty() = avatar == null && nickname.isEmpty() && preferences() == ChatDefaults
    fun withPreferences(value: ChatPreferences) = copy(pinned = value.pinned, muted = value.muted,
        markedUnread = value.markedUnread, hiddenUntilId = value.hiddenUntilId, seenIncoming = value.seenIncoming, seenId = value.seenId)
}

@Dao
internal interface ChatPresentationDao {
    @Query("SELECT * FROM chat_presentation") suspend fun load(): List<ChatPresentationRow>
    @Upsert suspend fun save(rows: List<ChatPresentationRow>)
    @Query("DELETE FROM chat_presentation WHERE `key` IN (:keys)") suspend fun delete(keys: List<String>)
}

@Database(entities = [ChatPresentationRow::class], version = 1, exportSchema = false)
internal abstract class ChatPresentationDatabase : RoomDatabase() {
    abstract fun rows(): ChatPresentationDao
}
