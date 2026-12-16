package com.henry.dalapp

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import com.henry.dalapp.dsh.DshHttp
import com.henry.dalapp.dsh.DshRemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID

internal class AddonFailure(val messageId: Int) : Exception()
internal data class BundleState(val version: String?, val enabled: Boolean, val removable: Boolean,
    val locked: Boolean, val broken: Boolean, val update: String?, val source: String? = null)
internal enum class AddonAction { INSTALL, ENABLE, DISABLE, REMOVE, UPDATE }

// A single reply port scoped to the current document. No cookie extraction, JS interface,
// model messages or credentials in the catalog downloader. All requests originate in Compose.
internal class AddonRemote(private val view: WebView, private val root: String, val version: String) {
    // The workspace root arrives in the next document. Do not discard a restored draft or attachments.
    fun refreshIdlePage() {
        if (!view.isAttachedToWindow || view.url?.substringBefore('#') != root) return
        view.evaluateJavascript("""(() => {
          if (!window.__DSH_BOOT__ || location.pathname !== '/') return;
          const inputs = document.querySelectorAll('textarea, input, [contenteditable=true]');
          if ([...inputs].some(el => el.value || el.textContent?.trim() || el.files?.length)) return;
          if (document.querySelector('[data-attachment], [data-composer-attachment], [data-message-streaming=true]')) return;
          location.reload();
        })()""", null)
    }

    private suspend fun call(verb: String, args: JsonObject): JsonElement {
        if (!view.isAttachedToWindow || view.url?.substringBefore('#') != root) throw AddonFailure(R.string.addon_login)
        android.util.Log.d("DalappAddons", "Starting $verb")
        val id = UUID.randomUUID().toString()
        val payload = buildJsonObject {
            put("type", "client-request"); put("rpcId", id); put("method", "pluginManager/$verb")
            putJsonObject("payload") { put("args", args) }
        }
        val reply = CompletableDeferred<String>()
        val ports = view.createWebMessageChannel()
        ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) { reply.complete(message.data.orEmpty()) }
        })
        try {
            // Bind only to this document and a one-use random port id. The browser has the
            // HttpOnly remote cookie and applies its ordinary same-origin authentication.
            val script = """(() => {
              if (!window.__DSH_BOOT__ || location.pathname !== '/') return false;
              function receive(e) {
                if (e.data !== '$id' || !e.ports[0]) return;
                removeEventListener('message', receive);
                const port = e.ports[0];
                const send = value => { port.postMessage(value); port.close(); };
                fetch('/api/pluginManager/$verb', {method:'POST', redirect:'error', mode:'same-origin',
                  headers:{'content-type':'application/json'}, body: JSON.stringify($payload)})
                  .then(r => r.ok ? r.text() : String(r.status)).then(send, () => send('0'));
              }
              addEventListener('message', receive);
              setTimeout(() => removeEventListener('message', receive), 5000);
              return true;
            })()"""
            view.evaluateJavascript(script) { ready ->
                if (!reply.isActive) return@evaluateJavascript
                if (ready == "true" && view.url?.substringBefore('#') == root) {
                    view.postWebMessage(WebMessage(id, arrayOf(ports[1])), Uri.parse(root))
                } else reply.complete("401")
            }
            val wait = if (verb == "listBundles") 30_000L else 150_000L
            val text = withTimeoutOrNull(wait) { reply.await() } ?: throw AddonFailure(R.string.addon_timeout)
            android.util.Log.d("DalappAddons", "Reply $verb ${text.length} bytes")
            when (text) {
                "401" -> throw AddonFailure(R.string.addon_login)
                "403" -> throw AddonFailure(R.string.addon_denied)
                "404" -> throw AddonFailure(R.string.addon_missing_endpoint)
                "0" -> throw AddonFailure(R.string.addon_timeout)
            }
            return try { DshHttp.parseRpcResult(text) ?: JsonNull }
            catch (e: DshRemoteException) {
                android.util.Log.w("DalappAddons", "$verb failed: ${e.code}")
                throw AddonFailure(R.string.addon_refused)
            }
        } finally {
            if (!reply.isCompleted) android.util.Log.w("DalappAddons", "Interrupted $verb")
            reply.cancel()
            ports[0].close()
        }
    }

    suspend fun inventory(names: List<String>): Map<String, BundleState> {
        // 0.2.2-rc.5 accepts no options. Filter the common response locally on both versions.
        val args = buildJsonObject {}
        // Plugin activation can reset an idle connection. Only retry the read, never the change.
        val rows = try { call("listBundles", args) } catch (e: AddonFailure) {
            if (e.messageId != R.string.addon_timeout) throw e
            delay(700)
            call("listBundles", args)
        }.jsonArray
        return buildMap {
            for (value in rows) {
                val b = value.jsonObject
                val name = b.getValue("name").jsonPrimitive.content
                if (name !in names || b["installed"]?.jsonPrimitive?.boolean != true) continue
                put(name, BundleState(b["version"]?.jsonPrimitive?.contentOrNull, b.getValue("enabled").jsonPrimitive.boolean,
                    b["removable"]?.jsonPrimitive?.booleanOrNull == true, b["readOnlyReason"] != null,
                    b["error"] != null || b["availability"]?.jsonPrimitive?.content == "missing", b["update"]?.jsonPrimitive?.contentOrNull,
                    b["source"]?.jsonPrimitive?.contentOrNull))
            }
        }
    }

    suspend fun settle(id: String): JsonElement = call("waitForInstall", buildJsonObject { put("requestId", id) })
    suspend fun cancel(id: String) { call("cancelInstall", buildJsonObject { put("requestId", id) }) }

    suspend fun inspect(spec: String) {
        val inspected = call("inspect", buildJsonObject { put("spec", spec) }).jsonObject
        if (inspected["status"]?.jsonPrimitive?.content != "accepted" || inspected["kind"]?.jsonPrimitive?.content != "tarball")
            throw AddonFailure(R.string.addon_refused)
    }

    suspend fun install(p: Addon, spec: String, id: String, enabled: Boolean): JsonElement {
        return call("installBundle", buildJsonObject {
            put("spec", spec)
            putJsonObject("options") {
                put("requestId", id); put("enabled", enabled); put("saveExact", true)
                putJsonObject("expected") { put("name", p.name); put("version", p.version) }
            }
        })
    }

    suspend fun change(p: Addon, action: AddonAction): JsonElement {
        val args = buildJsonObject {
            put("name", p.name)
            when (action) {
                AddonAction.ENABLE, AddonAction.DISABLE -> put("enabled", action == AddonAction.ENABLE)
                AddonAction.UPDATE -> put("version", p.version)
                AddonAction.REMOVE -> Unit
                AddonAction.INSTALL -> error("Requires install source")
            }
        }
        return when (action) {
            AddonAction.UPDATE -> call("updateBundle", args).jsonObject.getValue("result")
            AddonAction.REMOVE -> call("removeBundle", args)
            else -> call("setBundleEnabled", args)
        }
    }
}
