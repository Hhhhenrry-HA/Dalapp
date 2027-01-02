package com.henry.dalapp.mobile

import com.henry.dalapp.R
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAttachment
import com.henry.dalapp.contract.resident.WireDraft
import com.henry.dalapp.session.UiMessages
import java.io.ByteArrayOutputStream
import com.henry.dalapp.contract.resident.WireAttachmentInput
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class DocumentJourneyTest : OriginalScreenJourney() {
    private fun docx(text: String): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            fun part(path: String, xml: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(xml.encodeToByteArray())
                zip.closeEntry()
            }
            part("_rels/.rels", """<Relationships><Relationship Id="main" Type="pkg/officeDocument" Target="word/document.xml"/></Relationships>""")
            part("[Content_Types].xml", """<Types><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""")
            part("word/document.xml", """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:body></w:document>""")
        }
    }.toByteArray()

    // The owner's preview and one requested page share the same immutable
    // source. Sending or reopening must not upload the remaining private pages.
    @Test fun originalConversationReadsOnlyRequestedTextAndReopensTheDocument() {
        val title = "西门仓库三月记录"
        val firstPage = title.padEnd(1365, '明')
        val hidden = "后页的个人收款地址"
        val raw = docx(firstPage + hidden)
        val (who, key) = home(true).use { h ->
            val input = WireAttachmentInput.read(h.command(Command.PrepareAttachment("记录.docx")))
            val key = input.id
            val resident = AndroidResident { h }
            val id = runBlocking {
                val models = AssistantModels(resident, UiMessages())
                val id = models.create("文档核对员")
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid",
                    apiKey = "sample", models = listOf(ProviderModel(modelId = "reader", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            h.incoming(key).writeBytes(raw)
            val file = WireAttachment.read(h.command(Command.InspectAttachment(input)))
            h.command(Command.Draft(id, WireDraft("请只核对开头", listOf(file))))
            respond = { upload ->
                check(hidden !in upload.body)
                val body = Json.parseToJsonElement(upload.body).jsonObject
                val last = body.getValue("messages").jsonArray.last().jsonObject
                if (last.string("role") == "user") {
                    check(title !in upload.body)
                    tool("read_turn_attachment", buildJsonObject { put("id", key); put("encoding", "document") })
                } else {
                    val part = Json.parseToJsonElement(last.string("content")).jsonObject
                    check(part.string("data") == firstPage && !part.flag("eof"))
                    frame(buildJsonObject { put("content", "已核对文档开头") }, "stop")
                }
            }
            screen(resident) {
                button("文档核对员")
                icon(getString(R.string.composer_send))
                await { has("已核对文档开头") }
            }
            id to key
        }
        val sent = calls.size
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button("文档核对员")
                button(getString(R.string.document_read_text))
                await { has(title) && has(hidden) }
            }
            assertEquals(key, runBlocking { resident.chat.page(who).turns.single().lines.first().attachments.single().id })
            assertEquals(sent, calls.size)
        }
    }
}
