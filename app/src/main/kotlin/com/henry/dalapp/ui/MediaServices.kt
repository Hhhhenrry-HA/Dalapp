package com.henry.dalapp.ui

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.storage.AttachmentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

private val TEXT_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "log",
    "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp", "cs", "go", "rs",
    "rb", "php", "swift", "sh", "bat", "ps1", "sql", "html", "css", "gradle", "properties",
)

/** 把系统选择器返回的 content:// 复制进应用自有附件目录，消息只引用自有副本。 */
class AttachmentImporter(
    private val resolver: ContentResolver,
    private val store: AttachmentStore,
) {
    suspend fun import(uri: Uri): MessageAttachment = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(uri) ?: "attachment"
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val kind = when {
            mime.startsWith("image/") -> AttachmentKind.IMAGE
            mime.startsWith("text/") || ext in TEXT_EXTENSIONS -> AttachmentKind.TEXT_DOCUMENT
            else -> AttachmentKind.BINARY
        }
        val safeExt = ext.filter { it.isLetterOrDigit() }.take(10)
        val target = File(store.root, "att_${UUID.randomUUID().toString().take(12)}${if (safeExt.isNotEmpty()) ".$safeExt" else ""}")
        val input = resolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
        var copied = 0L
        input.use { ins ->
            target.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    copied += n
                    if (copied > MessageAttachment.MAX_BYTES) {
                        out.close()
                        target.delete()
                        throw IllegalArgumentException("文件超过 ${MessageAttachment.MAX_BYTES / 1024 / 1024} MB，无法作为附件发送")
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        MessageAttachment(
            name = displayName,
            mimeType = mime,
            localPath = target.absolutePath,
            kind = kind,
            sizeBytes = copied,
        )
    }

    /** 未发送就移除的附件立即删除副本；已发送附件随消息保留。 */
    suspend fun discard(attachment: MessageAttachment) = withContext(Dispatchers.IO) {
        store.resolveOwned(attachment.localPath)?.delete()
        Unit
    }

    private fun queryDisplayName(uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
}

/** 系统 TextToSpeech 朗读；同一时间只朗读一条消息。 */
class SpeechOutput(context: Context) {
    private val _speakingId = MutableStateFlow<String?>(null)
    val speakingId: StateFlow<String?> = _speakingId.asStateFlow()

    private var ready = false
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
    }

    init {
        tts.setOnUtteranceProgressListener(
            object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    _speakingId.compareAndSet(utteranceId, null)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    _speakingId.compareAndSet(utteranceId, null)
                }
            },
        )
    }

    /** 返回 false 表示系统没有可用的 TTS 引擎。 */
    fun speak(messageId: String, text: String, rate: Float): Boolean {
        if (!ready) return false
        tts.stop()
        tts.setSpeechRate(rate)
        val plain = stripMarkdownForSpeech(text)
        // 系统单次朗读有长度上限，按段落拆分排队
        val chunks = plain.chunked(TextToSpeech.getMaxSpeechInputLength() - 1)
        _speakingId.value = messageId
        chunks.forEachIndexed { i, chunk ->
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val id = if (i == chunks.lastIndex) messageId else "$messageId#$i"
            tts.speak(chunk, mode, null, id)
        }
        return true
    }

    fun stop() {
        tts.stop()
        _speakingId.value = null
    }

    private fun stripMarkdownForSpeech(md: String): String = md
        .replace(Regex("```[\\s\\S]*?```"), "（代码块略）")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+"), "")
        .replace(Regex("[*_~]{1,3}"), "")
        .trim()
}
