package com.henry.dalapp.feature.chat

import android.content.Context
import androidx.javascriptengine.EvaluationResultSizeLimitExceededException
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptException
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.WorkspaceTransform
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resumeWithException

private const val CODE_BYTES = 64 * 1024
private const val TIMEOUT_MS = 15_000L
private const val HEAP_BYTES = 64L * 1024 * 1024

/** The sandbox has no file handles or Android bridge. WorkspaceTransform owns all file access. */
internal class PhoneJavaScriptTool(context: Context, private val files: WorkspaceTransform) : AgentTool {
    private val application = context.applicationContext
    override val definition = ToolDefinition("run_javascript", """
        Run a synchronous JavaScript function on this phone for calculations or text processing. Each call has a fresh offline sandbox with no DOM, Node.js or filesystem access. It needs a compatible system WebView and has a ${TIMEOUT_MS / 1000}-second limit.
        Returns ok, workspace and either text or the new file's path and sizeBytes. A write may include a warning. Failures return ok=false and error.
    """.trimIndent(), buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", JsonArray(listOf(JsonPrimitive("code"))))
        putJsonObject("properties") {
            putJsonObject("code") {
                put("type", "string")
                put("description", "Function body, up to $CODE_BYTES UTF-8 bytes. Explicitly return a string; use JSON.stringify for structured results.")
            }
            putJsonObject("input") {
                put("type", "string")
                put("description", "Relative phone workspace path to one UTF-8 file up to ${WorkspaceTransform.MAX_FILE_BYTES} bytes. The function receives its text as input, or null if omitted.")
            }
            putJsonObject("output") {
                put("type", "string")
                put("description", "New relative phone workspace path for up to ${WorkspaceTransform.MAX_FILE_BYTES} UTF-8 bytes. Omit to return text up to ${WorkspaceTransform.MAX_INLINE_BYTES} bytes; larger inline results fail rather than truncate.")
            }
        }
    }, readOnly = false)

    override fun workspaceFor(arguments: JsonObject) = ToolWorkspace(LOCAL_WORKSPACE_ID, EnvironmentKind.LOCAL_WORKSPACE.labelZh)
    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        val request = phoneScriptRequest(arguments) ?: return PreparedTool(ToolExecutionResult(
            ToolOutcomeStatus.FAILED, """{"ok":false,"error":"invalid_javascript_arguments"}""",
        ))
        val preview = JsonObject(arguments + workspaceFor(arguments).receiptFields())
        return PreparedTool(preview) {
            withContext(Dispatchers.IO) {
                files.transform(request.input, request.output) { text ->
                    runInSandbox(application, request.source(text))
                }
            }
        }
    }
}

internal data class PhoneScriptRequest(val code: String, val input: String?, val output: String?) {
    // Pass both strings as literals. Neither a closing brace in the script nor file content can
    // alter the wrapper. The engine otherwise maps a missing or non-string result to empty text.
    fun source(text: String?): String = """
        (() => {
            const run = Function("input", ${JsonPrimitive(code)});
            const result = run(${JsonPrimitive(text)});
            if (typeof result !== "string") throw new TypeError("Expected a string return value.");
            return result;
        })()
    """.trimIndent()
}

internal fun phoneScriptRequest(arguments: JsonObject): PhoneScriptRequest? {
    if (arguments.any { (key, value) -> key !in setOf("code", "input", "output") || value !is JsonPrimitive || !value.isString }) return null
    val code = arguments["code"]?.jsonPrimitive?.content ?: return null
    if (code.isBlank() || code.length > CODE_BYTES || !WorkspacePath.isUtf8(code) || code.encodeToByteArray().size > CODE_BYTES) return null
    val input = arguments["input"]?.jsonPrimitive?.content
    val output = arguments["output"]?.jsonPrimitive?.content
    if (listOfNotNull(input, output).any { WorkspacePath.deliverySegments(it) == null }) return null
    if (output != null && input == output) return null
    return PhoneScriptRequest(code, input, output)
}

// AndroidX 1.1 permits only one connected sandbox per application. Close the entire process on
// every outcome, including timeout, so even queued JS cannot outlive the computation.
private val sandboxLock = Mutex()
private suspend fun runInSandbox(context: Context, source: String): String = withTimeoutOrNull(TIMEOUT_MS) {
    sandboxLock.withLock {
        check(JavaScriptSandbox.isSupported()) { "This phone's WebView does not provide a JavaScript sandbox." }
        JavaScriptSandbox.createConnectedInstanceAsync(context).awaitResult { it.close() }.use { sandbox ->
            check(sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE) &&
                sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
                "This phone's WebView lacks the required JavaScript heap or data limits."
            }
            val parameters = IsolateStartupParameters().apply {
                setMaxHeapSizeBytes(HEAP_BYTES)
                setMaxEvaluationReturnSizeBytes(WorkspaceTransform.MAX_FILE_BYTES)
            }
            sandbox.createIsolate(parameters).use { isolate ->
                try {
                    isolate.evaluateJavaScriptAsync(source).awaitResult()
                } catch (_: EvaluationResultSizeLimitExceededException) {
                    error("JavaScript result exceeds ${WorkspaceTransform.MAX_FILE_BYTES} bytes.")
                } catch (failure: JavaScriptException) {
                    error("${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(2048)}")
                }
            }
        }
    }
} ?: error("JavaScript execution timed out.")

// Cancelling an in-flight bind can lose the only reference to the eventual connection. Let the
// callback own it until the suspended caller takes it, even if cancellation wins the handoff.
private val directExecutor = Executor { it.run() }
internal suspend fun <T> ListenableFuture<T>.awaitResult(onLost: (T) -> Unit = {}): T =
    suspendCancellableCoroutine { continuation ->
        addListener({
            val value = try {
                get()
            } catch (failure: Exception) {
                continuation.resumeWithException(if (failure is ExecutionException) failure.cause ?: failure else failure)
                return@addListener
            }
            continuation.resume(value) { _, lost, _ -> onLost(lost) }
        }, directExecutor)
    }
