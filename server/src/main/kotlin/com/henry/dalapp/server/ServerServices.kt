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

    fun tools(config: ServerConfig, owner: String, run: HostRun, store: ServerStore,
              references: List<MessageAttachment>): List<AgentTool> = buildList {
        fun grant(kind: HostServiceKind) = config.services[kind.wireId]?.item
        if (grant(HostServiceKind.WEB)?.web == true) addAll(pages.createTools { WebSearchConfig() })
        grant(HostServiceKind.SEARCH)?.search?.let { search ->
            addAll(searches.createTools(allowPages = false) { search })
        }
        // Private group work and handoffs have no attachment delivery surface.
        if (run.journal.isNotEmpty() && run.taskId.isEmpty()) return@buildList
        grant(HostServiceKind.SPEECH)?.speech?.takeIf { it.canGenerateVoice }?.let { speech ->
            add(SpeechTool(speech, { speech }) { name, mime, bytes, text ->
                store.saveGeneratedMedia(owner, run.id, name, mime, bytes, text)
            })
        }
        grant(HostServiceKind.IMAGE)?.image?.let { image ->
            val client = ImageGenClient(httpClient = images, downloadClient = publicHttp,
                saveImage = { name, mime, bytes -> store.saveGeneratedMedia(owner, run.id, name, mime, bytes) })
            add(client.createTool({ image }) {
                references.map { it.withMediaSource(store, owner) }
            })
        }
    }
}

private fun MessageAttachment.withMediaSource(store: ServerStore, owner: String) =
    copy(imageSource = { store.readGeneratedMedia(owner, this) })

/** Supply the bytes only when a vision adapter actually includes the image in its request budget. */
internal fun LlmAdapter.withGeneratedImages(store: ServerStore, owner: String): LlmAdapter = object : LlmAdapter by this {
    override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
        val projected = if (!request.preset.supportsVision) request else request.copy(messages = request.messages.map { message ->
            if (message.attachments.isEmpty()) message else message.copy(attachments = message.attachments.map {
                if (it.kind == AttachmentKind.IMAGE) it.withMediaSource(store, owner) else it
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
