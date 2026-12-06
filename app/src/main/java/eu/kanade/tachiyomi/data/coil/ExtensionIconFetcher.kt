package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.toBitmap
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.source.ecosystem.ExternalFaviconProvider
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Call
import okhttp3.Request
import okio.FileSystem
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.ConcurrentHashMap

/**
 * The icon of an installed extension, drawn at [density].
 */
data class InstalledExtensionIcon(
    val pkgName: String,
    val versionCode: Long,
    val density: Int,
)

/**
 * The icon of the installed extension that provides the source with [sourceId].
 */
data class InstalledSourceIcon(
    val sourceId: Long,
    val host: String? = null,
)

class ExtensionIconFetcher(
    private val context: Context,
    private val getPkgName: suspend () -> String?,
    private val density: Int?,
    private val sourceId: Long? = null,
    private val host: String? = null,
    private val sourceManager: SourceManager? = null,
    private val callFactory: Lazy<Call.Factory>? = null,
    private val imageLoader: ImageLoader? = null,
    private val options: Options? = null,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val pkgName = getPkgName()
        if (pkgName == null) {
            if (sourceId == null || sourceManager == null || callFactory == null || imageLoader == null ||
                options == null
            ) {
                error("No installed extension")
            }
            val source = sourceManager.get(sourceId)
            val resolvedHost = host ?: (source as? HttpSource)?.baseUrl?.let(ExternalFaviconProvider::normalizeHost)
            return fetchExternal(resolvedHost, sourceId, imageLoader, options, callFactory.value)
        }
        val appInfo = ExtensionLoader.getExtensionPackageInfoFromPkgName(context, pkgName)?.applicationInfo
            ?: error("Extension $pkgName isn't installed")
        val drawable: Drawable = if (density == null) {
            appInfo.loadIcon(context.packageManager)
        } else {
            context.packageManager.getResourcesForApplication(appInfo)
                .getDrawableForDensity(appInfo.icon, density, null)
                ?: error("Extension $pkgName has no icon")
        }
        // Adaptive icons aren't bitmaps, and only bitmaps are kept in the memory cache
        return ImageFetchResult(
            image = drawable.toBitmap().asImage(),
            isSampled = false,
            dataSource = DataSource.DISK,
        )
    }

    private fun fetchExternal(
        host: String?,
        sourceId: Long,
        imageLoader: ImageLoader,
        options: Options,
        callFactory: Call.Factory,
    ): FetchResult {
        val normalizedHost = ExternalFaviconProvider.normalizeHost(host) ?: error("No source host")
        val cacheKey = ExternalFaviconProvider.cacheKey(sourceId, normalizedHost)
        val now = System.currentTimeMillis()
        val negativeUntil = negativeCache[cacheKey] ?: 0L
        if (negativeUntil > now) error("Favicon unavailable")
        if (negativeUntil != 0L) negativeCache.remove(cacheKey)

        val positiveUntil = positiveCache[cacheKey]
        if (positiveUntil != null && positiveUntil <= now) positiveCache.remove(cacheKey)
        if (options.diskCachePolicy.readEnabled && positiveUntil != null && positiveUntil > now) {
            imageLoader.diskCache?.openSnapshot(cacheKey)?.let { snapshot ->
                return snapshot.toSourceFetchResult(cacheKey)
            }
        }

        val url = ExternalFaviconProvider.url(normalizedHost)
        val response = callFactory.newCall(Request.Builder().url(url).build()).execute()
        response.use { result ->
            if (!result.isSuccessful) {
                negativeCache[cacheKey] = System.currentTimeMillis() + ExternalFaviconProvider.NEGATIVE_TTL_MILLIS
                error("Favicon unavailable")
            }
            val body = result.body
            val diskCache = imageLoader.diskCache
            if (options.diskCachePolicy.writeEnabled && diskCache != null) {
                val editor = diskCache.openEditor(cacheKey)
                if (editor != null) {
                    try {
                        diskCache.fileSystem.write(editor.data) {
                            body.source().readAll(this)
                        }
                        val snapshot = editor.commitAndOpenSnapshot()
                        if (snapshot != null) {
                            negativeCache.remove(cacheKey)
                            positiveCache[cacheKey] =
                                System.currentTimeMillis() + ExternalFaviconProvider.POSITIVE_TTL_MILLIS
                            return snapshot.toSourceFetchResult(cacheKey)
                        }
                    } catch (e: Exception) {
                        editor.abort()
                        throw e
                    }
                }
            }
            return SourceFetchResult(
                source = ImageSource(source = body.source(), fileSystem = options.fileSystem),
                mimeType = result.header("Content-Type"),
                dataSource = DataSource.NETWORK,
            )
        }
    }

    private fun DiskCache.Snapshot.toSourceFetchResult(cacheKey: String): SourceFetchResult {
        return SourceFetchResult(
            source = ImageSource(
                file = data,
                fileSystem = FileSystem.SYSTEM,
                diskCacheKey = cacheKey,
                closeable = this,
            ),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    companion object {
        private val negativeCache = ConcurrentHashMap<String, Long>()
        private val positiveCache = ConcurrentHashMap<String, Long>()
    }

    class ExtensionFactory(private val context: Context) : Fetcher.Factory<InstalledExtensionIcon> {
        override fun create(data: InstalledExtensionIcon, options: Options, imageLoader: ImageLoader): Fetcher {
            return ExtensionIconFetcher(context, { data.pkgName }, data.density)
        }
    }

    class SourceFactory(
        private val context: Context,
        private val extensionManager: Lazy<ExtensionManager>,
        private val sourceManager: Lazy<SourceManager>,
        private val callFactory: Lazy<Call.Factory>,
    ) : Fetcher.Factory<InstalledSourceIcon> {
        override fun create(data: InstalledSourceIcon, options: Options, imageLoader: ImageLoader): Fetcher {
            return ExtensionIconFetcher(
                context = context,
                getPkgName = { extensionManager.value.getExtensionPackage(data.sourceId) },
                density = null,
                sourceId = data.sourceId,
                host = data.host,
                sourceManager = sourceManager.value,
                callFactory = callFactory,
                imageLoader = imageLoader,
                options = options,
            )
        }
    }
}

class InstalledExtensionIconKeyer : Keyer<InstalledExtensionIcon> {
    override fun key(data: InstalledExtensionIcon, options: Options): String {
        return "extension;${data.pkgName};${data.versionCode};${data.density}"
    }
}

class InstalledSourceIconKeyer : Keyer<InstalledSourceIcon> {
    override fun key(data: InstalledSourceIcon, options: Options): String {
        val host = ExternalFaviconProvider.normalizeHost(data.host).orEmpty()
        return if (host.isEmpty()) {
            "source;${data.sourceId}"
        } else {
            ExternalFaviconProvider.cacheKey(data.sourceId, host)
        }
    }
}
