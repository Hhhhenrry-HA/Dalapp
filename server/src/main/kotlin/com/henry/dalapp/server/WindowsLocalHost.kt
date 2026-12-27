package com.henry.dalapp.server

import com.henry.dalapp.env.DalappRpcLimits
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Path

/** Local OS-authenticated transport. The caller reconciles lost replies; a write is never retried here. */
class WindowsLocalHost internal constructor(private val root: Path) {
    constructor() : this(WindowsEndpoint.dataPath())

    companion object {
        /** Keep the chooser's file and every directory stable during the client-side snapshot. */
        fun <T> withSelectedFile(path: Path, read: () -> T): T {
            require(path.isAbsolute && path.normalize() == path)
            return WindowsPaths.withDirectory(path.parent) {
                WindowsPaths.pin(path) { _, info ->
                    info.requireSingleFile()
                    read()
                }
            }
        }
    }

    suspend fun request(request: HostRequest): HostReply = withTimeout(45_000) {
        require(request.token.isEmpty())
        runInterruptible(Dispatchers.IO) {
            val bytes = HostWire.json.encodeToString(request).encodeToByteArray()
            require(bytes.size <= DalappRpcLimits.MAX_REQUEST_BYTES)
            WindowsEndpoint.connect(root).use { pipe ->
                pipe.output.write(bytes)
                pipe.output.write('\n'.code)
                val frame = readDalappFrame(pipe.input, DalappRpcLimits.MAX_REPLY_BYTES)
                    ?: throw IOException("Missing local host response")
                val reply = HostWire.json.decodeFromString<HostReply>(frame.toByteArray().decodeToString(throwOnInvalidSequence = true))
                if (reply.version != HostWire.VERSION || reply.ok && request.action != "ping" && reply.serverId != request.serverId)
                    throw IOException("Local host identity or protocol changed")
                reply
            }
        }
    }
}
