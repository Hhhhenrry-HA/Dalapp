package com.henry.dalapp.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DshProtocolTest {
    @Test fun bundleListRemainsAnArray() {
        val bundles = """[{"name":"deliver-response","installed":true,"enabled":true}]"""
        val reply = """{"type":"server-response","rpcId":"r","result":{"ok":true,"value":$bundles}}"""
        assertEquals(Json.parseToJsonElement(bundles), DshHttp.parseRpcResult(reply))
    }

    @Test fun successfulResponseCanOmitItsValueOrReturnJsonNull() {
        assertNull(DshHttp.parseRpcResult("""{"type":"server-response","rpcId":"r","result":{"ok":true}}"""))
        assertEquals(JsonNull, DshHttp.parseRpcResult(
            """{"type":"server-response","rpcId":"r","result":{"ok":true,"value":null}}""",
        ))
    }

    @Test fun businessFailurePreservesTheProtocolCodeAndDetails() {
        val details = """{"field":"spec"}"""
        val reply = """{"type":"server-response","rpcId":"r","result":{"ok":false,"error":{"code":"gateway/arguments-invalid","message":"bad","details":$details}}}"""
        val failure = assertThrows(DshRemoteException::class.java) { DshHttp.parseRpcResult(reply) }
        assertEquals("gateway/arguments-invalid", failure.code)
        assertEquals(Json.parseToJsonElement(details), failure.details)
    }

    @Test fun missingResultIsNotSuccessful() {
        val failure = assertThrows(DshRemoteException::class.java) {
            DshHttp.parseRpcResult("""{"type":"server-response","rpcId":"r"}""")
        }
        assertEquals("client/bad-response", failure.code)
    }
}
