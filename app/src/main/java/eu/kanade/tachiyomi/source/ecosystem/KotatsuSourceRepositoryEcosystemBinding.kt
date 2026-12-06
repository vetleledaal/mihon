package eu.kanade.tachiyomi.source.ecosystem

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.kotatsu.KotatsuSourceRepositoryEcosystem
import eu.kanade.tachiyomi.util.system.WebViewJsEvaluator
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.serialization.json.Json
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@Inject
@ContributesIntoSet(AppScope::class)
class KotatsuSourceRepositoryEcosystemBinding(
    network: NetworkHelper,
    json: Json,
    context: Context,
) : SourceRepositoryEcosystem {
    private val trustedSigningKeys: List<PublicKey> = listOf(
        KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(
                Base64.getDecoder().decode(
                    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEA4WroqfxGfT+ObvS1ZrFVeTv3fV5kpS6j2CofE+USn0HsGaHAe0t70RdjBlNhOEDCyF8c/49w4S2IXQYpU5paA==",
                ),
            ),
        ),
    )
    private val jsEvaluator = SourceRepositoryJsEvaluator { baseUrl, script, timeoutMs ->
        WebViewJsEvaluator(context.applicationContext, network.cookieJar).evaluate(
            baseUrl = baseUrl,
            script = script,
            userAgent = WebViewUtil.getDefaultUserAgent(),
            timeoutMs = timeoutMs,
        )
    }
    private val browserActions: SourceRepositoryBrowserActions = KotatsuBrowserActions(
        context.applicationContext,
        network.cookieJar,
        network.defaultUserAgentProvider(),
    )
    private val delegate = KotatsuSourceRepositoryEcosystem(
        network,
        json,
        context.applicationContext,
        trustedSigningKeys,
        jsEvaluator,
        browserActions,
    )

    override val ecosystemId get() = delegate.ecosystemId
    override val badgeLabel get() = delegate.badgeLabel
    override val defaultIndexUrls get() = delegate.defaultIndexUrls
    override fun accepts(indexUrl: String, manifest: ByteArray?) = delegate.accepts(indexUrl, manifest)
    override suspend fun discover(indexUrl: String) = delegate.discover(indexUrl)
    override fun createSources(
        repository: DiscoveredSourceRepository,
    ): List<Source> = delegate.createSources(repository)
    override fun itemKey(repository: DiscoveredSourceRepository, item: DiscoveredSource) =
        delegate.itemKey(repository, item)
}
