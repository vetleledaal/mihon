package eu.kanade.tachiyomi.source

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystemRegistry
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import mihon.domain.extension.repository.ExtensionStoreRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import java.util.concurrent.ConcurrentHashMap

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class AndroidSourceManager(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val extensionManager: ExtensionManager,
    private val sourceRepository: StubSourceRepository,
    private val localSource: LocalSource,
    private val downloadManager: Lazy<DownloadManager>,
    private val ecosystemRegistry: SourceRepositoryEcosystemRegistry,
    private val extensionStoreRepository: ExtensionStoreRepository,
    private val sourcePreferences: SourcePreferences,
) : SourceManager {

    /**
     * Null until the extensions have loaded, so that nothing observes the empty seed value.
     */
    private val sourcesMapFlow = MutableStateFlow<Map<Long, Source>?>(null)

    private val stubSourcesMap = ConcurrentHashMap<Long, StubSource>()

    override val sources: Flow<List<Source>> = sourcesMapFlow
        .filterNotNull()
        .map { it.values.toList() }

    init {
        scope.launch {
            combine(
                extensionManager.loadedExtensionsFlow,
                extensionStoreRepository.getAllAsFlow(),
                sourcePreferences.enabledExternalSources.changes(),
            ) { extensions, stores, enabledKeys ->
                Triple(extensions, stores, enabledKeys)
            }.collectLatest { (extensions, stores, enabledKeys) ->
                val mutableMap = ConcurrentHashMap<Long, Source>(
                    mapOf(LocalSource.ID to localSource),
                )
                val installedSourceIds = mutableSetOf(LocalSource.ID)
                extensions.forEach { extension ->
                    extension.sources.forEach { source ->
                        mutableMap[source.id] = source
                        installedSourceIds += source.id
                        registerStubSource(StubSource.from(source))
                    }
                }

                ecosystemRegistry.discoverAll(stores.map { it.indexUrl }).forEach { repository ->
                    val createdSources = ecosystemRegistry.createSources(repository)
                    repository.items.forEach { item ->
                        val registeredKey = ecosystemRegistry.itemKey(repository, item)
                        if (registeredKey != null && registeredKey in enabledKeys) {
                            val source = createdSources.firstOrNull { it.id == item.sourceId }
                            if (source != null && source.id !in installedSourceIds &&
                                mutableMap.putIfAbsent(source.id, source) == null
                            ) {
                                installedSourceIds += source.id
                                registerStubSource(StubSource.from(source))
                            }
                        }
                    }
                }

                sourcesMapFlow.value = mutableMap
            }
        }

        scope.launch {
            sourceRepository.subscribeAll()
                .collectLatest { sources ->
                    sources.forEach {
                        stubSourcesMap[it.id] = it
                    }
                }
        }
    }

    /**
     * Awaits the extensions to have loaded before returning the sources.
     */
    private suspend fun sourcesMap(): Map<Long, Source> = sourcesMapFlow.filterNotNull().first()

    override suspend fun get(sourceKey: Long): Source? {
        return sourcesMap()[sourceKey]
    }

    override suspend fun getOrStub(sourceKey: Long): Source {
        return sourcesMap()[sourceKey] ?: stubSourcesMap.getOrPut(sourceKey) {
            createStubSource(sourceKey)
        }
    }

    override suspend fun getAll(): List<Source> {
        return sourcesMap().values.toList()
    }

    override suspend fun getOnlineSources(): List<HttpSource> {
        return sourcesMap().values.filterIsInstance<HttpSource>()
    }

    override suspend fun getStubSources(): List<StubSource> {
        val onlineSourceIds = getOnlineSources().map { it.id }
        return stubSourcesMap.values.filterNot { it.id in onlineSourceIds }
    }

    private fun registerStubSource(source: StubSource) {
        scope.launch {
            val dbSource = sourceRepository.getStubSource(source.id)
            if (dbSource == source) return@launch
            sourceRepository.upsertStubSource(source.id, source.lang, source.name)
            if (dbSource != null) {
                downloadManager.value.renameSource(dbSource, source)
            }
        }
    }

    private suspend fun createStubSource(id: Long): StubSource {
        sourceRepository.getStubSource(id)?.let {
            return it
        }
        extensionManager.getSourceData(id)?.let {
            registerStubSource(it)
            return it
        }
        return StubSource(id = id, lang = "", name = "")
    }
}
