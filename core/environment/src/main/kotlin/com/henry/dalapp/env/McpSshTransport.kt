package com.henry.dalapp.env

import kotlinx.serialization.json.*
import java.io.IOException

class McpDeviceFailure(val code: String) : IOException()

/** A pinned, manually selected SSH account. Only the constant program enters the SSH command line. */
object McpSshTransport {
    internal val command = "PATH=/usr/local/bin:/usr/bin:/bin; export PATH; exec python3 -I -c '" + mcpSshProgram.replace("'", "'\\''") + "'"
    internal fun encode(request: JsonObject): ByteArray {
        val bytes = request.toString().encodeToByteArray()
        if (bytes.size > 262144) throw McpDeviceFailure("input")
        return bytes
    }

    suspend fun send(target: SshEnvironmentConfig, request: JsonObject): JsonObject {
        if (!target.hostVerified) throw SshHostUnverified()
        val input = encode(request)
        val timeout = when (request["action"]?.jsonPrimitive?.content) {
            "inspect" -> 40_000L
            "install" -> 125_000L
            "stop" -> 15_000L
            else -> 70_000L
        }
        val raw = try {
            SshRemoteWorkspace(target).use { ssh -> ssh.dalappExec(command, input, timeout) }
        } catch (error: DalappHostCommandFailed) {
            if (error.exitCode == 127) throw McpDeviceFailure("python")
            throw error
        }
        val response = Json.parseToJsonElement(raw).jsonObject
        if (response["ok"] != JsonPrimitive(true)) throw McpDeviceFailure(response["code"]?.jsonPrimitive?.content.orEmpty())
        return response.getValue("data").jsonObject
    }
}
