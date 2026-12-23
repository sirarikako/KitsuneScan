package com.kitsunescan.feature.settings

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
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*

/** The official sample pairs a surface page with surfaceContainer for an idle row.
 * With 1.5.0's no-argument factory the page and idle rows otherwise render identically. */
@Composable
internal fun settingsSegmentColors(): ListItemColors {
    val container = MaterialTheme.colorScheme.surfaceContainer
    val idle = ListItemDefaults.segmentedColors()
    // Selection belongs to the radio/switch, not to a second highlighted surface.
    return ListItemDefaults.segmentedColors(
        containerColor = container, disabledContainerColor = container, selectedContainerColor = container,
        selectedContentColor = idle.contentColor,
        selectedSupportingContentColor = idle.supportingContentColor,
        selectedOverlineContentColor = idle.overlineContentColor,
        selectedLeadingContentColor = idle.leadingContentColor,
        selectedTrailingContentColor = idle.trailingContentColor
    )
}

/** Build from the visible rows, not enum ordinals: conditions can change either end of a group. */
internal class SettingsRows {
    internal val items = mutableListOf<@Composable ListItemShapes.() -> Unit>()

    fun item(content: @Composable ListItemShapes.() -> Unit) {
        items.add(content)
    }

    // Preserve separate focus, editing and drag targets within one non-clickable segment.
    fun fields(content: @Composable ColumnScope.() -> Unit) = item {
        Surface(shape = shape, color = settingsSegmentColors().containerColor) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
internal fun SettingsSection(
    title: String? = null, radioGroup: Boolean = false, rows: SettingsRows.() -> Unit
) {
    val visible = SettingsRows().apply(rows).items
    if (visible.isEmpty()) return
    if (title == null) Spacer(Modifier.height(ScanSpacing.page)) else SettingsGroup(title)
    val modifier = if (radioGroup) Modifier.selectableGroup() else Modifier
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        visible.forEachIndexed { index, render ->
            val position = ListItemDefaults.segmentedShapes(index = index, count = visible.size)
            // Keep the positional outline at rest, and M3's transient press/focus shapes.
            render(position.copy(selectedShape = position.shape))
        }
    }
}

@Composable
internal fun ListItemShapes.SettingsLink(
    title: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    summary: String? = null, icon: ScanIcon? = null, trailingIcon: ScanIcon = ScanIcon.NEXT
) {
    val support: (@Composable () -> Unit)? = if (summary == null) null else { { Text(summary) } }
    val leading: (@Composable () -> Unit)? = if (icon == null) null else { { ScanGlyph(icon) } }
    SegmentedListItem(
        verticalAlignment = Alignment.CenterVertically,
        onClick = onClick, shapes = this, colors = settingsSegmentColors(),
        modifier = modifier.fillMaxWidth().semantics { role = Role.Button },
        leadingContent = leading, trailingContent = { ScanGlyph(trailingIcon) },
        supportingContent = support
    ) { Text(title) }
}

/** A (radio dialog) and B2 (anchored list menu). The task sheets own their separate B1 control. */
@Composable
internal fun <T> ListItemShapes.SettingsChoice(
    title: String,
    values: List<T>,
    current: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    tag: String,
    dialog: Boolean = false,
    description: (@Composable (T) -> String)? = null,
    icon: ScanIcon? = null,
    choiceTag: String = tag,
    hint: String? = null
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val select: (T) -> Unit = { value ->
        open = false
        if (value != current) onSelect(value)
    }
    val leading: (@Composable () -> Unit)? = if (icon == null) null else { { ScanGlyph(icon) } }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val anchorWidth = maxWidth
        SegmentedListItem(
            verticalAlignment = Alignment.CenterVertically,
            onClick = { open = true }, shapes = this@SettingsChoice, colors = settingsSegmentColors(),
            supportingContent = {
                Column {
                    Text(label(current))
                    if (hint != null) Text(hint)
                }
            },
            leadingContent = leading,
            trailingContent = { ScanGlyph(ScanIcon.EXPAND_MORE) },
            modifier = Modifier.fillMaxWidth().testTag(tag).semantics { role = Role.Button }
        ) { Text(title) }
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
            // The inset row itself is the anchor. Let M3 choose above/below and wrap long labels.
            DropdownMenu(expanded = open, onDismissRequest = { open = false },
                modifier = Modifier.widthIn(max = anchorWidth).testTag("$tag-menu")) {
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
    if (inset) {
        SettingsSection(radioGroup = true) {
            values.forEach { value ->
                item {
                    val active = enabled(value)
                    val support: (@Composable () -> Unit)? =
                        if (description == null) null else { { Text(description(value)) } }
                    SegmentedListItem(
                        verticalAlignment = Alignment.CenterVertically,
                        selected = current == value, onClick = { onSelect(value) }, shapes = this, colors = settingsSegmentColors(),
                        enabled = active, modifier = Modifier.fillMaxWidth().testTag("$tag-$value")
                            .semantics { role = Role.RadioButton },
                        trailingContent = { RadioButton(current == value, onClick = null, enabled = active) },
                        supportingContent = support
                    ) { Text(label(value)) }
                }
            }
        }
        return
    }
    Column(Modifier.selectableGroup()) {
        values.forEach { value ->
            val active = enabled(value)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("$tag-$value")
                    .selectable(current == value, enabled = active, role = Role.RadioButton,
                        onClick = { onSelect(value) })
                    .padding(vertical = ScanSpacing.small),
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

// Model details remain outside the segmented settings pages.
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
internal fun ListItemShapes.SegmentedToggle(
    title: String, checked: Boolean, onChange: (Boolean) -> Unit, tag: String,
    summary: String? = null, enabled: Boolean = true
) {
    val support: (@Composable () -> Unit)? = if (summary == null) null else { { Text(summary) } }
    SegmentedListItem(
        verticalAlignment = Alignment.CenterVertically,
        checked = checked, onCheckedChange = onChange, enabled = enabled, shapes = this, colors = settingsSegmentColors(),
        supportingContent = support,
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { role = Role.Switch }
    ) { Text(title) }
}

@Composable
internal fun SettingsSlider(
    title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, tag: String,
    format: (Float) -> String, enabled: Boolean = true,
    onPreview: ((Float?) -> Unit)? = null, onCommit: (Float) -> Unit
) {
    // A rejected or normalized write may not emit anything. Own a value only during the drag.
    var pending by remember(value) { mutableStateOf<Float?>(null) }
    val displayed = pending ?: value
    Column(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(format(displayed), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = displayed, onValueChange = { pending = it; onPreview?.invoke(it) }, valueRange = range, steps = steps,
            enabled = enabled, onValueChangeFinished = {
                val requested = pending
                pending = null
                onPreview?.invoke(null)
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
