package eu.kanade.tachiyomi.source.ecosystem

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class KotatsuBrowserActions(
    private val context: Context,
    private val cookieJar: eu.kanade.tachiyomi.network.AndroidCookieJar,
    private val userAgent: String,
) : SourceRepositoryBrowserActions {

    companion object {
        private const val JS_INTERCEPTION_BRIDGE = "KotatsuInterceptionBridge"
        private const val SYNTHETIC_INTERCEPT_HOST = "kotatsu-intercept.local"
        private const val SYNTHETIC_INTERCEPT_HTTP_HOST = "kotatsu.intercept"

        private fun injectFilterScript(view: WebView, filterScript: String?) {
            if (!filterScript.isNullOrBlank()) {
                view.evaluateJavascript(filterScript, null)
            }
        }

        private fun injectResponseCaptureScript(view: WebView) {
            view.evaluateJavascript(RESPONSE_CAPTURE_SCRIPT, null)
        }

        private fun isSyntheticInterceptUrl(requestUrl: String): Boolean {
            val uri = Uri.parse(requestUrl)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            return scheme == "kotatsu-intercept" ||
                ((scheme == "http" || scheme == "https") && host == SYNTHETIC_INTERCEPT_HTTP_HOST) ||
                host == SYNTHETIC_INTERCEPT_HOST
        }

        private fun captureSyntheticResult(requestUrl: String): Pair<String, String>? {
            val uri = Uri.parse(requestUrl)
            val fragmentParameters = uri.fragment
                ?.trimStart('?', '#')
                ?.let(::parseParameters)
                .orEmpty()

            fun parameter(name: String): String? {
                return uri.getQueryParameter(name) ?: fragmentParameters[name]
            }

            val body = parameter("data64")?.let(::decodeBase64Url)
                ?: parameter("data")?.let(::decodePercent)
                ?: parameter("msg")?.let(::decodePercent)
                ?: return null
            return requestUrl to flattenGraphQlResponse(body)
        }

        private fun parseParameters(parameters: String): Map<String, String> {
            if (parameters.isBlank()) return emptyMap()
            return parameters.split('&').mapNotNull { parameter ->
                val separator = parameter.indexOf('=')
                val key = if (separator >= 0) parameter.substring(0, separator) else parameter
                val value = if (separator >= 0) parameter.substring(separator + 1) else ""
                val decodedKey = decodePercent(key) ?: return@mapNotNull null
                val decodedValue = decodePercent(value) ?: return@mapNotNull null
                decodedKey to decodedValue
            }.toMap()
        }

        private fun decodePercent(value: String): String? {
            return try {
                URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun decodeBase64Url(value: String): String? {
            val decodedPercent = decodePercent(value) ?: value
            val padded = decodedPercent.replace('-', '+').replace('_', '/').let {
                it + "=".repeat((4 - it.length % 4) % 4)
            }
            return try {
                String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun flattenGraphQlResponse(body: String): String {
            return try {
                val json = JSONObject(body)
                val data = json.optJSONObject("data") ?: return body
                if (!data.has("chapterPages")) return body
                json.put("chapterPages", data.get("chapterPages"))
                json.remove("data")
                json.toString()
            } catch (_: Exception) {
                body
            }
        }

        private val RESPONSE_CAPTURE_SCRIPT = """
            (function() {
                if (!window.${JS_INTERCEPTION_BRIDGE}) return;

                function report(url, method, body) {
                    if (!url) return;
                    window.${JS_INTERCEPTION_BRIDGE}.capture(JSON.stringify({
                        url: String(url),
                        method: method || 'GET',
                        body: body == null ? '' : String(body)
                    }));
                }

                if (!window.__kotatsuResponseCaptureInstalled) {
                    window.__kotatsuResponseCaptureInstalled = true;

                    var originalFetch = window.fetch;
                    if (typeof originalFetch === 'function') {
                        window.fetch = function(input, init) {
                            var url = typeof input === 'string' ? input : (input && input.url);
                            var method = init && init.method ? init.method : 'GET';
                            return originalFetch.apply(this, arguments).then(function(response) {
                                var cloned = response.clone();
                                cloned.text().then(function(text) {
                                    report(url || response.url, method, text);
                                }).catch(function() {});
                                return response;
                            });
                        };
                    }

                    var originalOpen = XMLHttpRequest.prototype.open;
                    var originalSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        this.__kotatsuMethod = method || 'GET';
                        this.__kotatsuUrl = String(url);
                        return originalOpen.apply(this, arguments);
                    };
                    XMLHttpRequest.prototype.send = function() {
                        var xhr = this;
                        xhr.addEventListener('load', function() {
                            report(xhr.__kotatsuUrl, xhr.__kotatsuMethod, xhr.responseText);
                        });
                        return originalSend.apply(xhr, arguments);
                    };
                }
            })();
        """.trimIndent()
    }

    override fun requestBrowserAction(url: String) {
        context.startActivity(
            WebViewActivity.newIntent(context, url).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun requestCloudflareVerification(url: String) {
        context.startActivity(
            WebViewActivity.newIntent(context, url).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override suspend fun captureWebViewUrls(
        url: String,
        urlPattern: Regex,
        timeoutMs: Long,
    ): List<String> {
        if (timeoutMs <= 0) return emptyList()
        return try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.Main) {
                    captureOnMainThread(url, urlPattern)
                }
            }.orEmpty()
        } catch (_: CancellationException) {
            emptyList()
        } catch (_: TimeoutCancellationException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    override suspend fun interceptWebViewRequests(
        url: String,
        urlPattern: String,
        timeoutMs: Long,
    ): List<InterceptedRequest> {
        val config = InterceptionConfig(
            timeoutMs = timeoutMs,
            maxRequests = Int.MAX_VALUE,
            urlPattern = urlPattern.toRegex(),
            filterScript = "",
            pageScript = "",
        )
        return interceptWebViewRequests(url, config)
    }

    override suspend fun interceptWebViewRequests(
        url: String,
        config: InterceptionConfig,
    ): List<InterceptedRequest> {
        if (config.timeoutMs <= 0) return emptyList()
        return try {
            withTimeoutOrNull(config.timeoutMs) {
                withContext(Dispatchers.Main) {
                    interceptOnMainThread(url, config)
                }
            }.orEmpty()
        } catch (_: CancellationException) {
            emptyList()
        } catch (_: TimeoutCancellationException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    private suspend fun captureOnMainThread(url: String, urlPattern: Regex): List<String> {
        var webView: WebView? = null
        val captured = mutableListOf<String>()
        val syntheticCaptured = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        return try {
            suspendCancellableCoroutine { continuation ->
                val view = WebView(context.applicationContext)
                webView = view
                prepare(view, url)

                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val requestUrl = request.url.toString()
                        if (isSyntheticInterceptUrl(requestUrl)) {
                            if (syntheticCaptured.compareAndSet(false, true)) {
                                captured += requestUrl
                                if (continuation.isActive) continuation.resume(captured.toList())
                                view.stopLoading()
                            }
                            return true
                        }
                        if (urlPattern.containsMatchIn(requestUrl) && captured.none { it == requestUrl }) {
                            captured += requestUrl
                            if (continuation.isActive) continuation.resume(captured.toList())
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): android.webkit.WebResourceResponse? {
                        val requestUrl = request.url.toString()
                        if (isSyntheticInterceptUrl(requestUrl)) {
                            if (syntheticCaptured.compareAndSet(false, true)) {
                                captured += requestUrl
                                if (continuation.isActive) continuation.resume(captured.toList())
                                view.stopLoading()
                            }
                            val responseBody = captureSyntheticResult(requestUrl)?.second.orEmpty()
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                ByteArrayInputStream(responseBody.toByteArray(StandardCharsets.UTF_8)),
                            )
                        }
                        if (urlPattern.containsMatchIn(requestUrl) && captured.none { it == requestUrl }) {
                            captured += requestUrl
                            if (continuation.isActive) continuation.resume(captured.toList())
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }

                continuation.invokeOnCancellation {
                    handler.post {
                        view.stopLoading()
                    }
                }
                view.loadUrl(url)
            }
        } finally {
            destroy(webView)
        }
    }

    private suspend fun interceptOnMainThread(
        url: String,
        config: InterceptionConfig,
    ): List<InterceptedRequest> {
        var webView: WebView? = null
        val intercepted = mutableListOf<InterceptedRequest>()
        val syntheticCaptured = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        return try {
            suspendCancellableCoroutine { continuation ->
                val view = WebView(context.applicationContext)
                webView = view
                prepare(view, url)

                fun finishIfReady() {
                    if (continuation.isActive && intercepted.size >= config.maxRequests) {
                        continuation.resume(interruptedSnapshot(intercepted))
                    }
                }

                fun capture(
                    requestUrl: String,
                    method: String,
                    headers: Map<String, String>,
                    body: String?,
                    force: Boolean = false,
                ) {
                    if ((force || config.urlPattern?.containsMatchIn(requestUrl) == true) &&
                        intercepted.size < config.maxRequests
                    ) {
                        intercepted += InterceptedRequest(
                            url = requestUrl,
                            method = method,
                            headers = headers,
                            timestamp = System.currentTimeMillis(),
                            body = body?.let(::flattenGraphQlResponse),
                        )
                        finishIfReady()
                    }
                }

                view.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun capture(payload: String) {
                            handler.post {
                                try {
                                    val json = JSONObject(payload)
                                    capture(
                                        requestUrl = json.optString("url"),
                                        method = json.optString("method", "GET"),
                                        headers = emptyMap(),
                                        body = json.optString("body").takeIf { it.isNotEmpty() },
                                    )
                                } catch (_: Exception) {
                                    // Invalid bridge payloads do not affect page interception.
                                }
                            }
                        }
                    },
                    JS_INTERCEPTION_BRIDGE,
                )

                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, loadedUrl: String?, favicon: android.graphics.Bitmap?) {
                        injectFilterScript(view, config.filterScript)
                        injectResponseCaptureScript(view)
                    }

                    override fun onPageFinished(view: WebView, loadedUrl: String?) {
                        injectFilterScript(view, config.filterScript)
                        injectResponseCaptureScript(view)
                        config.pageScript?.takeIf { it.isNotBlank() }?.let { pageScript ->
                            view.evaluateJavascript(pageScript, null)
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val requestUrl = request.url.toString()
                        if (isSyntheticInterceptUrl(requestUrl)) {
                            if (syntheticCaptured.compareAndSet(false, true)) {
                                captureSyntheticResult(requestUrl)?.let { result ->
                                    capture(result.first, "GET", emptyMap(), result.second, force = true)
                                }
                                view.stopLoading()
                            }
                            return true
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val requestUrl = request.url.toString()
                        if (isSyntheticInterceptUrl(requestUrl)) {
                            val syntheticResult = captureSyntheticResult(requestUrl)
                            if (syntheticCaptured.compareAndSet(false, true)) {
                                syntheticResult?.let { result ->
                                    capture(result.first, "GET", emptyMap(), result.second, force = true)
                                }
                                view.stopLoading()
                            }
                            val responseBody = syntheticResult?.second.orEmpty()
                            val bytes = responseBody.toByteArray(StandardCharsets.UTF_8)
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                ByteArrayInputStream(bytes),
                            )
                        }
                        capture(requestUrl, request.method, request.requestHeaders.orEmpty(), null)
                        return super.shouldInterceptRequest(view, request)
                    }
                }

                continuation.invokeOnCancellation {
                    handler.post {
                        view.stopLoading()
                    }
                }
                view.loadUrl(url)
            }
        } finally {
            destroy(webView)
        }
    }

    private fun prepare(webView: WebView, url: String) {
        val cookieManager = CookieManager.getInstance().apply {
            setAcceptCookie(true)
            url.toHttpUrlOrNull()?.let { httpUrl ->
                cookieJar.get(httpUrl).forEach { cookie ->
                    setCookie(httpUrl.toString(), cookie.toString())
                }
            }
            flush()
        }
        webView.setDefaultSettings()
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        webView.setUserAgent(userAgent)
    }

    private fun destroy(webView: WebView?) {
        webView?.apply {
            stopLoading()
            clearHistory()
            removeAllViews()
            destroy()
        }
        CookieManager.getInstance().flush()
    }

    private fun interruptedSnapshot(requests: List<InterceptedRequest>): List<InterceptedRequest> = requests.toList()
}
