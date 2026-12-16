package com.kitsunescan.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*

/** A (radio dialog) and B2 (anchored list menu). The task sheets own their separate B1 control. */
@Composable
internal fun <T> SettingsChoice(
    title: String,
    values: List<T>,
    current: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    tag: String,
    dialog: Boolean = false,
    description: (@Composable (T) -> String)? = null,
    icon: ScanIcon? = null,
    choiceTag: String = tag
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val select: (T) -> Unit = { value ->
        open = false
        if (value != current) onSelect(value)
    }
    val leading: (@Composable () -> Unit)? = if (icon == null) null else { { ScanGlyph(icon) } }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(label(current)) },
            leadingContent = leading,
            trailingContent = { ScanGlyph(ScanIcon.EXPAND_MORE) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Button) { open = true }
        )
        if (dialog) {
            if (open) ScanDialog(
                onDismissRequest = { open = false },
                title = { Text(title) },
                text = {
                    SettingsRadioGroup(values, current, label, select, choiceTag, description = description,
                        inset = false)
                },
                confirmButton = {
                    ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { open = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            )
        } else {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                values.forEach { value ->
                    DropdownMenuItem(
                        text = { Text(label(value)) },
                        trailingIcon = { if (current == value) ScanGlyph(ScanIcon.CHECK) },
                        onClick = { select(value) },
                        modifier = Modifier.heightIn(min = ScanSpacing.touch).testTag("$choiceTag-$value")
                            .semantics { selected = current == value }
                    )
                }
            }
        }
    }
}

/** Shared radio semantics for A and dedicated C pages. */
@Composable
internal fun <T> SettingsRadioGroup(
    values: List<T>,
    current: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    tag: String,
    description: (@Composable (T) -> String)? = null,
    enabled: (T) -> Boolean = { true },
    inset: Boolean = true
) {
    Column(Modifier.selectableGroup()) {
        values.forEach { value ->
            val active = enabled(value)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("$tag-$value")
                    .selectable(current == value, enabled = active, role = Role.RadioButton,
                        onClick = { onSelect(value) })
                    .padding(horizontal = if (inset) ScanSpacing.page else 0.dp, vertical = ScanSpacing.small),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.page)
            ) {
                RadioButton(selected = current == value, onClick = null, enabled = active)
                Column(Modifier.weight(1f)) {
                    Text(label(value), style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (active) 1f else 0.38f))
                    if (description != null) Text(description(value), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun SettingsToggle(
    title: String, checked: Boolean, onChange: (Boolean) -> Unit, tag: String,
    summary: String? = null, enabled: Boolean = true
) {
    val support: (@Composable () -> Unit)? = if (summary == null) null else { { Text(summary) } }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = support,
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
    )
}

@Composable
internal fun SettingsSlider(
    title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, tag: String,
    format: (Float) -> String, enabled: Boolean = true, onCommit: (Float) -> Unit
) {
    // A rejected or normalized write may not emit anything. Own a value only during the drag.
    var pending by remember(value) { mutableStateOf<Float?>(null) }
    val displayed = pending ?: value
    Column(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(format(displayed), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = displayed, onValueChange = { pending = it }, valueRange = range, steps = steps,
            enabled = enabled, onValueChangeFinished = {
                val requested = pending
                pending = null
                if (requested != null && requested != value) onCommit(requested)
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = ScanSpacing.touch).testTag(tag))
    }
}

@Composable
internal fun SettingsReset(label: String, scope: String, tag: String, onReset: () -> Unit) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { confirm = true },
        modifier = Modifier.padding(horizontal = ScanSpacing.small).heightIn(min = ScanSpacing.touch).testTag(tag)) {
        Text(label)
    }
    if (confirm) ScanDialog(
        onDismissRequest = { confirm = false },
        title = { Text(label) },
        text = { Text(scope) },
        confirmButton = {
            ScanDialogAction(ScanDialogActionRole.Destructive, onClick = {
                confirm = false
                onReset()
            }, modifier = Modifier.testTag("$tag-confirm")) { Text(label) }
        },
        dismissButton = {
            ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { confirm = false },
                modifier = Modifier.testTag("$tag-cancel")) { Text(stringResource(R.string.cancel)) }
        }
    )
}
