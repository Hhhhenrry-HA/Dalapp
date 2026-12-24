package com.henry.dalapp.speech

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun rejectsCipherPassThroughOnReadAndWrite() = runBlocking {
        val file = File(temporary.root, "config")
        val identity = SpeechStore.forTest(file, { it }, { it })
        val config = SpeechConfig(asr = AsrConfig(AsrProvider.DEEPSEEK, apiKey = "synthetic-asr-key"))
        val saveFailure = runCatching { identity.save(config) }.exceptionOrNull() as SpeechException
        assertEquals(SpeechError.STORAGE, saveFailure.error)
        assertFalse(file.exists())
        file.writeText(""" {"asr":{"provider":"DEEPSEEK","apiKey":"synthetic-asr-key"}} """)
        val readFailure = runCatching { identity.load() }.exceptionOrNull() as SpeechException
        assertEquals(SpeechError.STORAGE, readFailure.error)
        assertEquals(SpeechConfig(), identity.config.value)
    }

    @Test fun savedCloudSpeechProfileCanPlayAndGenerateWithoutExtraSettings() = runBlocking {
        val file = File(temporary.root, "legacy-config").apply { writeText("fixture-ciphertext") }
        val reader = SpeechStore.forTest(file, { error("Unexpected write") }, {
            """{"tts":{"provider":"OPENAI","apiKey":"synthetic-key","voiceId":"alloy"},"autoSpeak":true}"""
        })
        val config = reader.load()
        assertTrue(config.tts.isConfigured)
        assertTrue(config.autoSpeak)
        assertTrue(config.tts.canGenerateVoice)
        assertEquals("alloy", config.tts.voiceId)
    }

    @Test fun fishLibraryEditsDoNotChangeTheActiveServiceOrVoice() = runBlocking {
        val file = File(temporary.root, "library")
        var fail = false
        fun store() = SpeechStore.forTest(file, { if (fail) error("write failed") else "test:$it" }, { it.removePrefix("test:") })
        val original = SpeechConfig(tts = TtsConfig(TtsProvider.FISH_AUDIO, apiKey = "fake", voiceId = "original"))
        val writer = store()
        writer.save(original)
        writer.saveFishFavorites(mapOf("a" to "A", "b" to "B"))
        val reader = store()
        val loaded = reader.load()
        assertEquals(original.copy(fishFavorites = mapOf("a" to "A", "b" to "B")), loaded)
        val switched = loaded.selectTtsProvider(TtsProvider.SYSTEM)
        reader.save(switched)
        reader.saveFishFavorites(mapOf("a" to "renamed"))
        val updated = switched.copy(fishFavorites = mapOf("a" to "renamed"))
        assertEquals(updated, store().load())
        assertEquals(original.tts, updated.selectTtsProvider(TtsProvider.FISH_AUDIO).tts)
        fail = true
        val failure = runCatching { reader.saveFishFavorites(emptyMap()) }.exceptionOrNull()
        assertEquals(SpeechError.STORAGE, (failure as SpeechException).error)
        assertEquals(updated, reader.config.value)
        assertEquals(updated, store().load())
        reader.clear()
        assertTrue(store().load().fishFavorites.isEmpty())
    }

    @Test fun writesOnlyCiphertextAndCanReloadAndClear() = runBlocking {
        val file = File(temporary.root, "config")
        // Fake envelope for the boundary test. Android Keystore is exercised on device.
        fun store() = SpeechStore.forTest(file,
            { "test:" + Base64.getEncoder().encodeToString(it.encodeToByteArray()) },
            { Base64.getDecoder().decode(it.removePrefix("test:")).decodeToString() },
        )
        val config = SpeechConfig(
            asr = AsrConfig(AsrProvider.DEEPSEEK, apiKey = "synthetic-asr-key"),
            tts = TtsConfig(TtsProvider.FISH_AUDIO, apiKey = "synthetic-tts-key", voiceId = "voice-id"),
            autoSpeak = true,
        )
        val writer = store()
        writer.save(config)
        assertEquals(config, writer.config.value)
        val stored = file.readText()
        assertTrue(stored.startsWith("test:"))
        assertFalse(stored.contains("synthetic"))
        assertFalse(config.toString().contains("synthetic"))
        assertFalse(config.asr.toString().contains("synthetic"))
        assertFalse(config.tts.toString().contains("synthetic"))
        val reader = store()
        assertEquals(config, reader.load())
        val multi = config
            .selectAsrProvider(AsrProvider.OPENAI)
            .updateAsr(AsrProvider.OPENAI) { it.copy(apiKey = "synthetic-oai-asr", model = "whisper-1") }
            .selectTtsProvider(TtsProvider.OPENAI)
            .updateTts(TtsProvider.OPENAI) { it.copy(apiKey = "synthetic-oai-tts", voiceId = "alloy") }
        writer.save(multi)
        val reloaded = store().load()
        assertEquals("synthetic-asr-key", reloaded.selectAsrProvider(AsrProvider.DEEPSEEK).asr.apiKey)
        assertEquals("synthetic-oai-asr", reloaded.asr.apiKey)
        assertTrue(reloaded.tts.canGenerateVoice)
        val savedFish = reloaded.selectTtsProvider(TtsProvider.FISH_AUDIO).tts
        assertEquals("synthetic-tts-key", savedFish.apiKey)
        assertTrue(savedFish.canGenerateVoice)
        assertTrue(savedFish.canChangeInstructions)
        assertTrue(savedFish.canChangeVoice)
        assertFalse(reloaded.toString().contains("synthetic"))
        reader.clear()
        assertEquals(SpeechConfig(), reader.config.value)
        assertFalse(file.exists())
        assertEquals(SpeechConfig(), store().load())
    }
}
