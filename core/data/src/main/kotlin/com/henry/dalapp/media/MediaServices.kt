package com.henry.dalapp.media

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.attachmentKind
import com.henry.dalapp.speech.SystemSpeechPlayback
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.GROUP_DRAFT_FILE_PREFIX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.Locale

/** 把系统选择器返回的 content:// 复制进应用自有附件目录，消息只引用自有副本。 */
class AttachmentImporter(
    private val resolver: ContentResolver,
    private val store: AttachmentStore,
) {
    suspend fun import(uri: Uri): MessageAttachment = import(uri, "att_")

    /** Incomplete phone and group selections are reclaimed at storage startup, never by age. */
    suspend fun importDraft(uri: Uri): MessageAttachment = import(uri, GROUP_DRAFT_FILE_PREFIX)

    private suspend fun import(uri: Uri, prefix: String): MessageAttachment {
        var target: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val displayName = queryDisplayName(uri) ?: "attachment"
                val mime = resolver.getType(uri) ?: "application/octet-stream"
                val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val safeExt = ext.filter { it.isLetterOrDigit() }.take(10)
                val suffix = if (safeExt.isNotEmpty()) ".$safeExt" else ""
                val input = resolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
                var copied = 0L
                input.use { ins ->
                    val file = File.createTempFile(prefix, suffix, store.root).also { target = it }
                    file.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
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
                MessageAttachment(name = displayName, mimeType = mime, localPath = checkNotNull(target).absolutePath,
                    kind = attachmentKind(displayName, mime), sizeBytes = copied)
            }
        } catch (failure: Throwable) {
            // withContext can discard the result after the copy succeeded but before the caller resumed.
            withContext(NonCancellable + Dispatchers.IO) {
                try { target?.let { Files.deleteIfExists(it.toPath()) } }
                catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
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

/** 系统 TextToSpeech 朗读；同一时间只朗读一条消息，控制操作在主线程执行。 */
class SpeechOutput(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var ready = false
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
    }
    private val playback = SystemSpeechPlayback { tts.stop() }
    val speakingId: StateFlow<String?> = playback.speakingId

    init {
        tts.setOnUtteranceProgressListener(
            object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    main.post { playback.complete(utteranceId) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    main.post { playback.fail(utteranceId) }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    main.post { playback.fail(utteranceId) }
                }
            },
        )
    }

    /** 返回 false 表示系统朗读未能开始。 */
    fun speak(messageId: String, text: String, rate: Float): Boolean {
        if (!ready) return false
        return playback.speak(messageId, stripMarkdownForSpeech(text), TextToSpeech.getMaxSpeechInputLength() - 1) { chunk, id, first ->
            val mode = if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            (!first || tts.setSpeechRate(rate) == TextToSpeech.SUCCESS) &&
                tts.speak(chunk, mode, null, id) == TextToSpeech.SUCCESS
        }
    }

    fun stop() = playback.stop()

    private fun stripMarkdownForSpeech(md: String): String = md
        .replace(Regex("```[\\s\\S]*?```"), "（代码块略）")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+"), "")
        .replace(Regex("[*_~]{1,3}"), "")
        .trim()
}
