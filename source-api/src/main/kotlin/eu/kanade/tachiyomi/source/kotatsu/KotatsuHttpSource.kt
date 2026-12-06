package eu.kanade.tachiyomi.source.kotatsu

import android.text.InputType
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.ResolvableSource
import eu.kanade.tachiyomi.source.online.UriType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.ConfigKey.Domain
import org.koitharu.kotatsu.parsers.config.ConfigKey.PreferredImageServer
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Demographic
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.YEAR_UNKNOWN
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal interface KotatsuLoaderContext {
    val kotatsuHttpClient: OkHttpClient
    fun setConfigValue(key: String, value: Any?)
}

@OptIn(InternalParsersApi::class)
class KotatsuHttpSource(
    override val id: Long,
    private val parser: MangaParser,
    private val loaderContext: MangaLoaderContext,
) : HttpSource(), ResolvableSource, ConfigurableSource {
    private val mangaUrls = ConcurrentHashMap<String, String>()
    private val chapterUrls = ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedFilterOptions: MangaListFilterOptions? = null
    private val filterOptionsMutex = Mutex()

    @Volatile
    private var observedPageSize: Int? = null

    init {
        CoroutineScope(Dispatchers.IO).launch {
            cachedFilterOptions = getFilterOptionsCached()
        }
    }
    private val configKeys = buildList {
        parser.onCreateConfig(this)
    }.distinctBy { it.key }

    private companion object {
        const val CHAPTER_BRANCH_KEY = "branch"
        const val CHAPTER_VOLUME_KEY = "volume"
    }

    override val name: String = parser.source.title
    override val lang: String = normalizeKotatsuSourceLocale(parser.source.locale)
    override val hasSettings: Boolean = configKeys.isNotEmpty()
    override val baseUrl: String = parser.domain
    override val supportsLatest: Boolean = true
    override val client: OkHttpClient
        get() = (loaderContext as? KotatsuLoaderContext)?.kotatsuHttpClient ?: super.client

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        if (configKeys.isEmpty()) return

        val category = PreferenceCategory(screen.context).apply {
            title = "Parser configuration"
            isIconSpaceReserved = false
        }
        screen.addPreference(category)

        configKeys.forEach { key ->
            val title = key.key.replace('_', ' ').replace('.', ' ').replaceFirstChar(Char::uppercase)
            val preference = when (key) {
                is Domain -> ListPreference(screen.context).apply {
                    entries = key.presetValues.map { it }.toTypedArray()
                    entryValues = key.presetValues
                    setDefaultValue(key.defaultValue)
                }
                is PreferredImageServer -> ListPreference(screen.context).apply {
                    val presets = key.presetValues
                    entries = presets.values.toTypedArray()
                    entryValues = presets.keys.toTypedArray()
                    setDefaultValue(key.defaultValue)
                }
                is ConfigKey -> when (key.defaultValue) {
                    is Boolean -> SwitchPreferenceCompat(screen.context).apply {
                        setDefaultValue(key.defaultValue)
                    }
                    is String -> EditTextPreference(screen.context).apply {
                        setDefaultValue(key.defaultValue)
                    }
                    is Int -> EditTextPreference(screen.context).apply {
                        setDefaultValue(key.defaultValue.toString())
                        setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER }
                    }
                    is Long -> EditTextPreference(screen.context).apply {
                        setDefaultValue(key.defaultValue.toString())
                        setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER }
                    }
                    is Float, is Double -> EditTextPreference(screen.context).apply {
                        setDefaultValue(key.defaultValue.toString())
                        setOnBindEditTextListener {
                            it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        }
                    }
                    else -> EditTextPreference(screen.context).apply {
                        setDefaultValue(key.defaultValue?.toString())
                    }
                }
            }.apply {
                this.key = key.key
                this.title = title
                isIconSpaceReserved = false
                setOnPreferenceChangeListener { _, newValue ->
                    val configuredValue = convertConfigValue(key, newValue)
                    (loaderContext as? KotatsuLoaderContext)?.setConfigValue(key.key, configuredValue)
                    true
                }
            }
            category.addPreference(preference)
        }
    }

    private fun convertConfigValue(key: ConfigKey<*>, value: Any?): Any? {
        return when (key.defaultValue) {
            is Boolean -> value as? Boolean ?: value.toString().toBooleanStrictOrNull()
            is Int -> value.toString().toIntOrNull()
            is Long -> value.toString().toLongOrNull()
            is Float -> value.toString().toFloatOrNull()
            is Double -> value.toString().toDoubleOrNull()
            else -> value?.toString()
        }
    }

    override fun getHomeUrl(): String = "$absoluteBaseUrl/"

    override fun getMangaUrl(manga: SManga): String = absoluteUrl(manga.url).takeIf { it.isNotBlank() } ?: getHomeUrl()

    override fun getChapterUrl(chapter: SChapter): String =
        absoluteUrl(chapter.url).takeIf { it.isNotBlank() } ?: getHomeUrl()

    override fun getUriType(uri: String): UriType {
        val absoluteUri = absoluteUrl(uri)
        if (!isSourceUri(absoluteUri)) return UriType.Unknown

        if (chapterUrls.keys.any { absoluteUrl(it) == absoluteUri }) return UriType.Chapter
        if (mangaUrls.keys.any { absoluteUrl(it) == absoluteUri }) return UriType.Manga
        return UriType.Manga
    }

    override suspend fun getManga(uri: String): SManga? {
        val resolved = runCatching { loaderContext.resolveLink(absoluteUrl(uri)) }.getOrNull() ?: return null
        return mangaToSManga(resolved)
    }

    override suspend fun getChapter(uri: String): SChapter? {
        val resolved = runCatching { loaderContext.resolveLink(absoluteUrl(uri)) }.getOrNull() ?: return null
        val details = runCatching { parser.getDetails(resolved) }.getOrNull() ?: resolved
        val chapters = details.chapters.orEmpty()
        val absoluteUri = absoluteUrl(uri)
        val matchedChapter = chapters.firstOrNull { chapter ->
            val chapterUrl = absoluteUrl(chapter.url)
            chapterUrl == absoluteUri || chapterUrl == uri ||
                uri.endsWith(chapter.url) || chapter.url.endsWith(uri)
        }
        return matchedChapter?.let(::chapterToSChapter)
    }

    override fun headersBuilder(): Headers.Builder {
        val builder = parser.getRequestHeaders().newBuilder()
        if (builder.get("User-Agent") == null) {
            builder.add("User-Agent", network.defaultUserAgentProvider())
        }

        val configuredDomain = parser.domain.trim().trimEnd('/')
        if (configuredDomain.isNotEmpty()) {
            val origin = if (configuredDomain.startsWith("http://") || configuredDomain.startsWith("https://")) {
                configuredDomain
            } else {
                "https://$configuredDomain"
            }
            if (builder.get("Referer") == null) {
                builder.add("Referer", "$origin/")
            }
            if (builder.get("Origin") == null) {
                builder.add("Origin", origin)
            }
        }
        return builder
    }

    override fun imageRequest(page: Page): Request = GET(page.imageUrl!!, headers)

    override suspend fun getPopularManga(page: Int): MangasPage {
        val sortOrder = SortOrder.POPULARITY.takeIf { it in parser.availableSortOrders }
            ?: parser.availableSortOrders.firstOrNull()
            ?: SortOrder.POPULARITY
        val manga = parser.getList(offsetFor(page), sortOrder, MangaListFilter.EMPTY)
        observePageSize(manga.size)
        return MangasPage(manga.map(::mangaToSManga), manga.isNotEmpty())
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val sortOrder = SortOrder.UPDATED.takeIf { it in parser.availableSortOrders }
            ?: parser.availableSortOrders.firstOrNull()
            ?: SortOrder.UPDATED
        val manga = parser.getList(offsetFor(page), sortOrder, MangaListFilter.EMPTY)
        observePageSize(manga.size)
        return MangasPage(manga.map(::mangaToSManga), manga.isNotEmpty())
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val mangaFilter = mangaFilter(query, filters)
        val sortOrder = sortOrder(filters, SortOrder.RELEVANCE)
        val manga = parser.getList(offsetFor(page), sortOrder, mangaFilter)
        observePageSize(manga.size)
        return MangasPage(manga.map(::mangaToSManga), manga.isNotEmpty())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val sourceManga = mangaFromSManga(manga)
        val details = if (fetchDetails || fetchChapters) parser.getDetails(sourceManga) else null
        val updatedManga = mangaToSManga(if (fetchDetails) details ?: sourceManga else sourceManga)
        val chapterList = if (fetchChapters) {
            details?.chapters.orEmpty().asReversed().map(::chapterToSChapter)
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, chapterList)
    }

    override suspend fun getImageUrl(page: Page): String = page.imageUrl ?: parser.getPageUrl(
        MangaPage(0, page.url, null, parser.source),
    )

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val sourceChapter = chapterFromSChapter(chapter)
        return parser.getPages(sourceChapter).mapIndexed { index, mangaPage ->
            val pageUrl = parser.getPageUrl(mangaPage)
            Page(index, mangaPage.url, pageUrl)
        }
    }

    override fun getFilterList(): FilterList {
        val options = cachedFilterOptions
        val filters = mutableListOf<Filter<*>>()

        val sortOrders = parser.availableSortOrders.toList()
        if (sortOrders.isNotEmpty()) {
            val hasDirections = sortOrders.any { it.name.endsWith("_ASC") || it.name.endsWith("_DESC") }
            if (hasDirections) {
                filters += object : Filter.Sort(
                    "Sort",
                    sortOrders.map { it.name }.toTypedArray(),
                ) {}
            } else {
                filters += object : Filter.Select<SortOrder>(
                    "Sort",
                    sortOrders.toTypedArray(),
                ) {}
            }
        }
        if (parser.filterCapabilities.isAuthorSearchSupported) {
            filters += object : Filter.Text("Author") {}
        }

        val locales = options?.availableLocales.orEmpty()
            .sortedBy { it.getDisplayName(Locale.getDefault()) }
        if (locales.isNotEmpty()) {
            val localeNames = buildList {
                add("All")
                locales.forEach { locale ->
                    add(locale.getDisplayName(Locale.getDefault()).ifBlank { locale.language })
                }
            }.toTypedArray()
            filters += object : Filter.Select<String>("Language", localeNames) {}
            if (parser.filterCapabilities.isOriginalLocaleSupported) {
                filters += object : Filter.Select<String>("Original Language", localeNames) {}
            }
        }

        fun enumFilterGroup(name: String, values: List<String>): Filter.Group<Filter<*>>? {
            if (values.isEmpty()) return null
            return object : Filter.Group<Filter<*>>(
                name,
                values.map { value -> object : Filter.CheckBox(value) {} },
            ) {}
        }

        enumFilterGroup(
            "Status",
            options?.availableStates.orEmpty().map { it.name }.sorted(),
        )?.let(filters::add)

        val tagFilters = options?.availableTags.orEmpty().map { tag ->
            if (parser.filterCapabilities.isTagsExclusionSupported) {
                object : Filter.TriState(tag.title) {}
            } else {
                object : Filter.CheckBox(tag.title) {}
            }
        }
        if (tagFilters.isNotEmpty()) {
            filters += object : Filter.Group<Filter<*>>("Genres", tagFilters) {}
        }

        enumFilterGroup(
            "Content Rating",
            options?.availableContentRating.orEmpty().map { it.name }.sorted(),
        )?.let(filters::add)
        enumFilterGroup(
            "Content Type",
            options?.availableContentTypes.orEmpty().map { it.name }.sorted(),
        )?.let(filters::add)
        enumFilterGroup(
            "Demographics",
            options?.availableDemographics.orEmpty().map { it.name }.sorted(),
        )?.let(filters::add)

        if (parser.filterCapabilities.isYearSupported) {
            filters += object : Filter.Text("Year") {}
        }
        if (parser.filterCapabilities.isYearRangeSupported) {
            filters += object : Filter.Text("Year From") {}
            filters += object : Filter.Text("Year To") {}
        }
        return FilterList(filters)
    }

    private suspend fun getFilterOptionsCached(): MangaListFilterOptions? {
        cachedFilterOptions?.let { return it }
        return filterOptionsMutex.withLock {
            cachedFilterOptions?.let { return@withLock it }

            val timeoutMs = 15_000L
            val options = runCatching {
                withTimeout(timeoutMs) {
                    withContext(Dispatchers.IO) {
                        parser.getFilterOptions()
                    }
                }
            }.getOrNull()
            cachedFilterOptions = options
            options
        }
    }

    private suspend fun mangaFilter(query: String, filters: FilterList): MangaListFilter {
        var author: String? = null
        var locale: Locale? = null
        var originalLocale: Locale? = null
        var year = YEAR_UNKNOWN
        var yearFrom = YEAR_UNKNOWN
        var yearTo = YEAR_UNKNOWN
        val tags = mutableSetOf<MangaTag>()
        val tagsExclude = mutableSetOf<MangaTag>()
        val states = mutableSetOf<MangaState>()
        val contentRatings = mutableSetOf<ContentRating>()
        val types = mutableSetOf<ContentType>()
        val demographics = mutableSetOf<Demographic>()
        val options = getFilterOptionsCached()
        if (
            query.isNotBlank() &&
            !parser.filterCapabilities.isSearchWithFiltersSupported
        ) {
            return MangaListFilter(
                query = if (parser.filterCapabilities.isSearchSupported) query.ifBlank { null } else null,
            )
        }
        fun consumeFilter(filter: Filter<*>) {
            when (filter) {
                is Filter.Select<*> -> {
                    val locales = options?.availableLocales.orEmpty()
                        .sortedBy { it.getDisplayName(Locale.getDefault()) }
                    when (filter.name) {
                        "Language" -> if (filter.state > 0) {
                            locale = locales.elementAtOrNull(filter.state - 1)
                        }
                        "Original Language" -> if (filter.state > 0) {
                            originalLocale = locales.elementAtOrNull(filter.state - 1)
                        }
                    }
                }
                is Filter.Text -> when (filter.name) {
                    "Author" -> if (parser.filterCapabilities.isAuthorSearchSupported) {
                        author = filter.state.ifBlank { null }
                    }
                    "Year" -> if (parser.filterCapabilities.isYearSupported) {
                        year = filter.state.toIntOrNull() ?: YEAR_UNKNOWN
                    }
                    "Year From" -> if (parser.filterCapabilities.isYearRangeSupported) {
                        yearFrom = filter.state.toIntOrNull() ?: YEAR_UNKNOWN
                    }
                    "Year To" -> if (parser.filterCapabilities.isYearRangeSupported) {
                        yearTo = filter.state.toIntOrNull() ?: YEAR_UNKNOWN
                    }
                }
                is Filter.CheckBox -> if (filter.state) {
                    if (parser.filterCapabilities.isMultipleTagsSupported || tags.isEmpty()) {
                        options?.availableTags?.firstOrNull { it.title == filter.name }?.let(tags::add)
                    }
                    options?.availableStates?.firstOrNull { it.name == filter.name }?.let(states::add)
                    options?.availableContentRating?.firstOrNull { it.name == filter.name }?.let(contentRatings::add)
                    options?.availableContentTypes?.firstOrNull { it.name == filter.name }?.let(types::add)
                    options?.availableDemographics?.firstOrNull { it.name == filter.name }?.let(demographics::add)
                }
                is Filter.TriState -> {
                    if (parser.filterCapabilities.isTagsExclusionSupported) {
                        options?.availableTags?.firstOrNull { it.title == filter.name }?.let { tag ->
                            when {
                                filter.isIncluded() -> if (
                                    parser.filterCapabilities.isMultipleTagsSupported || tags.isEmpty()
                                ) {
                                    tags.add(tag)
                                }
                                filter.isExcluded() -> if (
                                    parser.filterCapabilities.isMultipleTagsSupported || tagsExclude.isEmpty()
                                ) {
                                    tagsExclude.add(tag)
                                }
                            }
                        }
                    }
                }
                is Filter.Group<*> ->
                    filter.state
                        .filterIsInstance<Filter<*>>()
                        .forEach(::consumeFilter)
                else -> Unit
            }
        }
        filters.forEach(::consumeFilter)
        return MangaListFilter(
            query = if (parser.filterCapabilities.isSearchSupported) query.ifBlank { null } else null,
            tags = tags,
            tagsExclude = tagsExclude,
            locale = locale,
            originalLocale = originalLocale,
            states = states,
            contentRating = contentRatings,
            types = types,
            demographics = demographics,
            year = year,
            yearFrom = yearFrom,
            yearTo = yearTo,
            author = author,
        )
    }

    private fun sortOrder(filters: FilterList, fallback: SortOrder): SortOrder {
        val available = parser.availableSortOrders
        if (available.isEmpty()) return fallback

        filters.filterIsInstance<Filter.Select<*>>()
            .firstOrNull { it.name == "Sort" }
            ?.let { select ->
                val sortSelection = select.values.elementAtOrNull(select.state)
                if (sortSelection is SortOrder) return sortSelection
            }

        val selection = filters.filterIsInstance<Filter.Sort>()
            .firstOrNull()
            ?.state
            ?: return fallback.takeIf { it in available } ?: available.first()

        val selectedName = available.elementAtOrNull(selection.index)?.name ?: return fallback
        val baseName = selectedName.removeSuffix("_ASC").removeSuffix("_DESC")
        val directionalName = if (selection.ascending) {
            listOf("${baseName}_ASC", baseName)
        } else {
            listOf("${baseName}_DESC", baseName)
        }
        directionalName.firstNotNullOfOrNull { name ->
            available.firstOrNull { it.name == name }
        }?.let { return it }
        return fallback.takeIf { it in available } ?: available.first()
    }

    private fun mangaToSManga(manga: Manga): SManga = SManga.create().apply {
        val publicUrl = manga.publicUrl.takeIf { it.isNotBlank() } ?: manga.url
        val absolutePublicUrl = absoluteUrl(publicUrl)
        url = absolutePublicUrl.ifBlank { manga.url }
        mangaUrls[absolutePublicUrl.ifBlank { manga.url }] = manga.url
        mangaUrls[manga.url] = manga.url
        title = manga.title
        thumbnail_url = manga.largeCoverUrl ?: manga.coverUrl
        artist = manga.authors.joinToString().ifBlank { null }
        author = manga.authors.joinToString().ifBlank { null }
        description = manga.description
        genre = manga.tags.joinToString(", ") { it.title }.ifBlank { null }
        status = when (manga.state) {
            MangaState.FINISHED -> SManga.COMPLETED
            MangaState.ONGOING -> SManga.ONGOING
            MangaState.ABANDONED, MangaState.PAUSED, MangaState.RESTRICTED -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        update_strategy = UpdateStrategy.ALWAYS_UPDATE
        initialized = manga.chapters != null
    }

    internal fun chapterToSChapter(chapter: MangaChapter): SChapter = SChapter.create().apply {
        val absoluteChapterUrl = absoluteUrl(chapter.url)
        url = absoluteChapterUrl.ifBlank { chapter.url }
        chapterUrls[chapter.url] = chapter.url
        if (absoluteChapterUrl.isNotBlank()) chapterUrls[absoluteChapterUrl] = chapter.url
        name = chapter.title ?: chapter.numberString() ?: "Chapter"
        chapter_number = chapter.number
        scanlator = chapter.scanlator
        date_upload = chapter.uploadDate
        memo = buildJsonObject {
            chapter.branch?.takeIf { it.isNotBlank() }?.let { put(CHAPTER_BRANCH_KEY, it) }
            put(CHAPTER_VOLUME_KEY, chapter.volume)
        }
    }

    private fun mangaFromSManga(manga: SManga): Manga {
        return Manga(
            id = 0,
            title = manga.title,
            altTitles = emptySet(),
            url = mangaUrls[manga.url] ?: manga.url,
            publicUrl = manga.url,
            rating = -1f,
            contentRating = null,
            coverUrl = manga.thumbnail_url,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            chapters = null,
            source = parser.source,
        )
    }

    private fun chapterFromSChapter(chapter: SChapter): MangaChapter {
        val branch = (chapter.memo[CHAPTER_BRANCH_KEY] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
        val volume = (chapter.memo[CHAPTER_VOLUME_KEY] as? JsonPrimitive)?.intOrNull ?: 0
        return MangaChapter(
            id = 0,
            title = chapter.name,
            number = chapter.chapter_number,
            volume = volume,
            url = chapterUrls[chapter.url] ?: chapter.url,
            scanlator = chapter.scanlator,
            uploadDate = chapter.date_upload,
            branch = branch,
            source = parser.source,
        )
    }

    private val absoluteBaseUrl: String
        get() {
            val configuredDomain = parser.domain.trim().trimEnd('/')
            if (configuredDomain.isEmpty()) return ""
            return if (configuredDomain.startsWith("http://") || configuredDomain.startsWith("https://")) {
                configuredDomain
            } else {
                "https://$configuredDomain"
            }
        }

    private fun absoluteUrl(url: String): String {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return ""
        if (trimmedUrl.startsWith("//")) {
            val scheme = runCatching { URI(absoluteBaseUrl).scheme }.getOrNull() ?: "https"
            return "$scheme:$trimmedUrl"
        }
        return try {
            val uri = URI(trimmedUrl)
            if (uri.isAbsolute) trimmedUrl else URI(absoluteBaseUrl).resolve(uri).toString()
        } catch (_: Exception) {
            trimmedUrl
        }
    }

    private fun isSourceUri(url: String): Boolean {
        val sourceHost = runCatching { URI(absoluteBaseUrl).host }.getOrNull()?.lowercase()
        val uriHost = runCatching { URI(url).host }.getOrNull()?.lowercase()
        return !sourceHost.isNullOrBlank() && sourceHost == uriHost
    }

    private fun observePageSize(resultCount: Int) {
        if ((parser as? PagedMangaParser)?.pageSize != null) return
        if (resultCount > 0) observedPageSize = resultCount
    }

    private fun offsetFor(page: Int): Int {
        val pageSize = (parser as? PagedMangaParser)?.pageSize
            ?.takeIf { it > 0 }
            ?: observedPageSize?.takeIf { it > 0 }
            ?: 20
        return (page.coerceAtLeast(1) - 1) * pageSize
    }
}
