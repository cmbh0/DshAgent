package com.simplechat.app.ui.skills

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.simplechat.app.R
import com.simplechat.app.data.Res
import com.simplechat.app.data.userMessage
import com.simplechat.app.skill.SkillManifest
import com.simplechat.app.skill.SkillPackage
import com.simplechat.app.skill.SkillStore
import com.simplechat.app.ui.settings.SettingsDialogActions
import com.simplechat.app.ui.settings.SettingsDialogFrame
import com.simplechat.app.ui.settings.SettingsTextAction
import com.simplechat.app.ui.theme.LocalChatColors
import kotlinx.coroutines.launch

/** 两个入口共享预览和确认流程。版本号不一定遵守 semver，明确列出现有版本而不猜新旧。 */
@Composable
internal fun SkillReviewDialog(
    pkg: SkillPackage,
    onDismiss: () -> Unit,
    onFinished: (String) -> Unit,
) {
    val colors = LocalChatColors.current
    val scope = rememberCoroutineScope()
    var busy by remember(pkg) { mutableStateOf(false) }
    val existing = remember(pkg) {
        val ids = pkg.skills.map { it.id }.toSet()
        SkillStore.skills.value.filter { it.id in ids }.associateBy { it.id }
    }
    SettingsDialogFrame(
        title = stringResource(R.string.plugin_review_title),
        onDismiss = { if (!busy) onDismiss() },
    ) {
        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.plugin_review_notice),
                style = MaterialTheme.typography.bodySmall,
                color = colors.processText,
            )
            Text(
                text = pkg.sourceHost?.let { stringResource(R.string.plugin_source_host, it) }
                    ?: stringResource(R.string.plugin_local_file),
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = stringResource(if (pkg.checked) R.string.plugin_hash_checked else R.string.plugin_hash_unverified),
                style = MaterialTheme.typography.labelSmall,
                color = colors.processText,
            )
            SelectionContainer {
                Text(pkg.sha256, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
            }
            pkg.skills.forEach { skill ->
                HorizontalDivider(color = colors.divider)
                val manifest = skill.manifest
                Text(
                    text = listOf(manifest.name.ifBlank { skill.id }, manifest.version).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.plugin_contents, skill.id, skill.files.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.processText,
                )
                existing[skill.id]?.let { old ->
                    Text(
                        text = stringResource(R.string.plugin_replaces, old.name, old.version.ifBlank { "?" }),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.danger,
                    )
                }
                SkillManifestDetails(manifest, skill.hasScripts)
            }
        }
        SettingsDialogActions {
            SettingsTextAction(text = stringResource(R.string.action_cancel), enabled = !busy, onClick = onDismiss)
            SettingsTextAction(
                text = stringResource(
                    when {
                        busy -> R.string.market_installing
                        existing.isNotEmpty() -> R.string.plugin_replace
                        else -> R.string.market_install
                    },
                ),
                primary = existing.isEmpty(),
                destructive = existing.isNotEmpty(),
                enabled = !busy,
                onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            val outcome = SkillStore.install(pkg, existing.keys)
                            onFinished(
                                outcome.fold(
                                    onSuccess = { Res.get(R.string.plugin_installed_disabled, it.size) },
                                    onFailure = { Res.get(R.string.market_install_failed, it.userMessage()) },
                                ),
                            )
                        }
                    }
                },
            )
        }
    }
}

/** 仅以纯文本展示，不在预览时渲染远程图片或执行包内操作。 */
@Composable
internal fun SkillManifestDetails(manifest: SkillManifest, hasScripts: Boolean) {
    val colors = LocalChatColors.current
    val details = listOfNotNull(
        manifest.description.takeIf { it.isNotBlank() },
        listOf(manifest.author, manifest.license).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null },
        manifest.compatibility.takeIf { it.isNotBlank() }?.let { stringResource(R.string.plugin_compatibility, it) },
        manifest.allowedTools.takeIf { it.isNotBlank() }?.let { stringResource(R.string.plugin_tools, it) },
        if (hasScripts) stringResource(R.string.plugin_scripts) else null,
    )
    if (details.isNotEmpty()) {
        Text(details.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = colors.processText)
    }
    if (manifest.body.isBlank()) return
    var expanded by remember(manifest) { mutableStateOf(false) }
    SettingsTextAction(
        text = stringResource(if (expanded) R.string.plugin_hide_body else R.string.plugin_show_body),
        primary = true,
        compact = true,
        onClick = { expanded = !expanded },
    )
    if (expanded) {
        val pages = remember(manifest) { manifest.body.chunked(2500) }
        var page by remember(manifest) { mutableStateOf(0) }
        if (pages.size > 1) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SettingsTextAction(text = "‹", enabled = page > 0, onClick = { page-- })
                Text("${page + 1} / ${pages.size}", modifier = Modifier.padding(top = 8.dp))
                SettingsTextAction(text = "›", enabled = page < pages.lastIndex, onClick = { page++ })
            }
        }
        SelectionContainer {
            Text(pages[page], style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}
