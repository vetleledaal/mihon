package eu.kanade.tachiyomi.source.ecosystem

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

class ExternalFaviconProviderTest {

    @Test
    fun `host is normalized and provider URL contains only host`() {
        ExternalFaviconProvider.normalizeHost("HTTPS://Example.COM:8443/manga/path") shouldBe "example.com"
        val url = ExternalFaviconProvider.url("https://Example.COM/manga/path")
        url shouldBe "https://icons.duckduckgo.com/ip3/example.com.ico"
        url.contains("/manga/") shouldBe false
    }

    @Test
    fun `encoded host uses only host-safe ASCII without URL encoder`() {
        val url = ExternalFaviconProvider.url("https://bücher.example/manga/path")

        url shouldBe "https://icons.duckduckgo.com/ip3/xn--bcher-kva.example.ico"
        url.contains("+") shouldBe false
        url.contains("manga") shouldBe false
    }

    @Test
    fun `cache key includes source id and normalized host`() {
        ExternalFaviconProvider.cacheKey(1234L, "https://Example.COM/path") shouldBe
            "external-favicon;1234;example.com"
    }

    @Test
    fun `resolver never uses the source path`() {
        val resolver = SourceIconResolver()
        val url = resolver.resolve("https://example.com/manga/path")

        url shouldBe "https://icons.duckduckgo.com/ip3/example.com.ico"
        url?.contains("example.com/manga") shouldBe false
    }

    @Test
    fun `positive and negative TTLs are distinct`() {
        ExternalFaviconProvider.POSITIVE_TTL_MILLIS shouldBe 30L * 24 * 60 * 60 * 1000
        ExternalFaviconProvider.NEGATIVE_TTL_MILLIS shouldBe 60L * 60 * 1000
        ExternalFaviconProvider.POSITIVE_TTL_MILLIS shouldNotBe ExternalFaviconProvider.NEGATIVE_TTL_MILLIS
    }
}
