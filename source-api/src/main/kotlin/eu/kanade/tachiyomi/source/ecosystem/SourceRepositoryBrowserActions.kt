package eu.kanade.tachiyomi.source.ecosystem

import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig

interface SourceRepositoryBrowserActions {
    fun requestBrowserAction(url: String)
    fun requestCloudflareVerification(url: String)

    suspend fun captureWebViewUrls(
        url: String,
        urlPattern: Regex,
        timeoutMs: Long,
    ): List<String>

    suspend fun interceptWebViewRequests(
        url: String,
        urlPattern: String,
        timeoutMs: Long,
    ): List<InterceptedRequest>

    suspend fun interceptWebViewRequests(
        url: String,
        config: InterceptionConfig,
    ): List<InterceptedRequest>
}
