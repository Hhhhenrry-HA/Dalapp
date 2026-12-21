package com.henry.dalapp.media

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.GROUP_DRAFT_FILE_PREFIX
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
    suspend fun import(uri: Uri): MessageAttachment = import(uri, "att_")

    /** A distinct prefix lets storage reclaim interrupted group copies without touching other media. */
    suspend fun importGroupDraft(uri: Uri): MessageAttachment = import(uri, GROUP_DRAFT_FILE_PREFIX)

    private suspend fun import(uri: Uri, prefix: String): MessageAttachment = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(uri) ?: "attachment"
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val kind = when {
            mime.startsWith("image/") -> AttachmentKind.IMAGE
            mime.startsWith("text/") || ext in TEXT_EXTENSIONS -> AttachmentKind.TEXT_DOCUMENT
            else -> AttachmentKind.BINARY
        }
        val safeExt = ext.filter { it.isLetterOrDigit() }.take(10)
        val target = File(store.root, "$prefix${UUID.randomUUID().toString().take(12)}${if (safeExt.isNotEmpty()) ".$safeExt" else ""}")
        val input = resolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
        var copied = 0L
        try {
            input.use { ins ->
                target.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        copied += n
                        require(copied <= MessageAttachment.MAX_BYTES) {
                            "文件超过 ${MessageAttachment.MAX_BYTES / 1024 / 1024} MB，无法作为附件发送"
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            target.delete()
            throw e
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

/**
 * 把消息中的图片附件复制到系统相册（Pictures/Dalapp）。
 * Android 10+ 走 MediaStore 分区存储，无需权限；Android 8–9 需调用方先取得 WRITE_EXTERNAL_STORAGE。
 */
class GallerySaver(
    private val resolver: ContentResolver,
    private val store: AttachmentStore,
) {
    suspend fun save(attachment: MessageAttachment) = withContext(Dispatchers.IO) {
        val source = store.resolveOwned(attachment.localPath) ?: throw IllegalStateException("图片文件已不存在")
        val mime = attachment.mimeType.takeIf { it.startsWith("image/") } ?: "image/png"
        val values = android.content.ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, attachment.name.ifBlank { source.name })
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Dalapp")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("系统相册拒绝写入")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("系统相册拒绝写入")
            out.use { o -> source.inputStream().use { it.copyTo(o) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, android.content.ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        Unit
    }

    companion object {
        /** Android 9 及以下写入相册需要的运行时权限；更高版本为 null。 */
        val legacyPermission: String? =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) android.Manifest.permission.WRITE_EXTERNAL_STORAGE else null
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
