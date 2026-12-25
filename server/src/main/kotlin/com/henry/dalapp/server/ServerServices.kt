package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostServiceKind
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.OkHttpClient

/** One shared pool per network policy; webpage snapshots and media ownership belong to a single run. */
internal class ServerServices {
    private val publicHttp = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY).socketFactory(PublicPageSockets)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS).build()
    private val pages = WebToolsClient(publicHttp)
    private val searches = WebToolsClient()
    private val images = OkHttpClient.Builder().connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(360, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).build()

    private fun imageClient(store: ServerStore, owner: String, run: HostRun) =
        ImageGenClient(httpClient = images, downloadClient = publicHttp, novelPortraitRenderer = jvmNovelPortraitRenderer,
            saveImage = { name, mime, bytes -> store.saveGeneratedMedia(owner, run.id, name, mime, bytes) })

    fun expression(config: ServerConfig, assistant: com.henry.dalapp.host.HostAssistant, run: HostRun, store: ServerStore,
                   guests: GuestPortraits? = null): ExpressionServices {
        val owner = assistant.id
        val imageKey = HostServiceKind.IMAGE.wireId
        val speechKey = HostServiceKind.SPEECH.wireId
        fun member(key: String) = com.henry.dalapp.host.HostedId.parse(key)?.takeIf { it.server == config.serverId }
        return chatMedia(config.services[imageKey]?.item?.image, config.services[speechKey]?.item?.speech,
            imageClient(store, owner, run),
            saveVoice = { name, mime, bytes, text -> store.saveGeneratedMedia(owner, run.id, name, mime, bytes, text) },
            current = { draws, speaks ->
                val latest = store.config()
                val profile = store.currentProfile(owner)
                latest.serverId == config.serverId && profile != null && profile.expression == assistant.expression && profile.mode == assistant.mode &&
                    (!draws || latest.services[imageKey] == config.services[imageKey] &&
                        (run.issuer.isEmpty() || store.canReturnHandoffImages(owner, run)) &&
                        (guests as? ServerRunApprovals)?.guestConsentCurrent() != false) &&
                    (!speaks || latest.services[speechKey] == config.services[speechKey])
            },
            portrait = { store.readPortrait(owner, it) },
            guest = { person ->
                val id = member(person.id)?.assistant
                if (id == null) {
                    (guests ?: throw ExpressionProblem(ExpressionProblem.PORTRAIT)).readGuest(person)
                } else {
                    val profile = checkNotNull(store.currentProfile(id))
                    check(person.name == profile.name && id != owner)
                    profile.expression.asGuest(person.name) { store.readPortrait(id, it) }.also {
                        val latest = store.currentProfile(id)
                        check(latest != null && latest.revision == profile.revision && latest.expression == profile.expression)
                    }
                }
            },
        )
    }

    fun tools(config: ServerConfig, owner: String, run: HostRun, store: ServerStore,
              references: (() -> List<MessageAttachment>)?): List<AgentTool> = buildList {
        fun grant(kind: HostServiceKind) = config.services[kind.wireId]?.item
        fun current(kind: HostServiceKind): Boolean {
            val latest = store.config()
            return latest.serverId == config.serverId && latest.services[kind.wireId] == config.services[kind.wireId]
        }
        if (grant(HostServiceKind.WEB)?.web == true) addAll(pages.createTools(WebSearchConfig(),
            pagesCurrent = { current(HostServiceKind.WEB) }))
        grant(HostServiceKind.SEARCH)?.search?.let { search ->
            addAll(searches.createTools(search, allowPages = false,
                currentSearch = { search.takeIf { current(HostServiceKind.SEARCH) } }))
        }
        grant(HostServiceKind.SPEECH)?.speech?.takeIf { it.canGenerateVoice }?.let { speech ->
            add(SpeechTool(speech, { speech }) { name, mime, bytes, text ->
                store.saveGeneratedMedia(owner, run.id, name, mime, bytes, text)
            })
        }
        grant(HostServiceKind.IMAGE)?.image?.takeIf(::canDraw)?.let { image ->
            val client = imageClient(store, owner, run)
            val inputs = references?.let { read ->
                { read().map { it.withMediaSource(store, owner, run.id.takeIf { run.isGroup }.orEmpty()) } }
            }
            add(client.createTool({ image }, conversationImagesProvider = inputs))
        }
    }
}

private fun MessageAttachment.withMediaSource(store: ServerStore, owner: String, groupRunId: String) =
    copy(contentSource = contentSource ?: { store.readGeneratedMedia(owner, this, groupRunId) })

/** Supply bytes when a provider includes an image or text document in its request. */
internal fun LlmAdapter.withGeneratedImages(store: ServerStore, owner: String, groupRunId: String = ""): LlmAdapter = object : LlmAdapter by this {
    override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
        val projected = request.copy(messages = request.messages.map { message ->
            if (message.attachments.isEmpty()) message else message.copy(attachments = message.attachments.map {
                if (it.localPath.isEmpty() && (it.kind == AttachmentKind.IMAGE && request.preset.supportsVision ||
                    it.kind == AttachmentKind.TEXT_DOCUMENT)) it.withMediaSource(store, owner, groupRunId) else it
            })
        })
        return this@withGeneratedImages.streamChat(projected, onDraft)
    }
}

// Verify the resolved destination on the actual socket, including redirects and literal IPs.
internal object PublicPageSockets : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val address = (endpoint as? InetSocketAddress)?.address
            if (address == null || !allowed(address)) throw SocketException("Non-public web destination")
            super.connect(endpoint, timeout)
        }
    }
    override fun createSocket(host: String, port: Int) = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int) = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw SocketException()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw SocketException()

    fun allowed(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        val a = bytes[0].toInt() and 255
        val b = bytes[1].toInt() and 255
        if (bytes.size == 16) return a in 32..63 && !(a == 32 && b == 2) // global unicast except 6to4
        return a in 1..223 && !(a == 100 && b in 64..127) && !(a == 198 && b in 18..19) &&
            !(a == 192 && b == 0 && bytes[2].toInt() == 0) && address.hostAddress != "168.63.129.16"
    }
}
