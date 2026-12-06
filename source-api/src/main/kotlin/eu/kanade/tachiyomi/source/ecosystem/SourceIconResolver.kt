package eu.kanade.tachiyomi.source.ecosystem

import java.util.concurrent.ConcurrentHashMap

class SourceIconResolver {
    private val cache = ConcurrentHashMap<String, String?>()

    fun resolve(domain: String?): String? {
        val host = ExternalFaviconProvider.normalizeHost(domain) ?: return null
        return cache.getOrPut(host) { ExternalFaviconProvider.url(host) }
    }
}
