package eu.kanade.tachiyomi.source.kotatsu

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Log
import dalvik.system.PathClassLoader
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSource
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceContentWarning
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceRepository
import eu.kanade.tachiyomi.source.ecosystem.ExternalFaviconProvider
import eu.kanade.tachiyomi.source.ecosystem.SourceIconResolver
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryBrowserActions
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystem
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryJsEvaluator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import android.graphics.Bitmap as AndroidBitmap
import android.graphics.Rect as AndroidRect

internal fun isKnownKotatsuRepositoryUrl(url: String): Boolean {
    return githubRepositoryMetadata(url) != null
}

internal fun githubRepositoryMetadata(url: String): Triple<String, String, String>? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return null

    val host = uri.host?.lowercase(Locale.US) ?: return null
    val segments = uri.rawPath
        ?.trim('/')
        ?.split('/')
        ?.filter { it.isNotEmpty() }
        ?: return null
    if (segments.size < 2) return null

    val owner = segments[0]
    val repo = segments[1]
    if (!owner.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?"))) return null
    if (!repo.matches(Regex("[A-Za-z0-9._-]+"))) return null

    val isSupportedPath = when (host) {
        "github.com" -> {
            val remainder = segments.drop(2)
            remainder.isEmpty() || when {
                remainder == listOf("releases", "latest", "download") -> true
                remainder == listOf("releases", "latest", "download", "parsers-v1.json") -> true
                remainder.size == 3 &&
                    remainder.take(2) == listOf("releases", "download") &&
                    remainder[2].matches(Regex("[A-Za-z0-9._+-]+")) -> true
                remainder.size == 4 &&
                    remainder.take(2) == listOf("releases", "download") &&
                    remainder[2].matches(Regex("[A-Za-z0-9._+-]+")) &&
                    remainder[3] == "parsers-v1.json" -> true
                else -> false
            }
        }
        "raw.githubusercontent.com" -> {
            val remainder = segments.drop(2)
            remainder.size == 1 ||
                (remainder.size == 2 && remainder[1] == "parsers-v1.json")
        }
        else -> false
    }
    if (!isSupportedPath) return null

    val name = "$owner/$repo"
    return Triple(
        name,
        "https://github.com/$owner.png?size=128",
        "https://github.com/$owner/$repo",
    )
}

internal fun normalizeBundleUrl(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) return null
    val path = uri.rawPath?.trimEnd('/') ?: ""
    val basePath = if (path.endsWith(".json")) {
        path.substringBeforeLast('/')
    } else {
        path
    }
    return URI(uri.scheme, uri.rawAuthority, basePath.ifBlank { "" }, null, null).toString()
}

internal fun manifestUrl(baseUrl: String): String = "$baseUrl/parsers-v1.json"

internal fun archiveUrl(baseUrl: String, file: String): String = "$baseUrl/$file"

internal fun normalizeKotatsuSourceLocale(locale: String?): String =
    locale?.takeIf { it.isNotBlank() } ?: "all"

class KotatsuSourceRepositoryEcosystem(
    private val network: NetworkHelper,
    private val json: Json,
    private val context: Context,
    private val jsEvaluator: SourceRepositoryJsEvaluator? = null,
    private val browserActions: SourceRepositoryBrowserActions? = null,
) : SourceRepositoryEcosystem {
    private var trustedKeys: List<PublicKey> = emptyList()

    constructor(network: NetworkHelper, json: Json, context: Context, trustedKeys: List<PublicKey>) : this(
        network,
        json,
        context,
    ) {
        this.trustedKeys = trustedKeys
    }

    constructor(
        network: NetworkHelper,
        json: Json,
        context: Context,
        trustedKeys: List<PublicKey>,
        jsEvaluator: SourceRepositoryJsEvaluator,
    ) : this(
        network,
        json,
        context,
        jsEvaluator,
    ) {
        this.trustedKeys = trustedKeys
    }

    constructor(
        network: NetworkHelper,
        json: Json,
        context: Context,
        trustedKeys: List<PublicKey>,
        jsEvaluator: SourceRepositoryJsEvaluator,
        browserActions: SourceRepositoryBrowserActions,
    ) : this(
        network,
        json,
        context,
        jsEvaluator,
        browserActions,
    ) {
        this.trustedKeys = trustedKeys
    }

    override val ecosystemId: String = "kotatsu-bundle"
    override val badgeLabel: String = "Parser bundle"
    override val defaultIndexUrls: List<String> = SUPPORTED_DEFAULT_INDEX_URLS

    private val cache = ConcurrentHashMap<String, DiscoveredSourceRepository>()
    private val sourcesCache = ConcurrentHashMap<String, List<Source>>()
    private val sourceConfigPreferences: SharedPreferences =
        context.getSharedPreferences("ecosystem_source_config", Context.MODE_PRIVATE)

    override fun accepts(indexUrl: String, manifest: ByteArray?): Boolean {
        val normalizedUrl = normalizeUrl(indexUrl) ?: return false
        if (manifest == null) return isKnownKotatsuRepositoryUrl(normalizedUrl)

        val root = try {
            json.parseToJsonElement(manifest.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        }
        return root?.let(SignedBundleEnvelope::parsePayload) != null
    }

    override suspend fun discover(indexUrl: String): DiscoveredSourceRepository? {
        val normalizedUrl = normalizeUrl(indexUrl) ?: run {
            Log.w(LOG_TAG, "Rejected repository URL: $indexUrl")
            return null
        }
        if (!isKnownKotatsuRepositoryUrl(normalizedUrl)) {
            Log.w(LOG_TAG, "Rejected non-bundle repository URL: $indexUrl")
            return null
        }
        val baseUrl = normalizeBundleUrl(normalizedUrl) ?: normalizedUrl
        val isExplicitManifest = runCatching {
            URI(normalizedUrl).rawPath?.endsWith(".json") == true
        }.getOrDefault(false)
        val manifestFetchUrl = if (isExplicitManifest) normalizedUrl else manifestUrl(baseUrl)
        cache[baseUrl]?.let { return it }
        cache[manifestFetchUrl]?.let { return it }
        cache[normalizedUrl]?.let { return it }
        if (trustedKeys.isEmpty()) {
            Log.e(LOG_TAG, "No trusted signing keys configured")
            return null
        }

        Log.i(LOG_TAG, "Discovering bundle manifest=$manifestFetchUrl, base=$baseUrl")
        val envelope = try {
            network.client.newCall(GET(manifestFetchUrl)).awaitSuccess().use { it.body?.bytes() }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Manifest fetch failed", e)
            null
        } ?: return null
        val root = try {
            json.parseToJsonElement(envelope.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val payload = SignedBundleEnvelope.parsePayload(root) ?: run {
            Log.e(LOG_TAG, "Manifest payload is invalid")
            return null
        }
        if (!SignedBundleEnvelope.verifyEnvelope(root, payload, trustedKeys)) {
            Log.e(LOG_TAG, "Manifest signature did not match any trusted key")
            return null
        }

        val archiveUrl = archiveUrl(baseUrl, payload.file)
        val download = File(context.cacheDir, "kotatsu-${payload.version}.zip")
        try {
            network.client.newCall(GET(archiveUrl)).awaitSuccess().use { response ->
                val body = response.body ?: return null
                val bytes = body.bytes()
                if (bytes.size.toLong() != payload.size) {
                    Log.e(LOG_TAG, "Bundle size mismatch: ${bytes.size} != ${payload.size}")
                    return null
                }
                if (bytes.sha256() != payload.sha256) {
                    Log.e(LOG_TAG, "Bundle SHA-256 mismatch")
                    return null
                }
                download.writeBytes(bytes)
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Bundle download failed: $archiveUrl", e)
            return null
        }

        val bundleDir = File(context.filesDir, "kotatsu-bundles/v${payload.version}")
        val dexFiles = try {
            bundleDir.deleteRecursively()
            bundleDir.mkdirs()
            ZipFile(download).use { zip ->
                payload.dex.map { dex ->
                    val entry = zip.getEntry(dex.name) ?: throw IllegalStateException("Missing ${dex.name}")
                    val target = File(bundleDir, dex.name)
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    if (bytes.size.toLong() != dex.size || bytes.sha256() != dex.sha256) {
                        throw IllegalStateException("Invalid ${dex.name}")
                    }
                    target.writeBytes(bytes)
                    target
                }
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Bundle extraction/DEX validation failed", e)
            return null
        }
        download.delete()

        val bundle = try {
            val loader =
                PathClassLoader(dexFiles.joinToString(File.pathSeparator) { it.absolutePath }, javaClass.classLoader)
            val entry = loader.loadClass("org.koitharu.kotatsu.parsers.core.ParsersBundleImpl")
            entry.getField("INSTANCE").get(null) as ParsersBundle
        } catch (e: Exception) {
            Log.e(LOG_TAG, "DEX bundle could not be loaded", e)
            return null
        }

        val iconResolver = SourceIconResolver()
        val createdSources = mutableListOf<Source>()
        val items = bundle.sources.mapNotNull { source ->
            val loaderContext = LoaderContext(
                bundle,
                network,
                sourceConfigMap(source),
                sourceConfigPreferences,
                "$ecosystemId|${source.name}|",
                jsEvaluator,
                browserActions,
            )
            val sourceId = generatedSourceId(baseUrl, source.name, source.locale)
            val successfulParser = try {
                bundle.newParser(source, loaderContext)
            } catch (_: Exception) {
                null
            }
            if (successfulParser == null) return@mapNotNull null
            loaderContext.attachParser(successfulParser)
            createdSources += KotatsuHttpSource(sourceId, successfulParser, loaderContext)
            val host = ExternalFaviconProvider.normalizeHost(successfulParser.domain)
            val domain = successfulParser.domain.trim().trimEnd('/')
            val homeUrl = when {
                domain.startsWith("http://") || domain.startsWith("https://") -> "$domain/"
                domain.isNotEmpty() -> "https://$domain/"
                else -> null
            }
            DiscoveredSource(
                id = source.name,
                sourceId = sourceId,
                name = source.title,
                lang = normalizeKotatsuSourceLocale(source.locale),
                iconUrl = host?.let(iconResolver::resolve),
                host = host,
                homeUrl = homeUrl,
                contentWarning = when (successfulParser.source.contentType) {
                    ContentType.HENTAI,
                    ContentType.DOUJINSHI,
                    ContentType.IMAGE_SET,
                    ContentType.ARTIST_CG,
                    ContentType.GAME_CG,
                    -> DiscoveredSourceContentWarning.NSFW
                    else -> DiscoveredSourceContentWarning.SAFE
                },
            )
        }
        val repositoryMetadata = githubRepositoryMetadata(normalizedUrl)
        val repository = DiscoveredSourceRepository(
            ecosystemId = ecosystemId,
            canonicalUrl = baseUrl,
            name = repositoryMetadata?.first ?: baseUrl,
            badgeLabel = badgeLabel,
            items = items,
            manifestUrl = manifestFetchUrl,
            version = payload.version.toString(),
            repositoryIconUrl = repositoryMetadata?.second,
            repositoryPageUrl = repositoryMetadata?.third,
        )
        cache[baseUrl] = repository
        cache[manifestFetchUrl] = repository
        cache[normalizedUrl] = repository
        sourcesCache[baseUrl] = createdSources
        sourcesCache[manifestFetchUrl] = createdSources
        sourcesCache[normalizedUrl] = createdSources
        Log.i(LOG_TAG, "Discovered ${items.size} parser sources")
        return repository
    }

    override fun createSources(repository: DiscoveredSourceRepository): List<Source> {
        val canonicalSources = sourcesCache[normalizeBundleUrl(repository.canonicalUrl) ?: repository.canonicalUrl]
        if (canonicalSources != null) return canonicalSources
        return repository.manifestUrl?.let { sourcesCache[it] }.orEmpty()
    }

    override fun itemKey(repository: DiscoveredSourceRepository, item: DiscoveredSource): String {
        val canonicalUrl = repository.canonicalUrl.trim().trimEnd('/')
        return "${repository.ecosystemId}|$canonicalUrl|${item.id}|${item.lang.lowercase()}"
    }

    private fun normalizeUrl(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) return null
        return URI(uri.scheme, uri.rawAuthority, uri.rawPath?.trimEnd('/') ?: "", null, null).toString()
    }

    private fun sourceConfigMap(source: MangaSource): MutableMap<String, Any?> {
        val prefix = "$ecosystemId|${source.name}|"
        return sourceConfigPreferences.all
            .filterKeys { it.startsWith(prefix) }
            .mapKeys { it.key.removePrefix(prefix) }
            .mapValues { (_, value) ->
                val encoded = value as? String ?: return@mapValues value
                when {
                    encoded.startsWith("boolean:") -> encoded.removePrefix("boolean:").toBoolean()
                    encoded.startsWith("string:") -> encoded.removePrefix("string:")
                    encoded.startsWith("int:") -> encoded.removePrefix("int:").toIntOrNull()
                    encoded.startsWith("long:") -> encoded.removePrefix("long:").toLongOrNull()
                    encoded.startsWith("float:") -> encoded.removePrefix("float:").toFloatOrNull()
                    encoded.startsWith("double:") -> encoded.removePrefix("double:").toDoubleOrNull()
                    else -> encoded
                }
            }
            .toMutableMap()
    }

    private fun generatedSourceId(canonicalUrl: String, parserIdentity: String, lang: String): Long {
        val identity = "$ecosystemId|${canonicalUrl.trimEnd('/')}|$parserIdentity|$lang"
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return (0..7).fold(0L) { result, index ->
            result or ((bytes[index].toLong() and 0xff) shl (8 * (7 - index)))
        } and Long.MAX_VALUE
    }

    private class LoaderContext(
        private val bundle: ParsersBundle,
        private val network: NetworkHelper,
        private val sourceConfig: MutableMap<String, Any?>,
        private val sourceConfigPreferences: SharedPreferences,
        private val sourceConfigPrefix: String,
        private val jsEvaluator: SourceRepositoryJsEvaluator?,
        private val browserActions: SourceRepositoryBrowserActions?,
    ) : MangaLoaderContext(), KotatsuLoaderContext {
        @Volatile
        private var activeParser: MangaParser? = null

        override val httpClient: OkHttpClient = network.client.newBuilder()
            .addInterceptor { chain ->
                val parser = activeParser
                    ?: return@addInterceptor chain.proceed(chain.request())
                val request = chain.request()
                val requestHeaders = request.headers.newBuilder()
                parser.getRequestHeaders().forEach { (name, value) ->
                    requestHeaders.set(name, value)
                }
                val proxiedRequest = request.newBuilder().headers(requestHeaders.build()).build()
                val response = parser.intercept(object : Interceptor.Chain by chain {
                    override fun request(): Request = proxiedRequest
                })
                if (
                    proxiedRequest.url.host.startsWith("api.") &&
                    response.isSuccessful &&
                    response.body?.contentType()?.toString()?.contains("json", ignoreCase = true) != true
                ) {
                    val contentType = response.header("Content-Type") ?: "unknown"
                    response.close()
                    throw IOException("Expected JSON from ${proxiedRequest.url}, got $contentType")
                }
                response
            }
            .build()
        override val kotatsuHttpClient: OkHttpClient get() = httpClient

        fun attachParser(parser: MangaParser) {
            activeParser = parser
        }
        override val cookieJar: CookieJar = network.cookieJar
        override val parsers: ParsersBundle = bundle

        override suspend fun evaluateJs(script: String): String? {
            return jsEvaluator?.evaluate(null, script, DEFAULT_JS_TIMEOUT_MS)
        }

        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? {
            return jsEvaluator?.evaluate(baseUrl, script, timeout)
        }

        override fun requestBrowserAction(parser: MangaParser, url: String): Nothing {
            browserActions?.requestBrowserAction(url)
            throw UnsupportedOperationException("Browser action is unavailable")
        }

        override fun requestCloudflareVerification(parser: MangaParser, url: String): Nothing {
            browserActions?.requestCloudflareVerification(url)
            throw UnsupportedOperationException("Cloudflare verification is unavailable")
        }

        override suspend fun captureWebViewUrls(
            url: String,
            urlPattern: Regex,
            timeout: Long,
        ): List<String> {
            return browserActions?.captureWebViewUrls(url, urlPattern, timeout) ?: emptyList()
        }

        override suspend fun interceptWebViewRequests(
            url: String,
            urlPattern: String,
            timeout: Long,
        ): List<InterceptedRequest> {
            return browserActions?.interceptWebViewRequests(url, urlPattern, timeout) ?: emptyList()
        }

        override suspend fun interceptWebViewRequests(
            url: String,
            config: InterceptionConfig,
        ): List<InterceptedRequest> {
            return browserActions?.interceptWebViewRequests(url, config) ?: emptyList()
        }

        override fun setConfigValue(key: String, value: Any?) {
            sourceConfig[key] = value
            persistConfigValue(key, value)
        }

        override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
            override fun <T> get(key: ConfigKey<T>): T {
                val defaultValue = key.defaultValue
                val configuredValue = sourceConfig[key.key]
                val value = if (configuredValue == null) {
                    sourceConfig[key.key] = defaultValue
                    persistConfigValue(key.key, defaultValue)
                    defaultValue
                } else {
                    runCatching { configuredValue as T }.getOrElse { defaultValue }
                }
                return value
            }
        }

        private fun persistConfigValue(key: String, value: Any?) {
            val encoded = when (value) {
                is Boolean -> "boolean:$value"
                is String -> "string:$value"
                is Int -> "int:$value"
                is Long -> "long:$value"
                is Float -> "float:$value"
                is Double -> "double:$value"
                else -> null
            }
            val preferenceKey = "$sourceConfigPrefix$key"
            if (encoded == null) {
                sourceConfigPreferences.edit().remove(preferenceKey).apply()
            } else {
                sourceConfigPreferences.edit().putString(preferenceKey, encoded).apply()
            }
        }
        override fun getDefaultUserAgent(): String = network.defaultUserAgentProvider()
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response {
            val sourceBody = response.body ?: throw IOException("Missing image response body")
            val sourceBitmap = sourceBody.byteStream().use { stream ->
                BitmapFactory.decodeStream(
                    stream,
                    null,
                    BitmapFactory.Options().apply {
                        inMutable = true
                    },
                )
            } ?: throw IOException("Unable to decode image response")

            AndroidBitmapWrapper.create(sourceBitmap).use { source ->
                (redraw(source) as AndroidBitmapWrapper).use { result ->
                    val resultBody = Buffer().also { buffer ->
                        result.compressTo(buffer.outputStream())
                    }.asResponseBody("image/jpeg".toMediaType())
                    return response.newBuilder()
                        .removeHeader("Content-Length")
                        .body(resultBody)
                        .build()
                }
            }
        }
        override fun createBitmap(width: Int, height: Int): Bitmap = AndroidBitmapWrapper.create(width, height)
        override fun getPreferredLocales(): List<Locale> {
            val defaultLocale = Locale.getDefault()
            val runtimeLocale = if (defaultLocale.language.equals("en", ignoreCase = true)) {
                Locale.ENGLISH
            } else {
                defaultLocale
            }
            return listOf(runtimeLocale)
        }
    }

    companion object {
        private class AndroidBitmapWrapper private constructor(
            private val androidBitmap: AndroidBitmap,
        ) : Bitmap, AutoCloseable {
            private val canvas by lazy { Canvas(androidBitmap) }

            override val height: Int
                get() = androidBitmap.height

            override val width: Int
                get() = androidBitmap.width

            override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) {
                val androidSourceBitmap = (sourceBitmap as AndroidBitmapWrapper).androidBitmap
                canvas.drawBitmap(
                    androidSourceBitmap,
                    src.toAndroidRect(),
                    dst.toAndroidRect(),
                    null,
                )
            }

            override fun close() {
                androidBitmap.recycle()
            }

            fun compressTo(output: OutputStream) {
                androidBitmap.compress(AndroidBitmap.CompressFormat.PNG, 100, output)
            }

            companion object {
                fun create(width: Int, height: Int) = AndroidBitmapWrapper(
                    AndroidBitmap.createBitmap(width, height, AndroidBitmap.Config.ARGB_8888),
                )

                fun create(bitmap: AndroidBitmap) = AndroidBitmapWrapper(
                    if (bitmap.isMutable) bitmap else bitmap.copy(AndroidBitmap.Config.ARGB_8888, true),
                )

                private fun Rect.toAndroidRect() = AndroidRect(left, top, right, bottom)
            }
        }

        val SUPPORTED_DEFAULT_INDEX_URLS: List<String> = listOf(
            "https://raw.githubusercontent.com/Kotatsu-Redo/kotatsu-parsers/master/parsers-v1.json",
        )

        const val LOG_TAG = "KotatsuEcosystem"
        const val DEFAULT_JS_TIMEOUT_MS = 10_000L

        fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") {
            "%02x".format(it)
        }
    }
}
