package com.henry.dalapp.mobile

import com.henry.dalapp.R
import com.henry.dalapp.contract.MAX_INPUT_BYTES
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAttachmentInput
import com.henry.dalapp.contract.resident.WireCode
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A provider may omit or misreport its size. Probe one byte past the limit,
 * never write that byte, and leave ownership of both streams to the caller. */
internal suspend fun InputStream.copyOwnerInput(output: OutputStream) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    var remaining = MAX_INPUT_BYTES
    while (true) {
        context.ensureActive()
        val count = read(buffer, 0, minOf(buffer.size, remaining + 1))
        context.ensureActive()
        if (count < 0) return
        if (count == 0) throw IOException()
        if (count > remaining) throw HomeFailure(WireCode.Budget)
        output.write(buffer, 0, count)
        remaining -= count
    }
}

private class InvalidAttachmentMetadata(cause: Exception) : IOException(cause)

internal fun PhoneHome.prepareAttachment(label: String?, type: String?): WireAttachmentInput = try {
    WireAttachmentInput.read(command(Command.PrepareAttachment(label, type)))
} catch (e: Exception) {
    if (e.bindingCode() == WireCode.Invalid.wireName) throw InvalidAttachmentMetadata(e)
    throw e
}

internal fun Exception.attachmentIssue(fallback: Int) = if (this is InvalidAttachmentMetadata) {
    R.string.integration_incoming_metadata
} else when (bindingCode()) {
    WireCode.Budget.wireName -> R.string.owner_input_too_large
    WireCode.Denied.wireName -> R.string.integration_incoming_sensitive
    else -> fallback
}
