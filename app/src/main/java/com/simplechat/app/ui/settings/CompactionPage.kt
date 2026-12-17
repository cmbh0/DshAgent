package com.simplechat.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simplechat.app.R
import com.simplechat.app.data.CompactionSettings
import com.simplechat.app.data.HistoryRetention
import com.simplechat.app.data.StoredSettings
import com.simplechat.app.data.SummarySection
import com.simplechat.app.net.ModelCatalog
import com.simplechat.app.net.ModelResolver
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.ui.chat.ContextSummary
import com.simplechat.app.ui.common.AppSlider
import com.simplechat.app.ui.common.AppSwitch
import kotlin.math.roundToInt

internal fun ratioLabel(ratio: Float): String =
    ratio.toString().toBigDecimal().movePointRight(2).stripTrailingZeros().toPlainString()

@Composable
internal fun CompactionPage(
    stored: StoredSettings,
    onEdit: ((CompactionSettings) -> CompactionSettings) -> Unit,
    onRetention: (Int?, Int?) -> Unit,
) {
    val options = stored.compaction
    val focus = LocalFocusManager.current
    val profile = stored.activeProfile?.name.orEmpty().ifBlank { stored.modelId.ifBlank { stored.providerId } }
    val kind = ProviderKind.entries.find { it.name == stored.providerId } ?: ProviderKind.CUSTOM
    val base = ModelResolver.contextWindowFor(
        ModelCatalog.find(kind, stored.modelId), options.presetId, options.contextTokens,
    )
    SettingsSectionLabel(stringResource(R.string.tuning_profile, profile))
    SettingsCard {
        SummaryNumber(stringResource(R.string.settings_context), (base / 1024.0).toString(), "K", decimal = true) { n ->
            if (n * 1024 !in 4096.0..4_000_000.0) return@SummaryNumber false
            onEdit { it.copy(presetId = "CUSTOM", contextTokens = (n * 1024).roundToInt()) }
            true
        }
        SummaryNumber(
            stringResource(R.string.tuning_max_window), (options.maxWindowTokens / 1024.0).toString(), "K",
            decimal = true,
        ) { n ->
            if (n * 1024 !in 4096.0..4_000_000.0) return@SummaryNumber false
            onEdit { it.copy(maxWindowTokens = (n * 1024).roundToInt()) }
            true
        }
        SummarySwitch(stringResource(R.string.tuning_max_mode), options.maxWindowEnabled) { checked ->
            onEdit { it.copy(maxWindowEnabled = checked) }
        }
    }
    SettingsHint(stringResource(R.string.tuning_window_hint), Modifier.padding(vertical = 8.dp))

    SettingsSectionLabel(stringResource(R.string.vector_title))
    SettingsCard {
        SummaryText(stringResource(R.string.vector_model), options.embeddingModel, "text-embedding-3-small") { model ->
            onEdit { it.copy(embeddingModel = model.trim()) }
        }
        stored.profiles.forEach { profile ->
            SummarySwitch(
                profile.name.ifBlank { profile.baseUrl.ifBlank { profile.providerId } },
                options.embeddingProfileId == profile.id,
            ) { checked ->
                onEdit { it.copy(embeddingProfileId = if (checked) profile.id else "") }
            }
        }
    }
    SettingsHint(stringResource(R.string.vector_notice), Modifier.padding(vertical = 8.dp))

    SettingsSectionLabel(stringResource(R.string.tuning_compact_group))
    SettingsCard {
        SummarySwitch(stringResource(R.string.settings_auto_compact), options.enabled) { checked ->
            onEdit { it.copy(enabled = checked) }
        }
        SummaryNumber(
            stringResource(R.string.tuning_ratio), ratioLabel(options.ratio), "%",
            enabled = options.enabled, decimal = true, slider = 1f..99f,
        ) { n ->
            val ratio = (n / 100).toFloat()
            if (ratio <= 0f || ratio >= 1f) return@SummaryNumber false
            onEdit { it.copy(ratio = ratio) }
            true
        }
        SummarySwitch(stringResource(R.string.tuning_compact_by_count), options.byCount, options.enabled) { checked ->
            onEdit { it.copy(byCount = checked) }
        }
        SummaryNumber(
            stringResource(R.string.tuning_compact_count), options.count.toString(),
            stringResource(R.string.tuning_count_unit), enabled = options.enabled && options.byCount,
            slider = 1f..200f,
        ) { n ->
            if (n !in 1.0..Int.MAX_VALUE.toDouble()) return@SummaryNumber false
            onEdit { it.copy(count = n.toInt()) }
            true
        }
        SummarySwitch(stringResource(R.string.tuning_compact_chunked), options.chunked) { checked ->
            onEdit { it.copy(chunked = checked) }
        }
    }
    SettingsHint(stringResource(R.string.tuning_compact_hint), Modifier.padding(vertical = 8.dp))

    SettingsSectionLabel(stringResource(R.string.tuning_structure))
    SettingsCard {
        SummaryText(
            stringResource(R.string.tuning_compact_rules), options.rules,
            stringResource(R.string.tuning_compact_rules_placeholder), multiline = true,
        ) { value -> onEdit { it.copy(rules = value) } }
        val defaults = ContextSummary.defaultSections()
        defaults.forEach { (id, default) ->
            key(id) {
                val section = options.sections[id] ?: SummarySection()
                var expanded by remember { mutableStateOf(false) }
                SettingsRow(
                    title = section.title.ifBlank { default.title },
                    value = stringResource(if (expanded) R.string.process_collapse else R.string.process_expand),
                    onClick = { expanded = !expanded },
                    trailing = {
                        AppSwitch(checked = section.enabled, onCheckedChange = { checked ->
                            onEdit { it.withSection(id) { item -> item.copy(enabled = checked) } }
                        })
                    },
                )
                if (expanded) {
                    SummaryText(stringResource(R.string.tuning_section_title), section.title, default.title) { title ->
                        onEdit { it.withSection(id) { item -> item.copy(title = title) } }
                    }
                    SummaryText(
                        stringResource(R.string.tuning_section_instruction), section.instruction,
                        default.instruction, multiline = true,
                    ) { text ->
                        onEdit { it.withSection(id) { item -> item.copy(instruction = text) } }
                    }
                    SettingsRow(
                        title = stringResource(R.string.tuning_reset_section),
                        onClick = {
                            focus.clearFocus()
                            onEdit { it.withSection(id) { SummarySection() } }
                        },
                    )
                }
            }
        }
        SummarySwitch(ContextSummary.reviewHeader(), options.reviewEnabled) { checked ->
            onEdit { it.copy(reviewEnabled = checked) }
        }
        if (options.reviewEnabled) {
            SummaryText(
                stringResource(R.string.tuning_review_title), options.reviewTitle, ContextSummary.reviewHeader(),
            ) { title -> onEdit { it.copy(reviewTitle = title) } }
        }
        Spacer(Modifier.size(12.dp))
    }
    SettingsHint(stringResource(R.string.tuning_structure_hint), Modifier.padding(vertical = 8.dp))

    SettingsSectionLabel(stringResource(R.string.tuning_history))
    SettingsCard {
        SummaryNumber(stringResource(R.string.tuning_history_images), stored.retention.imageTurns.toString()) { n ->
            if (n !in 0.0..Int.MAX_VALUE.toDouble()) return@SummaryNumber false
            onRetention(n.toInt(), null)
            true
        }
        SummaryNumber(stringResource(R.string.tuning_history_media), stored.retention.mediaTurns.toString()) { n ->
            if (n !in 0.0..Int.MAX_VALUE.toDouble()) return@SummaryNumber false
            onRetention(null, n.toInt())
            true
        }
        SettingsRow(
            title = stringResource(R.string.tuning_history_reset),
            onClick = {
                focus.clearFocus()
                onRetention(HistoryRetention().imageTurns, HistoryRetention().mediaTurns)
            },
        )
    }
    SettingsHint(stringResource(R.string.tuning_history_hint), Modifier.padding(vertical = 8.dp))
    Spacer(Modifier.size(24.dp))
}

@Composable
private fun SummarySwitch(title: String, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    SettingsRow(
        title = title,
        enabled = enabled,
        onClick = { change(!checked) },
        trailing = { AppSwitch(checked = checked, enabled = enabled, onCheckedChange = change) },
    )
}

/** 编辑时保留输入法状态；失焦后回到最后一个通过校验的值。 */
@Composable
private fun SummaryNumber(
    label: String,
    value: String,
    unit: String = "",
    enabled: Boolean = true,
    decimal: Boolean = false,
    slider: ClosedFloatingPointRange<Float>? = null,
    save: (Double) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(value) }
    var invalid by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(value, focused) {
        if (!focused) {
            draft = value
            invalid = false
        }
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        OutlinedTextField(
            label = { Text(label) },
            suffix = { Text(unit) },
            value = draft,
            onValueChange = { input ->
                val clean = input.replace(',', '.')
                if (clean.length <= 16 && clean.all { it.isDigit() || (decimal && it == '.') }) {
                    draft = input
                    invalid = clean.toDoubleOrNull()?.let(save) != true
                }
            },
            enabled = enabled,
            isError = invalid,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        )
        if (slider != null) {
            AppSlider(
                value = (draft.replace(',', '.').toFloatOrNull() ?: value.toFloat()).coerceIn(slider),
                valueRange = slider,
                enabled = enabled,
                onValueChange = {
                    draft = it.roundToInt().toString()
                    invalid = false
                },
                onValueChangeFinished = {
                    draft.toDoubleOrNull()?.let(save)
                    focus.clearFocus()
                },
            )
        }
    }
}

@Composable
private fun SummaryText(
    label: String,
    value: String,
    placeholder: String,
    multiline: Boolean = false,
    change: (String) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(value) }
    LaunchedEffect(value, focused) { if (!focused) draft = value }
    OutlinedTextField(
        value = draft,
        onValueChange = {
            draft = it
            change(it)
        },
        label = { Text(label) },
        placeholder = { Text(placeholder, maxLines = if (multiline) 5 else 1) },
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        maxLines = if (multiline) 8 else 1,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
            .onFocusChanged { focused = it.isFocused },
    )
}
