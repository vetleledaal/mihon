package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TrailingWidgetBuffer
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionsViewModel
import eu.kanade.tachiyomi.util.system.LocaleHelper
import mihon.core.navigation.BrowseSourceRoute
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.SourcePreferencesRoute
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Settings
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

@Composable
fun ExternalSourceDetailsScreen(key: String, sourceId: Long) {
    val viewModel = metroViewModel<ExtensionsViewModel>()
    val localNavigator = LocalNavigator.current
    val uriHandler = LocalUriHandler.current
    val items by viewModel.externalSourceItems.collectAsStateWithLifecycle()
    val item = items.firstOrNull { it.key == key && it.sourceId == sourceId }
    val incognito by viewModel.isExternalSourceIncognito(key).collectAsStateWithLifecycle(initialValue = false)

    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.label_extension_info),
                navigateUp = localNavigator::pop,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        if (item == null) {
            LoadingScreen(Modifier.padding(paddingValues))
            return@Scaffold
        }

        ScrollbarLazyColumn(contentPadding = paddingValues) {
            item(key = "header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(modifier = Modifier.size(112.dp), contentAlignment = Alignment.Center) {
                        AsyncImage(
                            model = item.iconUrl,
                            contentDescription = null,
                            modifier = Modifier.size(112.dp),
                        )
                    }
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = MaterialTheme.padding.small),
                    )
                    item.storeName?.takeIf { it.isNotBlank() }?.let { storeName ->
                        Text(
                            text = storeName,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable(enabled = item.repositoryPageUrl != null) {
                                    item.repositoryPageUrl?.let(uriHandler::openUri)
                                }
                                .padding(MaterialTheme.padding.extraSmall),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = MaterialTheme.padding.small),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        DetailInfo(item.version ?: "—", stringResource(MR.strings.ext_info_version))
                        DetailInfo(
                            LocaleHelper.getSourceDisplayName(
                                LocaleHelper.normalizeExternalLanguage(item.lang) ?: item.lang,
                                androidx.compose.ui.platform.LocalContext.current,
                            ),
                            stringResource(MR.strings.ext_info_language),
                        )
                        if (item.contentWarning !=
                            eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceContentWarning.SAFE
                        ) {
                            DetailInfo(
                                if (item.contentWarning ==
                                    eu.kanade.tachiyomi.source.ecosystem.DiscoveredSourceContentWarning.NSFW
                                ) {
                                    "18+"
                                } else {
                                    "Mixed"
                                },
                                stringResource(MR.strings.ext_info_warning),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = MaterialTheme.padding.small),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
                    ) {
                        androidx.compose.material3.OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (item.isInstalled) {
                                    viewModel.uninstallExternalSource(item)
                                } else {
                                    viewModel.installExternalSource(item)
                                }
                                localNavigator.pop()
                            },
                        ) {
                            Text(
                                if (item.isInstalled) {
                                    stringResource(MR.strings.ext_uninstall)
                                } else {
                                    stringResource(MR.strings.ext_install)
                                },
                            )
                        }
                        androidx.compose.material3.Button(
                            modifier = Modifier.weight(1f),
                            onClick = { localNavigator.push(SourcePreferencesRoute(sourceId)) },
                        ) {
                            Text(stringResource(MR.strings.label_settings))
                        }
                    }
                }
            }

            item(key = "source") {
                TextPreferenceWidget(
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.small),
                    title = item.name,
                    subtitle = LocaleHelper.getSourceDisplayName(
                        LocaleHelper.normalizeExternalLanguage(item.lang) ?: item.lang,
                        androidx.compose.ui.platform.LocalContext.current,
                    ),
                    widget = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { localNavigator.push(SourcePreferencesRoute(sourceId)) }) {
                                Icon(MaterialSymbols.Rounded.Settings, contentDescription = null)
                            }
                            Switch(
                                checked = item.isInstalled,
                                onCheckedChange = null,
                                modifier = Modifier.padding(start = TrailingWidgetBuffer),
                            )
                        }
                    },
                    onPreferenceClick = { localNavigator.push(BrowseSourceRoute(sourceId, null)) },
                )
            }

            item(key = "incognito") {
                TextPreferenceWidget(
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.small),
                    title = stringResource(MR.strings.pref_incognito_mode),
                    subtitle = stringResource(MR.strings.pref_incognito_mode_extension_summary),
                    widget = {
                        Switch(
                            checked = incognito,
                            onCheckedChange = { viewModel.toggleExternalSourceIncognito(key, it) },
                            modifier = Modifier.padding(start = TrailingWidgetBuffer),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun DetailInfo(primaryText: String, secondaryText: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(primaryText, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
        Text(
            secondaryText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
        )
    }
}
