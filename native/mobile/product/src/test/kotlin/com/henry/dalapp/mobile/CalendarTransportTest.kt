package com.henry.dalapp.mobile

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class CalendarTransportTest : ResidentFixture() {
    // A device-only task must never borrow assistant credentials or trigger
    // a paid request. A duplicated click must acknowledge the existing read.
    @Test fun publicFeedUsesNoAssistantAndNoSavedSecret() {
        respondGet = { """{"tag_name":"v1.0"}""" }
        home(true).use { h ->
            val plan = h.command("save_plan") {
                putJsonObject("edit") {
                    put("title", "查看更新")
                    put("instruction", "sample/tool")
                    put("assignment", "Release")
                    put("notice", "All")
                    putJsonObject("timing") {
                        put("zone", "UTC")
                        put("start", "2099-01-01T12:00")
                        put("repeat", "once")
                    }
                }
            }.jsonPrimitive.long
            fun runOnce() = h.command("change_timer") {
                putJsonObject("stamp") { put("id", plan); put("revision", 1) }
                putJsonObject("change") { putJsonObject("Run") { put("request", "sample-token") } }
            }.jsonPrimitive.long
            val clock = runOnce()
            assertEquals(clock, runOnce())
            fun current() = h.command("task_entry") {
                putJsonObject("link") { put("Clock", clock) }
            }.jsonObject
            val deadline = System.nanoTime() + 8_000_000_000L
            while (current().flag("active") && System.nanoTime() < deadline) Thread.sleep(20)
            assertEquals("Baseline", current().string("status"))
            assertEquals("v1.0", current().string("answer"))
            val request = calls.single()
            assertEquals("https://api.github.com/repos/sample/tool/releases/latest", request.url)
            assertFalse(request.headers.contains("authorization", ignoreCase = true))
            assertTrue(request.body.isEmpty())
        }
        home(false).use { h ->
            val state = h.command("task_signals") { put("foreground", false) }.jsonObject
            assertTrue(state.getValue("alerts").jsonArray.isEmpty())
            assertEquals(1, calls.size)
        }
    }
}
