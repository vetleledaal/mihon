package eu.kanade.tachiyomi.source.kotatsu

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSource
import eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceRepository
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystem
import eu.kanade.tachiyomi.source.ecosystem.SourceRepositoryEcosystemRegistry
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.util.Base64

class EcosystemPackageSupportTest {

    @Test
    fun `valid signed envelope payload is parsed`() {
        val payload = """
            {"format":1,"api":1,"version":2,"revision":"abc123","minSdk":21,
             "file":"bundle.zip","size":128,"sha256":"${"0".repeat(64)}",
             "dex":[{"name":"classes.dex","size":64,"sha256":"${"1".repeat(64)}"}]}
        """.trimIndent()
        val root = Json.parseToJsonElement(
            """{"payload":"${Base64.getEncoder().encodeToString(payload.toByteArray())}","signature":"AA=="}""",
        ) as JsonObject

        val parsed = SignedBundleEnvelope.parsePayload(root)

        parsed?.format shouldBe 1
        parsed?.version shouldBe 2
        parsed?.dex?.single()?.name shouldBe "classes.dex"
    }

    private class RegistryFakeEcosystem(
        private val matchesBaseUrl: Boolean = false,
        override val defaultIndexUrls: List<String> = emptyList(),
    ) : SourceRepositoryEcosystem {
        var discoverCount = 0

        override val ecosystemId = "fake"
        override val badgeLabel = ""

        override fun accepts(indexUrl: String, manifest: ByteArray?): Boolean =
            manifest == null && indexUrl.endsWith(".json")

        override suspend fun discover(indexUrl: String): DiscoveredSourceRepository? {
            discoverCount++
            if (!indexUrl.endsWith(".json") && !matchesBaseUrl) return null
            return DiscoveredSourceRepository(
                ecosystemId,
                "https://example.org",
                "https://example.org",
                "",
                emptyList(),
            )
        }

        override fun createSources(repository: DiscoveredSourceRepository): List<Source> = emptyList()

        override fun itemKey(repository: DiscoveredSourceRepository, item: DiscoveredSource): String = item.id
    }

    @Test
    fun `signed envelope without caller supplied keys is rejected`() {
        val payload = """
            {"format":1,"api":1,"version":2,"revision":"abc123","minSdk":21,
             "file":"bundle.zip","size":128,"sha256":"${"0".repeat(64)}",
             "dex":[{"name":"classes.dex","size":64,"sha256":"${"1".repeat(64)}"}]}
        """.trimIndent()
        val root = Json.parseToJsonElement(
            """{"payload":"${Base64.getEncoder().encodeToString(payload.toByteArray())}","signature":"AA=="}""",
        ) as JsonObject
        val parsed = SignedBundleEnvelope.parsePayload(root)!!

        SignedBundleEnvelope.verifyEnvelope(root, parsed, emptyList()) shouldBe false
    }

    @Test
    fun `bundle manifest URL is normalized to bundle base`() {
        normalizeBundleUrl("https://example.org/kotatsu/parsers-v1.json") shouldBe
            "https://example.org/kotatsu"
        normalizeBundleUrl("https://example.org/kotatsu/manifest.json") shouldBe
            "https://example.org/kotatsu"
        normalizeBundleUrl("https://example.org/kotatsu/") shouldBe
            "https://example.org/kotatsu"
    }

    @Test
    fun `blank Kotatsu source locale is normalized to all`() {
        normalizeKotatsuSourceLocale(null) shouldBe "all"
        normalizeKotatsuSourceLocale("") shouldBe "all"
        normalizeKotatsuSourceLocale("  ") shouldBe "all"
        normalizeKotatsuSourceLocale("en") shouldBe "en"
    }

    @Test
    fun `only known Kotatsu repository URL formats are accepted`() {
        isKnownKotatsuRepositoryUrl(
            "https://raw.githubusercontent.com/Kotatsu-Redo/kotatsu-parsers/master/parsers-v1.json",
        ) shouldBe true
        isKnownKotatsuRepositoryUrl(
            "https://github.com/Kotatsu-Redo/kotatsu-parsers/releases/latest/download/parsers-v1.json",
        ) shouldBe true

        isKnownKotatsuRepositoryUrl(
            "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.min.json",
        ) shouldBe
            false
        isKnownKotatsuRepositoryUrl("https://example.org/extensions.pb") shouldBe false
        isKnownKotatsuRepositoryUrl("https://example.org/store.json") shouldBe false
        isKnownKotatsuRepositoryUrl(
            "https://github.com/example/project/releases/latest/download/parsers-v1.json",
        ) shouldBe true
        isKnownKotatsuRepositoryUrl("https://github.com/example/project") shouldBe true
        isKnownKotatsuRepositoryUrl("https://raw.githubusercontent.com/example/project/main") shouldBe true
    }

    @Test
    fun `manifest and archive URLs use their distinct bases`() {
        val baseUrl = "https://example.org/kotatsu"

        manifestUrl(baseUrl) shouldBe "https://example.org/kotatsu/parsers-v1.json"
        archiveUrl(baseUrl, "bundle.zip") shouldBe "https://example.org/kotatsu/bundle.zip"
    }

    @Test
    fun `registry routes explicit json manifest before native fallback`() {
        runBlocking {
            val ecosystem = RegistryFakeEcosystem()
            val registry = SourceRepositoryEcosystemRegistry(setOf(ecosystem))

            registry.resolve("https://example.org/parsers-v1.json", null) shouldBe ecosystem
            registry.discover("https://example.org/parsers-v1.json")?.canonicalUrl shouldBe
                "https://example.org"
            ecosystem.discoverCount shouldBe 1
        }
    }

    @Test
    fun `registry does not probe ecosystems that do not accept a native store`() {
        runBlocking {
            val ecosystem = RegistryFakeEcosystem(matchesBaseUrl = true)
            val registry = SourceRepositoryEcosystemRegistry(setOf(ecosystem))

            registry.resolve("https://example.org/parsers", null) shouldBe null
            registry.discover("https://example.org/parsers") shouldBe null
            ecosystem.discoverCount shouldBe 0
        }
    }

    @Test
    fun `registry discovers ecosystem defaults when no repository is configured`() {
        runBlocking {
            val ecosystem = RegistryFakeEcosystem(
                defaultIndexUrls = listOf("https://example.org/parsers-v1.json"),
            )
            val registry = SourceRepositoryEcosystemRegistry(setOf(ecosystem))

            registry.discoverAll(emptyList()).single().canonicalUrl shouldBe "https://example.org"
            ecosystem.discoverCount shouldBe 1
        }
    }

    @Test
    fun `registry does not add defaults when repositories are configured`() {
        runBlocking {
            val ecosystem = RegistryFakeEcosystem(
                defaultIndexUrls = listOf("https://example.org/default-parsers-v1.json"),
            )
            val registry = SourceRepositoryEcosystemRegistry(setOf(ecosystem))

            registry.discoverAll(listOf("https://example.org/explicit.json"))
            ecosystem.discoverCount shouldBe 1
        }
    }

    @Test
    fun `registry resolves repository ecosystem by id`() {
        val ecosystem = RegistryFakeEcosystem()
        val registry = SourceRepositoryEcosystemRegistry(setOf(ecosystem))

        registry.resolveById("fake") shouldBe ecosystem
        registry.resolveById("unknown") shouldBe null
    }

    @Test
    fun `manifest and base URL normalize to the same bundle base`() {
        normalizeBundleUrl("https://example.org/kotatsu/parsers-v1.json") shouldBe
            "https://example.org/kotatsu"
        normalizeBundleUrl("https://example.org/kotatsu") shouldBe
            "https://example.org/kotatsu"
    }

    @Test
    fun `malformed dex name is rejected`() {
        val payload = """
            {"format":1,"api":1,"version":1,"revision":"r1","minSdk":21,
             "file":"bundle.zip","size":128,"sha256":"${"0".repeat(64)}",
             "dex":[{"name":"../classes.dex","size":64,"sha256":"${"1".repeat(64)}"}]}
        """.trimIndent()
        val root = Json.parseToJsonElement(
            """{"payload":"${Base64.getEncoder().encodeToString(payload.toByteArray())}","signature":"AA=="}""",
        ) as JsonObject

        SignedBundleEnvelope.parsePayload(root) shouldBe null
    }
}
