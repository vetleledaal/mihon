package eu.kanade.domain.extension.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystemRegistry
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import mihon.domain.extension.repository.ExtensionStoreRepository

@Inject
class GetExtensionLanguages(
    private val preferences: SourcePreferences,
    private val extensionManager: ExtensionManager,
    private val ecosystemRegistry: SourceRepositoryEcosystemRegistry,
    private val extensionStoreRepository: ExtensionStoreRepository,
) {
    fun subscribe(): Flow<List<String>> {
        return combine(
            preferences.enabledLanguages.changes(),
            extensionManager.availableExtensionsFlow,
            extensionStoreRepository.getAllAsFlow(),
        ) { enabledLanguage, availableExtensions, stores ->
            val nativeLanguages = availableExtensions.flatMap { ext ->
                ext.sources.map { it.lang }
            }
            val externalLanguages = ecosystemRegistry
                .discoverAll(stores.map { it.indexUrl })
                .flatMap { repository -> repository.items.map { it.lang } }
                .mapNotNull(LocaleHelper::normalizeExternalLanguage)

            (nativeLanguages + externalLanguages)
                .distinct()
                .let { languages ->
                    if ("all" in enabledLanguage) {
                        languages.plus("all").distinct()
                    } else {
                        languages
                    }
                }
                .sortedWith(
                    compareBy<String> { !LocaleHelper.isLanguageEnabled(it, enabledLanguage) }
                        .then(LocaleHelper.comparator),
                )
        }
    }
}
