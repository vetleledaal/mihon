package eu.kanade.tachiyomi.util.system

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.network.AndroidCookieJar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class WebViewJsEvaluator(
    private val context: Context,
    private val cookieJar: AndroidCookieJar,
) {
    suspend fun evaluate(
        baseUrl: String?,
        script: String,
        userAgent: String,
        timeoutMs: Long,
    ): String? {
        if (timeoutMs <= 0) return null

        return try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.Main) {
                    evaluateOnMainThread(baseUrl, script, userAgent)
                }
            }
        } catch (_: CancellationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private suspend fun evaluateOnMainThread(
        baseUrl: String?,
        script: String,
        userAgent: String,
    ): String? {
        val applicationContext = context.applicationContext
        if (!WebViewUtil.supportsWebView(applicationContext)) return null

        var webView: WebView? = null
        val handler = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)

        return try {
            suspendCancellableCoroutine { continuation ->
                val webViewInstance = WebView(applicationContext)
                webView = webViewInstance
                val executionScope = CoroutineScope(continuation.context + SupervisorJob())

                val cookieManager = CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    baseUrl?.toHttpUrlOrNull()?.let { url ->
                        cookieJar.get(url).forEach { cookie ->
                            setCookie(url.toString(), cookie.toString())
                        }
                    }
                    flush()
                }

                webViewInstance.setDefaultSettings()
                cookieManager.setAcceptThirdPartyCookies(webViewInstance, true)
                webViewInstance.setUserAgent(userAgent)

                fun finish(result: String?) {
                    if (completed.compareAndSet(false, true)) {
                        handler.removeCallbacksAndMessages(null)
                        executionScope.cancel()
                        continuation.resume(result)
                    }
                }

                fun pollForResult() {
                    if (completed.get()) return

                    executionScope.launch {
                        val result = evaluateScript(webViewInstance, script)
                        if (result != null) {
                            finish(result)
                        } else {
                            handler.postDelayed(::pollForResult, POLL_INTERVAL_MS)
                        }
                    }
                }

                webViewInstance.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        handler.removeCallbacksAndMessages(null)
                        handler.postDelayed(::pollForResult, DOM_READY_DELAY_MS)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: android.webkit.WebResourceRequest,
                        error: android.webkit.WebResourceError,
                    ) {
                        if (request.isForMainFrame) finish(null)
                    }
                }

                continuation.invokeOnCancellation {
                    executionScope.cancel()
                    handler.post {
                        webViewInstance.stopLoading()
                    }
                }

                val url = baseUrl?.takeIf { it.isNotBlank() } ?: "about:blank"
                handler.postDelayed(::pollForResult, DOM_READY_DELAY_MS)
                webViewInstance.loadUrl(url)
            }
        } finally {
            handler.removeCallbacksAndMessages(null)
            webView?.apply {
                stopLoading()
                clearHistory()
                removeAllViews()
                destroy()
            }
        }
    }

    private suspend fun evaluateScript(webView: WebView, script: String): String? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val promiseScript = "(async () => { const result = await (async () => { $script })(); " +
                    "return result === undefined ? null : result; })()"
                webView.evaluateJavascript(promiseScript) { result ->
                    if (continuation.isActive) {
                        continuation.resume(decodeJavascriptResult(result))
                    }
                }
            }
        }

    private fun decodeJavascriptResult(result: String?): String? {
        if (result.isNullOrBlank() || result == "null") return null
        return try {
            when (val value = org.json.JSONTokener(result).nextValue()) {
                null -> null
                is JSONObject, is JSONArray -> value.toString()
                else -> value.toString()
            }
        } catch (_: Exception) {
            result.trim().trim('"')
        }
    }

    private companion object {
        const val DOM_READY_DELAY_MS = 250L
        const val POLL_INTERVAL_MS = 250L
    }
}
