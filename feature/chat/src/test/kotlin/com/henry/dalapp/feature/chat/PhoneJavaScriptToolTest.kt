package com.henry.dalapp.feature.chat

import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

class PhoneJavaScriptToolTest {
    @Test fun `only code and distinct workspace files are accepted`() {
        val request = buildJsonObject {
            put("code", "return input.toUpperCase()")
            put("input", "资料/in.txt")
            put("output", "资料/out.txt")
        }
        assertEquals(PhoneScriptRequest("return input.toUpperCase()", "资料/in.txt", "资料/out.txt"), phoneScriptRequest(request))
        for ((key, value) in listOf(
            "input" to JsonPrimitive("../outside"), "output" to JsonPrimitive("/outside"),
            "output" to JsonPrimitive("资料/in.txt"), "workspace" to JsonPrimitive("remote"),
            "input" to JsonNull, "code" to JsonPrimitive(false), "code" to JsonPrimitive(" "),
            "code" to JsonPrimitive("数".repeat(22_000)),
        )) assertNull(phoneScriptRequest(JsonObject(request + (key to value))))
    }

    // Simulate a binder reply arriving on either side of cancellation, without Android or JS.
    private class Connection : FutureTask<String>(Callable { "bound" }), ListenableFuture<String> {
        private lateinit var deliver: () -> Unit
        override fun addListener(listener: Runnable, executor: Executor) {
            deliver = { executor.execute(listener) }
        }
        override fun done() = deliver()
    }

    @Test fun `a cancelled call closes even a late sandbox connection exactly once`() = runTest {
        for (cancelFirst in listOf(true, false)) {
            val connection = Connection()
            val closed = mutableListOf<String>()
            val pending = launch(start = CoroutineStart.UNDISPATCHED) {
                connection.awaitResult { closed += it }
                fail("Cancelled caller took the connection")
            }
            if (cancelFirst) pending.cancelAndJoin()
            connection.run()
            if (!cancelFirst) pending.cancelAndJoin()
            assertEquals(listOf("bound"), closed)
        }
    }
}
