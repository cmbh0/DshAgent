package com.simplechat.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.simplechat.app.R
import com.simplechat.app.data.StoredSettings
import com.simplechat.app.net.ProviderHeaders
import com.simplechat.app.ui.common.AppIcons
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class HeaderDraft(name: String = "", value: String = "") {
    var name by mutableStateOf(name)
    var value by mutableStateOf(value)
    var revealed by mutableStateOf(false)
}

@Composable
internal fun ApiHeadersDialog(
    stored: StoredSettings,
    onDismiss: () -> Unit,
    onSave: suspend (StoredSettings, Map<String, String>) -> Boolean,
) {
    val snapshot = remember { stored }
    val profile = snapshot.activeProfile
    // 不用 rememberSaveable：系统保存的 Activity 状态不能包含请求头明文。
    val rows = remember(profile?.id) {
        mutableStateListOf<HeaderDraft>().apply {
            profile?.headers?.values.orEmpty().forEach { (name, value) -> add(HeaderDraft(name, value)) }
            if (isEmpty()) add(HeaderDraft())
        }
    }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val entries = rows.map { it.name to it.value }
    val invalid = ProviderHeaders.validate(entries)
    SettingsDialogFrame(
        title = stringResource(R.string.api_headers),
        onDismiss = { if (!saving) onDismiss() },
    ) {
        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsHint(stringResource(R.string.api_headers_hint))
            if (snapshot.headerOrigin == null) {
                SettingsHint(stringResource(R.string.api_headers_need_url), tone = SettingsTone.Warning)
            } else if (snapshot.headersPaused) {
                SettingsHint(
                    stringResource(R.string.api_headers_new_origin, snapshot.headerOrigin.orEmpty()),
                    tone = SettingsTone.Warning,
                )
            }
            if (profile?.headers?.unreadable == true) {
                SettingsHint(stringResource(R.string.api_headers_locked), tone = SettingsTone.Warning)
            }
            rows.forEachIndexed { index, row ->
                key(row) {
                    Spacer(Modifier.size(2.dp))
                    SettingsField(
                        value = row.name, onValueChange = { if (!saving) row.name = it },
                        placeholder = stringResource(R.string.api_header_name), mono = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        trailing = {
                            SettingsFieldButton(AppIcons.Trash, stringResource(R.string.action_delete)) {
                                if (!saving) rows.remove(row)
                            }
                        },
                    )
                    SettingsField(
                        value = row.value, onValueChange = { if (!saving) row.value = it },
                        placeholder = stringResource(R.string.api_header_value), mono = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (row.revealed) VisualTransformation.None
                            else PasswordVisualTransformation(),
                        trailing = {
                            SettingsFieldButton(
                                icon = if (row.revealed) AppIcons.EyeOff else AppIcons.Eye,
                                contentDescription = stringResource(
                                    if (row.revealed) R.string.action_hide_secret else R.string.action_show_secret,
                                ),
                                onClick = { row.revealed = !row.revealed },
                            )
                        },
                    )
                    if (invalid != null && invalid.index == index) {
                        val reason = when (invalid.problem) {
                            ProviderHeaders.Problem.NAME -> R.string.api_header_invalid_name
                            ProviderHeaders.Problem.RESERVED -> R.string.api_header_reserved
                            ProviderHeaders.Problem.DUPLICATE -> R.string.api_header_duplicate
                            ProviderHeaders.Problem.VALUE -> R.string.api_header_invalid_value
                            ProviderHeaders.Problem.SIZE -> R.string.api_headers_too_large
                        }
                        SettingsHint(stringResource(reason), tone = SettingsTone.Warning)
                    }
                }
            }
            SettingsTextAction(
                text = stringResource(R.string.mcp_add_header),
                onClick = { rows.add(HeaderDraft()) }, primary = true,
                enabled = !saving && rows.size < ProviderHeaders.MAX_COUNT,
            )
            if (saveFailed) {
                SettingsHint(stringResource(R.string.api_headers_failed), tone = SettingsTone.Danger)
            }
        }
        SettingsDialogActions {
            SettingsTextAction(stringResource(R.string.action_cancel), onDismiss, enabled = !saving)
            SettingsTextAction(
                text = stringResource(R.string.action_save), primary = true,
                enabled = !saving && invalid == null && (snapshot.headerOrigin != null || entries.isEmpty()),
                onClick = {
                    saving = true
                    scope.launch {
                        val saved = try {
                            withContext(Dispatchers.IO) { onSave(snapshot, entries.toMap()) }
                        } catch (_: IOException) {
                            false
                        }
                        saving = false
                        saveFailed = !saved
                        if (saved) onDismiss()
                    }
                },
            )
        }
    }
}

@Composable
internal fun ApiPreviewDialog(stored: StoredSettings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sample = stringResource(R.string.api_preview_sample)
    val preview = remember(stored, sample) { apiRequestPreview(stored, sample) }
    val title = stringResource(R.string.api_preview)
    SettingsDialogFrame(title = title, onDismiss = onDismiss) {
        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (preview == null) {
                SettingsHint(stringResource(R.string.api_preview_unavailable), tone = SettingsTone.Warning)
            } else {
                SettingsHint(stringResource(R.string.api_preview_hint))
                SelectionContainer {
                    Text(
                        text = preview,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        SettingsDialogActions {
            if (preview != null) {
                SettingsTextAction(
                    text = stringResource(R.string.action_copy),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText(title, preview))
                        Toast.makeText(context, R.string.md_copied, Toast.LENGTH_SHORT).show()
                    },
                )
            }
            SettingsTextAction(stringResource(R.string.action_close), onDismiss, primary = true)
        }
    }
}
