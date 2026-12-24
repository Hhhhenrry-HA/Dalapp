package com.henry.dalapp.speech

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.storage.SecretCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException

/** App-scoped. Call load during initialization before editing the default snapshot. */
class SpeechStore private constructor(
    private val file: AtomicFile,
    private val encrypt: (String) -> String,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(
        AtomicFile(File(context.applicationContext.noBackupFilesDir, "speech-config-v1")),
        SecretCipher::encrypt,
        SecretCipher::decrypt,
    )

    private val mutex = Mutex()
    private val snapshot = MutableStateFlow(SpeechConfig())
    val config = snapshot.asStateFlow()

    suspend fun load(): SpeechConfig = storage {
        val stored = try {
            file.readFully().decodeToString()
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            null
        }
        val value = if (stored == null) SpeechConfig() else {
            val plaintext = decrypt(stored)
            if (plaintext.isBlank() || plaintext == stored) throw SpeechException(SpeechError.STORAGE)
            Json.decodeFromString<SpeechConfig>(plaintext)
        }
        snapshot.value = value
        value
    }

    suspend fun saveFishFavorites(favorites: Map<String, String>) = storage {
        persist(snapshot.value.copy(fishFavorites = favorites))
    }

    suspend fun save(config: SpeechConfig) = storage { persist(config) }

    private fun persist(config: SpeechConfig) {
        val plaintext = Json.encodeToString(SpeechConfig.serializer(), config)
        val encrypted = encrypt(plaintext)
        if (encrypted.isBlank() || encrypted == plaintext) throw SpeechException(SpeechError.STORAGE)
        val stream = file.startWrite()
        try {
            stream.write(encrypted.encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        snapshot.value = config
    }

    suspend fun clear() = storage {
        file.delete()
        if (file.baseFile.exists()) throw SpeechException(SpeechError.STORAGE)
        snapshot.value = SpeechConfig()
    }

    private suspend fun <T> storage(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { speechOperation(SpeechError.STORAGE, block) }
    }

    internal companion object {
        fun forTest(file: File, encrypt: (String) -> String, decrypt: (String) -> String) =
            SpeechStore(AtomicFile(file), encrypt, decrypt)
    }
}
