package com.henry.dalapp.feature.chat.browser

import android.webkit.WebViewClient
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class BrowserNetworkProblem(val text: String, val localStatus: Int) {
    POLICY("Browser access policy blocked the destination or request", 451),
    UNVERIFIABLE_ADDRESS("Browser cannot verify the destination behind a synthetic or reserved DNS address", 451),
    UNSUPPORTED_PROXY("Browser cannot use the selected system proxy in isolated mode", 502),
    REDIRECT("Browser could not safely follow the redirect", 502),
    SIZE_LIMIT("Browser resource exceeds the size limit", 413),
    PARTIAL_RESPONSE("Browser received an unexpected partial response", 502),
    EMPTY_RESPONSE("Browser download returned an empty file", 502),
    DNS("Browser could not resolve the host", 502),
    TIMEOUT("Browser network request timed out", 504),
    TLS("Browser secure connection failed TLS or certificate validation", 502),
    CONNECTION("Browser could not connect or complete the network request", 502),
    HTTP("HTTP", 502),
    CLOSED("Browser page is already closed", 410),
}

/** Receipts expose a fixed, URL-free message, never credentials or the underlying I/O message. */
internal class BrowserNetworkException(
    val problem: BrowserNetworkProblem,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(if (problem == BrowserNetworkProblem.HTTP) "HTTP ${checkNotNull(httpStatus)}" else problem.text, cause)

internal class BrowserDnsPolicyException(val problem: BrowserNetworkProblem) : UnknownHostException(problem.text)

internal fun IOException.browserNetworkFailure(): BrowserNetworkException = when (this) {
    is BrowserNetworkException -> this
    is BrowserDnsPolicyException -> BrowserNetworkException(problem, cause = this)
    is UnknownHostException -> BrowserNetworkException(BrowserNetworkProblem.DNS, cause = this)
    is SocketTimeoutException, is InterruptedIOException -> BrowserNetworkException(BrowserNetworkProblem.TIMEOUT, cause = this)
    is SSLException -> BrowserNetworkException(BrowserNetworkProblem.TLS, cause = this)
    else -> BrowserNetworkException(BrowserNetworkProblem.CONNECTION, cause = this)
}

internal fun webViewNetworkFailure(code: Int) = BrowserNetworkException(when (code) {
    WebViewClient.ERROR_HOST_LOOKUP -> BrowserNetworkProblem.DNS
    WebViewClient.ERROR_TIMEOUT -> BrowserNetworkProblem.TIMEOUT
    WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> BrowserNetworkProblem.TLS
    WebViewClient.ERROR_REDIRECT_LOOP -> BrowserNetworkProblem.REDIRECT
    WebViewClient.ERROR_BAD_URL, WebViewClient.ERROR_UNSUPPORTED_SCHEME -> BrowserNetworkProblem.POLICY
    else -> BrowserNetworkProblem.CONNECTION
})
