package eu.kanade.domain.source.interactor

import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.source.local.LocalSource

class EnabledSourceLanguageTest {

    private fun source(id: Long, lang: String, name: String = "Source $id") = Source(
        id = id,
        lang = lang,
        name = name,
        supportsLatest = true,
        isStub = false,
    )

    @Test
    fun `enabled languages filter native and external sources together`() = runTest {
        val preferences = SourcePreferences(InMemoryPreferenceStore())
        preferences.enabledLanguages.set(setOf("en"))

        val repository = mockk<SourceRepository>()
        every { repository.getSources() } returns flowOf(
            listOf(
                source(1, "en", "Native English"),
                source(2, "ja", "External Japanese"),
                source(LocalSource.ID, "en", "Local"),
            ),
        )

        val result = GetEnabledSources(repository, preferences).subscribe().first()

        result.map { it.id }.shouldContainExactly(LocalSource.ID, 1)
    }

    @Test
    fun `language groups include native and external sources and prefer enabled languages`() = runTest {
        val preferences = SourcePreferences(InMemoryPreferenceStore())
        preferences.enabledLanguages.set(setOf("ja"))

        val repository = mockk<SourceRepository>()
        every { repository.getSources() } returns flowOf(
            listOf(
                source(1, "en", "Native English"),
                source(2, "ja", "External Japanese"),
                source(3, "zh-CN", "External Chinese"),
            ),
        )

        val result = GetLanguagesWithSources(repository, preferences).subscribe().first()

        result.keys.toList().take(1).single() shouldBe "ja"
        result.getValue("en").map { it.id }.shouldContainExactly(1)
        result.getValue("ja").map { it.id }.shouldContainExactly(2)
        result.getValue("zh-CN").map { it.id }.shouldContainExactly(3)
    }
}
