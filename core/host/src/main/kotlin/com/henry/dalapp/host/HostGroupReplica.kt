package com.henry.dalapp.host

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.groupReplicaProjection
import kotlinx.serialization.Serializable

const val HOST_GROUP_REPLICA_BEGIN = "groupReplicaBegin"
const val HOST_GROUP_REPLICA_PAGE = "groupReplicaPage"
const val HOST_GROUP_REPLICA_COMMIT = "groupReplicaCommit"
const val MAX_GROUP_REPLICA_PAGE_EVENTS = 256

/** A committed public prefix. Generation is the ID of the first profile event. */
@Serializable
data class HostGroupRef(val groupId: String, val generation: String, val through: Int, val digest: String)

@Serializable
data class HostGroupReplicaCursor(val ticket: String, val through: Int, val digest: String)

@Serializable
data class HostGroupReplicaPage(val cursor: HostGroupReplicaCursor, val events: List<GroupEvent>)

fun groupReplicaDigest(previous: String, eventJson: String): String = contentDigest("$previous\n$eventJson")

class HostGroupSyncFailure(val code: String) : IllegalStateException(code)

fun prepareGroupReplica(thread: GroupThread): PreparedGroupReplica = PreparedGroupReplica(thread)

/** A single public prefix, reusable for independent recipient authorizations. */
class PreparedGroupReplica internal constructor(thread: GroupThread) {
    private val events = thread.events.map { it.groupReplicaProjection() }
    private val sizes = IntArray(events.size)
    private val digests = ArrayList<String>(events.size + 1).apply { add("") }
    private val ref: HostGroupRef

    init {
        require(events.firstOrNull()?.profile != null)
        for ((index, event) in events.withIndex()) {
            val encoded = HostWire.json.encodeToString(GroupEvent.serializer(), event)
            val size = encoded.toByteArray(Charsets.UTF_8).size
            require(size <= HostWire.MAX_GROUP_INPUT_BYTES - 2) { "Group replica event exceeds wire limit" }
            sizes[index] = size
            digests.add(groupReplicaDigest(digests.last(), encoded))
        }
        ref = HostGroupRef(thread.id, events.first().id, events.size, digests.last())
    }

    /** BEGIN may reuse the device's committed prefix, but each recipient must COMMIT its own grant. */
    suspend fun sync(
        serverId: String,
        assistantId: String,
        exchange: suspend (HostRequest) -> HostReply,
    ): HostGroupRef {
        suspend fun request(action: String, page: HostGroupReplicaPage? = null, cursor: HostGroupReplicaCursor? = null): HostGroupReplicaCursor {
            val reply = exchange(HostRequest(action, serverId, assistantId = assistantId, groupId = ref.groupId, groupRef = ref,
                groupReplicaPage = page, groupReplicaCursor = cursor))
            if (!reply.ok) throw HostGroupSyncFailure(reply.error)
            return checkNotNull(reply.groupReplicaCursor).also {
                check(it.ticket.isNotEmpty() && it.through in 0..events.size && it.digest == digests[it.through]) { "Invalid group replica cursor" }
            }
        }
        var cursor = request(HOST_GROUP_REPLICA_BEGIN)
        while (cursor.through < events.size) {
            var end = cursor.through
            var bytes = 2
            while (end < events.size && end - cursor.through < MAX_GROUP_REPLICA_PAGE_EVENTS) {
                val added = sizes[end] + if (end > cursor.through) 1 else 0
                if (bytes + added > HostWire.MAX_GROUP_INPUT_BYTES) break
                bytes += added
                end++
            }
            check(end > cursor.through)
            val next = request(HOST_GROUP_REPLICA_PAGE, HostGroupReplicaPage(cursor, events.subList(cursor.through, end)))
            check(next.ticket == cursor.ticket && next.through >= end) { "Group replica did not advance" }
            cursor = next
        }
        val committed = request(HOST_GROUP_REPLICA_COMMIT, cursor = cursor)
        check(committed == cursor)
        return ref
    }
}

suspend fun syncGroupReplica(
    thread: GroupThread,
    serverId: String,
    assistantId: String,
    exchange: suspend (HostRequest) -> HostReply,
): HostGroupRef = prepareGroupReplica(thread).sync(serverId, assistantId, exchange)
