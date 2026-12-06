package eu.kanade.tachiyomi.source.ecosystem

import eu.kanade.tachiyomi.source.Source

interface SourceRepositoryEcosystem {
    val ecosystemId: String
    val badgeLabel: String
    val defaultIndexUrls: List<String> get() = emptyList()

    fun accepts(indexUrl: String, manifest: ByteArray? = null): Boolean

    suspend fun discover(indexUrl: String): DiscoveredSourceRepository?

    fun createSources(repository: DiscoveredSourceRepository): List<Source>

    fun itemKey(repository: DiscoveredSourceRepository, item: DiscoveredSource): String
}

data class DiscoveredSourceRepository(
    val ecosystemId: String,
    val canonicalUrl: String,
    val name: String,
    val badgeLabel: String,
    val items: List<DiscoveredSource>,
    val manifestUrl: String? = null,
    val version: String? = null,
    val repositoryIconUrl: String? = null,
    val repositoryPageUrl: String? = null,
)

enum class DiscoveredSourceContentWarning {
    SAFE,
    MIXED,
    NSFW,
}

data class DiscoveredSource(
    val id: String,
    val sourceId: Long,
    val name: String,
    val lang: String,
    val iconUrl: String? = null,
    val host: String? = null,
    val homeUrl: String? = null,
    val contentWarning: DiscoveredSourceContentWarning = DiscoveredSourceContentWarning.SAFE,
)

class SourceRepositoryEcosystemRegistry(
    private val ecosystems: Set<SourceRepositoryEcosystem>,
) {
    fun resolve(indexUrl: String, manifest: ByteArray? = null): SourceRepositoryEcosystem? =
        ecosystems.firstOrNull { ecosystem -> ecosystem.accepts(indexUrl, manifest) }

    fun resolveById(ecosystemId: String): SourceRepositoryEcosystem? =
        ecosystems.firstOrNull { it.ecosystemId == ecosystemId }

    fun resolve(repository: DiscoveredSourceRepository): SourceRepositoryEcosystem? =
        resolveById(repository.ecosystemId)

    suspend fun discover(indexUrl: String): DiscoveredSourceRepository? {
        val resolved = resolve(indexUrl) ?: return null
        return resolved.discover(indexUrl)
    }

    suspend fun discoverAll(indexUrls: Iterable<String>): List<DiscoveredSourceRepository> {
        val explicitIndexUrls = indexUrls.toList()
        val indexUrlsToDiscover = explicitIndexUrls.ifEmpty {
            ecosystems.flatMap { it.defaultIndexUrls }.distinct()
        }
        return indexUrlsToDiscover.mapNotNull { indexUrl -> discover(indexUrl) }
    }

    fun createSources(repository: DiscoveredSourceRepository): List<Source> {
        val ecosystem = resolve(repository) ?: return emptyList()
        return ecosystem.createSources(repository)
    }

    fun itemKey(repository: DiscoveredSourceRepository, item: DiscoveredSource): String? {
        return resolve(repository)?.itemKey(repository, item)?.takeIf { it.isNotBlank() }
    }
}
