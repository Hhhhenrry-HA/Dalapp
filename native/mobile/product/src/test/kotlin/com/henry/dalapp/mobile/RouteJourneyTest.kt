package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class RouteJourneyTest : OriginalScreenJourney() {
    // Losing a selected proxy on reopen or failed edit can expose request destinations.
    @Test fun savedRouteIsSharedByDiscoveryAndToolsAndCannotSilentlyFallBack() {
        val label = "旅行节点"
        val address = "proxy.invalid"
        val endpoint = "https://art.invalid/v1"
        home(true).use { h ->
            val resident = AndroidResident { h }
            runBlocking { AssistantModels(resident, UiMessages()).create("小棠") }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.network_title))
                button(getString(R.string.network_add))
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .lastOrNull()?.invoke(AnnotatedString("http://$address:8031#$label")) == true
                }
                button(getString(R.string.network_add_confirm))
                await { has(label) }
            }
            val state = h.network(buildJsonObject { put("action", "read") })
            val node = state.getValue("nodes").jsonArray.single().jsonObject.string("id")
            val selected = h.network(buildJsonObject {
                put("action","select"); put("revision",state.number("revision")); put("id",node)
            })
            val enabled = h.network(buildJsonObject {
                put("action","enable"); put("revision",selected.number("revision")); put("value",true)
            })
            failWrite = true
            assertThrows(NativeBinding.Failure::class.java) {
                h.network(buildJsonObject {
                    put("action","enable"); put("revision",enabled.number("revision")); put("value",false)
                })
            }
            failWrite = false
        }
        home(false).use { h ->
            val cfg = ProviderProfile(name = "清单", baseUrl = endpoint, apiKey = "sample")
            h.discover(cfg)
            val first = Json.parseToJsonElement(routes.single()!!).jsonObject
            assertEquals(address, first.getValue("config").jsonObject.string("server"))
            val state = h.network(buildJsonObject { put("action","read") })
            h.network(buildJsonObject {
                put("action","domestic"); put("revision",state.number("revision")); put("value",true)
            })
            // A classified destination can use only the approved DNS answers;
            // a wrong question must stop before any application request leaves.
            val target = "https://www.qq.com/v1"
            val resolver = "https://dns.alidns.com/resolve?"
            val before = calls.size
            assertThrows(NativeBinding.Failure::class.java) { h.discover(cfg.copy(baseUrl = target)) }
            assertTrue(calls.drop(before).all { it.url.startsWith(resolver) })
            respondGet = { request ->
                when {
                    request.url.startsWith(resolver) && request.url.endsWith("type=1") ->
                        """{"Status":0,"TC":false,"Question":{"type":1,"name":"www.qq.com."},"Answer":[{"name":"www.qq.com.","type":1,"data":"1.1.1.1"}]}"""
                    request.url.startsWith(resolver) ->
                        """{"Status":0,"TC":false,"Question":{"type":28,"name":"www.qq.com."}}"""
                    else -> """{"data":[{"id":"same"}]}"""
                }
            }
            h.discover(cfg.copy(baseUrl = target))
            assertEquals("1.1.1.1", Json.parseToJsonElement(routes.last()!!).jsonObject
                .getValue("addresses").jsonArray.single().jsonPrimitive.content)
            assertEquals("direct", Json.parseToJsonElement(routes.last()!!).jsonObject.string("mode"))
            respond = { """{"data":[{"b64_json":"invalid"}]}""" }
            assertThrows(NativeBinding.Failure::class.java) {
                h.previewTool(buildJsonObject {
                    put("prompt","远山")
                    putJsonObject("config") {
                        put("type","image"); put("endpoint",endpoint); put("credential","sample")
                        putJsonObject("profile") { put("engine","images"); put("model","paint") }
                    }
                })
            }
            assertEquals(routes.first(), routes.last())
            assertEquals(1, calls.count { it.url.endsWith("/images/generations") })
        }

        // A temporarily unreadable vault must neither reset the saved route
        // nor let a request escape over the system network during recovery.
        val saved = resources.getValue("!network").copyOf()
        resources["!network"] = byteArrayOf()
        val cfg = ProviderProfile(name = "清单", baseUrl = endpoint, apiKey = "sample")
        val beforeRecovery = calls.size
        home(false).use { h ->
            val blocked = h.network(buildJsonObject { put("action", "read") })
            assertEquals("broken", blocked.string("status"))
            assertThrows(NativeBinding.Failure::class.java) { h.discover(cfg) }
            assertEquals(beforeRecovery, calls.size)
            resources["!network"] = saved.copyOf()
            assertThrows(NativeBinding.Failure::class.java) {
                h.network(buildJsonObject { put("action", "reset"); put("revision", blocked.number("revision")) })
            }
            assertArrayEquals(saved, resources.getValue("!network"))
            h.discover(cfg)
            assertEquals(address, Json.parseToJsonElement(routes.last()!!).jsonObject
                .getValue("config").jsonObject.string("server"))

            val current = h.network(buildJsonObject { put("action", "read") })
            h.network(buildJsonObject {
                put("action", "delete")
                put("revision", current.number("revision"))
                put("id", current.getValue("sources").jsonArray.single().jsonObject.string("id"))
            })
        }
        // Dropping the active source must keep traffic blocked across restart.
        home(false).use { h ->
            val page = h.network(buildJsonObject { put("action", "read") })
            assertTrue(page.flag("enabled"))
            assertEquals("choose", page.string("status"))
            assertFalse(page.flag("canTest"))
            val before = calls.size
            assertThrows(NativeBinding.Failure::class.java) { h.discover(cfg) }
            assertEquals(before, calls.size)
        }
    }
}
