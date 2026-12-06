package eu.kanade.tachiyomi.source.ecosystem

import java.net.IDN
import java.net.URI

object ExternalFaviconProvider {
    const val POSITIVE_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000
    const val NEGATIVE_TTL_MILLIS = 60L * 60 * 1000

    fun normalizeHost(value: String?): String? {
        val rawHost = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching {
            if ("://" in rawHost) URI(rawHost) else URI("https://$rawHost")
        }.getOrNull() ?: return null
        val authority = rawHost.substringAfter("//", rawHost)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        val fallbackHost = if (authority.startsWith('[')) {
            authority.substringAfter('[', "").substringBefore(']', authority)
        } else {
            authority.substringBefore(':')
        }
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: fallbackHost
        val normalized = runCatching { IDN.toASCII(host.trimEnd('.').lowercase()) }.getOrNull()
            ?: return null
        return normalized.takeIf { it.isNotEmpty() }
    }

    fun url(host: String): String {
        val normalizedHost = normalizeHost(host) ?: return ""
        val encodedHost = buildString {
            normalizedHost.forEach { character ->
                if (character.isAsciiHostCharacter()) {
                    append(character)
                } else {
                    append("%")
                    append(character.code.toString(radix = 16).uppercase().padStart(2, '0'))
                }
            }
        }
        return "https://icons.duckduckgo.com/ip3/$encodedHost.ico"
    }

    private fun Char.isAsciiHostCharacter(): Boolean {
        return code in 'A'.code..'Z'.code ||
            code in 'a'.code..'z'.code ||
            code in '0'.code..'9'.code ||
            this == '-' || this == '.' || this == '_' || this == '~'
    }

    fun cacheKey(sourceId: Long, host: String): String {
        val normalizedHost = normalizeHost(host).orEmpty()
        return "external-favicon;$sourceId;$normalizedHost"
    }
}
