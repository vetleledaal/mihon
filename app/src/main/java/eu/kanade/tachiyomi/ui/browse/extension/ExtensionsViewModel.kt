package eu.kanade.tachiyomi.ui.browse.extension

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceContentWarning
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystemRegistry
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extension.repository.ExtensionStoreRepository
import tachiyomi.i18n.MR
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Immutable
data class ExternalSourceItem(
    val key: String,
    val sourceId: Long,
    val name: String,
    val lang: String,
    val badgeLabel: String,
    val storeName: String? = null,
    val version: String? = null,
    val iconUrl: String? = null,
    val repositoryIconUrl: String? = null,
    val repositoryPageUrl: String? = null,
    val host: String? = null,
    val homeUrl: String? = null,
    val contentWarning: DiscoveredSourceContentWarning,
    val isInstalled: Boolean,
)

typealias ItemGroups = Map<ExtensionUiModel.Header, List<ExtensionUiModel.Item>>
typealias ExternalSourceItemGroups = Map<ExtensionUiModel.Header, List<ExternalSourceItem>>

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class ExtensionsViewModel(
    private val preferences: SourcePreferences,
    basePreferences: BasePreferences,
    private val extensionManager: ExtensionManager,
    private val getExtensions: GetExtensionsByType,
    private val context: Context,
    private val ecosystemRegistry: SourceRepositoryEcosystemRegistry,
    private val extensionStoreRepository: ExtensionStoreRepository,
) : ViewModel() {

    private val currentDownloads = MutableStateFlow<Map<String, InstallStep>>(hashMapOf())

    // Public so BrowseTab's search bar can observe it without subscribing to the whole state.
    val searchQuery: StateFlow<String?>
        field = MutableStateFlow(null)

    // Public so the tab badge can observe it without subscribing to the whole state.
    val updatesCount = preferences.extensionUpdatesCount.changes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), 0)

    val externalSourceItems: StateFlow<List<ExternalSourceItem>> = combine(
        searchQuery,
        extensionStoreRepository.getAllAsFlow(),
        preferences.enabledExternalSources.changes(),
    ) { query, stores, enabledKeys ->
        Triple(query, stores, enabledKeys)
    }.combine(preferences.enabledLanguages.changes()) { externalInputs, enabledLanguages ->
        externalInputs to enabledLanguages
    }.map { (externalInputs, enabledLanguages) ->
        val (query, stores, enabledKeys) = externalInputs
        val discoveredItems = linkedMapOf<String, ExternalSourceItem>()
        ecosystemRegistry.discoverAll(stores.map { it.indexUrl }).forEach { repository ->
            val createdSources = ecosystemRegistry.createSources(repository)
            val createdSourceIds = createdSources.mapTo(mutableSetOf()) { it.id }
            repository.items.forEach { item ->
                if (item.sourceId !in createdSourceIds) return@forEach
                val key = ecosystemRegistry.itemKey(repository, item)?.takeIf { it.isNotBlank() }
                    ?: return@forEach
                discoveredItems.putIfAbsent(
                    key,
                    ExternalSourceItem(
                        key = key,
                        sourceId = item.sourceId,
                        name = item.name,
                        lang = item.lang,
                        badgeLabel = repository.badgeLabel,
                        storeName = repository.name,
                        version = repository.version,
                        iconUrl = item.iconUrl,
                        repositoryIconUrl = repository.repositoryIconUrl,
                        repositoryPageUrl = repository.repositoryPageUrl,
                        host = item.host,
                        homeUrl = item.homeUrl,
                        contentWarning = item.contentWarning,
                        isInstalled = key in enabledKeys,
                    ),
                )
            }
        }
        val filteredItems = discoveredItems.values
            .toList()
            .filter { item ->
                LocaleHelper.isLanguageEnabled(item.lang, enabledLanguages)
            }
            .filter { item ->
                query.isNullOrBlank() ||
                    item.name.contains(query, ignoreCase = true) ||
                    item.badgeLabel.contains(query, ignoreCase = true) ||
                    item.storeName?.contains(query, ignoreCase = true) == true ||
                    item.version?.contains(query, ignoreCase = true) == true
            }
        val nameComparator = compareBy<ExternalSourceItem, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val sortedItems = filteredItems
            .filter { it.isInstalled }
            .sortedWith(nameComparator) +
            filteredItems
                .filterNot { it.isInstalled }
                .groupBy { LocaleHelper.normalizeExternalLanguage(it.lang) ?: it.lang }
                .toSortedMap(LocaleHelper.comparator)
                .flatMap { (_, items) -> items.sortedWith(nameComparator) }
        sortedItems
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), emptyList())

    val externalSourceItemGroups: StateFlow<ExternalSourceItemGroups> = externalSourceItems
        .map { items ->
            buildMap {
                val installedItems = items.filter { it.isInstalled }
                if (installedItems.isNotEmpty()) {
                    put(ExtensionUiModel.Header.Resource(MR.strings.ext_installed), installedItems)
                }

                val availableItems = items
                    .filterNot { it.isInstalled }
                    .groupBy { LocaleHelper.normalizeExternalLanguage(it.lang) ?: it.lang }
                    .toSortedMap(LocaleHelper.comparator)
                availableItems.forEach { (lang, languageItems) ->
                    put(
                        ExtensionUiModel.Header.Text(
                            lang,
                            LocaleHelper.getSourceDisplayName(lang, context),
                        ),
                        languageItems.sortedWith(
                            compareBy<ExternalSourceItem, String>(String.CASE_INSENSITIVE_ORDER) { it.name },
                        ),
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), emptyMap())

    private val isRefreshing = MutableStateFlow(false)

    private fun extensionMapper(map: Map<String, InstallStep>): (Extension) -> ExtensionUiModel.Item = {
        ExtensionUiModel.Item(it, map[it.pkgName] ?: InstallStep.Idle)
    }

    @Suppress("LocalVariableName")
    private val items = combine(
        searchQuery
            // No query is the common case on every open, so don't delay it
            .debounce { if (it.isNullOrEmpty()) Duration.ZERO else 0.25.seconds }
            .map { searchQueryPredicate(it ?: "") },
        currentDownloads,
        getExtensions.subscribe(),
    ) { predicate, downloads, (_updates, _loaded, _available, _notLoaded) ->
        buildMap {
            val updates = _updates.filter(predicate).map(extensionMapper(downloads))
            if (updates.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_updates_pending), updates)
            }

            val notLoaded = _notLoaded.filter(predicate).map(extensionMapper(downloads))
            if (notLoaded.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_not_loaded), notLoaded)
            }

            val loaded = _loaded.filter(predicate).map(extensionMapper(downloads))
            if (loaded.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_installed), loaded)
            }

            val languagesWithExtensions = _available
                .filter(predicate)
                .groupBy { it.lang }
                .toSortedMap(LocaleHelper.comparator)
                .map { (lang, exts) ->
                    ExtensionUiModel.Header.Text(lang, LocaleHelper.getSourceDisplayName(lang, context)) to
                        exts.map(extensionMapper(downloads))
                }
            if (languagesWithExtensions.isNotEmpty()) {
                putAll(languagesWithExtensions)
            }
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), null)

    val state: StateFlow<State> = combine(
        items,
        searchQuery,
        isRefreshing,
        preferences.extensionUpdatesCount.changes(),
        basePreferences.extensionInstaller.changes(),
    ) { items, searchQuery, isRefreshing, updates, installer ->
        State(
            isLoading = items == null,
            isRefreshing = isRefreshing,
            items = items.orEmpty(),
            updates = updates,
            installer = installer,
            searchQuery = searchQuery,
        )
    }.combine(externalSourceItems) { state, sourceItems: List<ExternalSourceItem> ->
        state.copy(externalSourceItems = sourceItems)
    }.combine(externalSourceItemGroups) { state, sourceGroups: ExternalSourceItemGroups ->
        state.copy(externalSourceItemGroups = sourceGroups)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), State())

    init {

        viewModelScope.launch(Dispatchers.IO) { findAvailableExtensions() }
    }

    fun searchQueryPredicate(query: String): (Extension) -> Boolean {
        val subqueries = query.split(",")
            .map { it.trim() }
            .filterNot { it.isBlank() }

        if (subqueries.isEmpty()) return { true }

        return { extension ->
            subqueries.any { subquery ->
                if (extension.name.contains(subquery, ignoreCase = true)) return@any true

                when (extension) {
                    is Extension.Loaded -> extension.sources.any { source ->
                        source.name.contains(subquery, ignoreCase = true) ||
                            (source as? HttpSource)?.getHomeUrl()?.contains(subquery, ignoreCase = true) == true ||
                            source.id == subquery.toLongOrNull()
                    }

                    is Extension.Available -> extension.sources.any {
                        it.name.contains(subquery, ignoreCase = true) ||
                            it.baseUrl.contains(subquery, ignoreCase = true) ||
                            it.id == subquery.toLongOrNull()
                    }

                    else -> false
                }
            }
        }
    }

    fun search(query: String?) {
        searchQuery.update { query }
    }

    fun updateAllExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            state.value.items.values.flatten()
                .map { it.extension }
                .filterIsInstance<Extension.Installed>()
                .filter { it.hasUpdate }
                .forEach(::updateExtension)
        }
    }

    fun installExtension(extension: Extension.Available) {
        viewModelScope.launch(Dispatchers.IO) {
            extensionManager.installExtension(extension).collectToInstallUpdate(extension)
        }
    }

    fun updateExtension(extension: Extension.Installed) {
        viewModelScope.launch(Dispatchers.IO) {
            extensionManager.updateExtension(extension).collectToInstallUpdate(extension)
        }
    }

    fun cancelInstallUpdateExtension(extension: Extension) {
        extensionManager.cancelInstallUpdateExtension(extension)
        removeDownloadState(extension)
    }

    private fun addDownloadState(extension: Extension, installStep: InstallStep) {
        currentDownloads.update { it + Pair(extension.pkgName, installStep) }
    }

    private fun removeDownloadState(extension: Extension) {
        currentDownloads.update { it - extension.pkgName }
    }

    private suspend fun Flow<InstallStep>.collectToInstallUpdate(extension: Extension) =
        this
            .onEach { installStep -> addDownloadState(extension, installStep) }
            .takeWhile { installStep -> installStep != InstallStep.Installed }
            .onCompletion { removeDownloadState(extension) }
            .collect()

    fun uninstallExtension(extension: Extension.Installed) {
        extensionManager.uninstallExtension(extension)
    }

    fun installExternalSource(item: ExternalSourceItem) {
        preferences.enabledExternalSources.set(preferences.enabledExternalSources.get() + item.key)
    }

    fun uninstallExternalSource(item: ExternalSourceItem) {
        preferences.enabledExternalSources.set(preferences.enabledExternalSources.get() - item.key)
    }

    fun isExternalSourceIncognito(key: String): Flow<Boolean> {
        return preferences.incognitoExternalSources.changes().map { key in it }
    }

    fun toggleExternalSourceIncognito(key: String, enable: Boolean) {
        preferences.incognitoExternalSources.set(
            if (enable) {
                preferences.incognitoExternalSources.get() + key
            } else {
                preferences.incognitoExternalSources.get() - key
            },
        )
    }

    fun findAvailableExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            isRefreshing.update { true }

            extensionManager.findAvailableExtensions()

            // Fake slower refresh so it doesn't seem like it's not doing anything
            delay(1.seconds)

            isRefreshing.update { false }
        }
    }

    fun trustExtension(extension: Extension.NotLoaded) {
        extensionManager.trust(extension)
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val isRefreshing: Boolean = false,
        val items: ItemGroups = mutableMapOf(),
        val updates: Int = 0,
        val installer: BasePreferences.ExtensionInstaller? = null,
        val searchQuery: String? = null,
        val externalSourceItems: List<ExternalSourceItem> = emptyList(),
        val externalSourceItemGroups: ExternalSourceItemGroups = emptyMap(),
    ) {
        val isEmpty = items.isEmpty() && externalSourceItems.isEmpty()
    }
}

object ExtensionUiModel {
    sealed interface Header {
        val key: String

        data class Resource(val textRes: StringResource) : Header {
            override val key: String get() = "extensionHeader-${textRes.resourceId}"
        }

        data class Text(val lang: String, val text: String) : Header {
            override val key: String get() = "extensionHeader-$lang"
        }
    }

    data class Item(
        val extension: Extension,
        val installStep: InstallStep,
    ) {
        val key: String
            get() = when (extension) {
                is Extension.NotLoaded -> "extension-not-loaded-${extension.pkgName}"
                is Extension.Loaded -> "extension-loaded-${extension.pkgName}"
                is Extension.Available -> "extension-available-${extension.store.indexUrl}-${extension.pkgName}"
            }
    }
}
