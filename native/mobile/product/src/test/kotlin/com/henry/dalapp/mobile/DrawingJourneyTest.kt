package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.session.UiMessages
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class DrawingJourneyTest : OriginalScreenJourney() {
    // A second tap before the button redraws, a damaged receipt and reopening
    // settings must not purchase a second image or discard the draft on failure.
    @Test fun repeatedTapAndLostPreviewReceiptOnlyBuyOnce() {
        val prompt = "画一轮新月"
        val endpoint = "https://art.invalid/v1"
        val finish = CountDownLatch(1)
        respond = {
            check(finish.await(15, TimeUnit.SECONDS))
            """{"data":[{"b64_json":"bad!"}]}"""
        }
        home(true).use { h ->
            val resident = AndroidResident { h }
            runBlocking { AssistantModels(resident, UiMessages()).create("设计师") }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_drawing))
                button(getString(R.string.ext_images))
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(1)?.invoke(AnnotatedString(endpoint)) == true
                }
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .lastOrNull()?.invoke(AnnotatedString(prompt)) == true
                }
                fun draw() = nodes().firstNotNullOfOrNull { node ->
                    val cfg = node.config
                    if (SemanticsProperties.Disabled !in cfg && cfg.getOrNull(SemanticsProperties.Text)
                            ?.any { it.text == getString(R.string.ext_try) } == true)
                        cfg.getOrNull(SemanticsActions.OnClick)?.action else null
                }
                try {
                    await {
                        val tap = draw() ?: return@await false
                        tap()
                        tap()
                        true
                    }
                    await { calls.isNotEmpty() && draw() == null }
                } finally { finish.countDown() }
                await { draw() != null }
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == prompt })
            }
        }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_drawing))
                await { has(getString(R.string.ext_try)) }
            }
        }
        val sale = calls.single()
        assertEquals("$endpoint/images/generations", sale.url)
        assertEquals(prompt, Json.parseToJsonElement(sale.body).jsonObject.string("prompt"))
    }
}
