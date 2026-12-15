package com.kitsunescan.core.designsystem

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.kitsunescan.R

object ScanSpacing {
    val small = 8.dp
    val grid = 12.dp
    val page = 16.dp
    val section = 24.dp
    val touch = 48.dp
}

enum class ScanIcon(@DrawableRes val drawable: Int) {
    BACK(R.drawable.ic_scan_back),
    CHECK(R.drawable.ic_scan_check),
    COMPARE(R.drawable.ic_scan_compare),
    PREVIEW_ORIGINAL(R.drawable.ic_scan_preview_original),
    ERASER(R.drawable.ic_scan_eraser),
    SETTINGS(R.drawable.ic_scan_settings),
    ADD(R.drawable.ic_scan_add),
    SCAN(R.drawable.ic_scan_scan),
    IMAGES(R.drawable.ic_scan_images),
    CAMERA(R.drawable.ic_scan_camera),
    PDF(R.drawable.ic_scan_pdf),
    CROP(R.drawable.ic_scan_crop),
    ADJUST(R.drawable.ic_scan_adjust),
    PALETTE(R.drawable.ic_scan_palette),
    AI(R.drawable.ic_scan_ai),
    UNDO(R.drawable.ic_scan_undo),
    REDO(R.drawable.ic_scan_redo),
    RESET(R.drawable.ic_scan_reset),
    RESTORE_RANGE(R.drawable.ic_scan_restore_range),
    ROTATE(R.drawable.ic_scan_rotate),
    ROTATE_LEFT(R.drawable.ic_scan_rotate_left),
    FLIP(R.drawable.ic_scan_flip),
    PERSPECTIVE(R.drawable.ic_scan_perspective),
    UP(R.drawable.ic_scan_up),
    EXPAND_MORE(R.drawable.ic_scan_expand_more),
    PREVIOUS(R.drawable.ic_scan_previous),
    NEXT(R.drawable.ic_scan_next),
    PRINT(R.drawable.ic_scan_print),
    EXPORT(R.drawable.ic_scan_export),
    SHARE(R.drawable.ic_scan_share),
    LANGUAGE(R.drawable.ic_scan_language),
    INFO(R.drawable.ic_scan_info),
    SORT(R.drawable.ic_scan_sort),
    GRID(R.drawable.ic_scan_grid),
    LIST(R.drawable.ic_scan_list),
    SEARCH(R.drawable.ic_scan_search),
    MORE(R.drawable.ic_scan_more),
    CLOSE(R.drawable.ic_scan_close),
    DELETE(R.drawable.ic_scan_delete),
    DRAG(R.drawable.ic_scan_drag),
    BOOKMARK(R.drawable.ic_scan_bookmark);
}

@Composable
fun ScanGlyph(icon: ScanIcon, description: String? = null, tint: Color = LocalContentColor.current) {
    Icon(painterResource(icon.drawable), contentDescription = description, modifier = Modifier.size(24.dp), tint = tint)
}

@Composable
fun ScanIconButton(icon: ScanIcon, description: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors()) {
    IconButton(onClick = onClick, modifier = modifier.sizeIn(minWidth = ScanSpacing.touch, minHeight = ScanSpacing.touch),
        enabled = enabled, colors = colors) { ScanGlyph(icon, description) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanTopBar(title: @Composable () -> Unit, navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(title = title, navigationIcon = navigationIcon, actions = actions)
}

/** Shared equal-width icon/label tool, with explicit selection semantics for editor modes. */
@Composable
fun ScanTool(
    icon: ScanIcon,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean? = null,
    iconTint: Color? = null,
    compactLabel: String? = null,
    onDisabledClick: (() -> Unit)? = null
) {
    val currentDisabledClick by rememberUpdatedState(onDisabledClick)
    val disabledTap = if (!enabled && selected == null && onDisabledClick != null) {
        Modifier.pointerInput(Unit) {
            detectTapGestures(onTap = { currentDisabledClick?.invoke() })
        }
    } else Modifier
    val action = if (selected == null) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick).then(disabledTap)
    } else {
        Modifier.selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
    }
    val highlighted = selected == true
    Surface(modifier = modifier.heightIn(min = 72.dp).then(action),
        shape = MaterialTheme.shapes.medium,
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = if (!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
            else if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant) {
        val verticalPadding = if (compactLabel == null) 8.dp else 4.dp
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = verticalPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
            ScanGlyph(icon, tint = if (enabled && iconTint != null) iconTint else LocalContentColor.current)
            val style = MaterialTheme.typography.labelMedium
            if (compactLabel == null) {
                Text(label, style = style, textAlign = TextAlign.Center)
            } else {
                // Measure after the icon and padding have taken their space.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val full = rememberTextMeasurer().measure(label, style, constraints = constraints)
                    val compact = full.lineCount > 1 || full.hasVisualOverflow
                    Text(
                        if (compact) compactLabel else label,
                        modifier = Modifier.fillMaxWidth().semantics {
                            if (compact) contentDescription = label
                        },
                        style = style, textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

/** Visual roles for actions in modal dialogs; callers retain control of the action itself. */
enum class ScanDialogActionRole { Primary, Secondary, Neutral, Destructive }

@Composable
fun ScanDialogAction(
    role: ScanDialogActionRole,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    // M3 buttons already reserve minimumInteractiveComponentSize() around the
    // default 40dp visual shape. Do not force the visible capsule to 48dp.
    when (role) {
        ScanDialogActionRole.Primary -> Button(onClick, modifier, enabled = enabled, content = content)
        ScanDialogActionRole.Secondary -> OutlinedButton(onClick, modifier, enabled = enabled, content = content)
        ScanDialogActionRole.Neutral -> TextButton(onClick, modifier, enabled = enabled, content = content)
        ScanDialogActionRole.Destructive -> TextButton(
            onClick = onClick, modifier = modifier, enabled = enabled,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            content = content
        )
    }
}

/** Horizontal: destructive to primary. Stacked: primary to destructive, equal full width. */
@Composable
fun ScanDialogActionRow(content: @Composable () -> Unit) {
    // Allow all actions to remain reachable on very short screens as well.
    Layout(content = content, modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            measurables, constraints ->
        val gap = ScanSpacing.small.roundToPx()
        val spacing = gap * (measurables.size - 1).coerceAtLeast(0)
        // Intrinsic queries select the arrangement before the one permitted measurement
        // of each child. Never measure the same Measurable twice in a layout pass.
        val naturalWidths = measurables.map {
            maxOf(it.maxIntrinsicWidth(Constraints.Infinity), ScanSpacing.touch.roundToPx())
        }
        val naturalWidth = naturalWidths.sumOf { it.toLong() } + spacing
        val stacked = constraints.hasBoundedWidth && naturalWidth > constraints.maxWidth
        val width = if (stacked) constraints.maxWidth else
            naturalWidth.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                .coerceIn(constraints.minWidth, constraints.maxWidth)
        val children = measurables.map {
            it.measure(
                if (stacked) Constraints.fixedWidth(width)
                else Constraints(maxWidth = width)
            )
        }
        val rowWidth = children.sumOf { it.width } + spacing
        val contentHeight = if (stacked) children.sumOf { it.height } + spacing
            else children.maxOfOrNull { it.height } ?: 0
        val height = contentHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            if (stacked) {
                var y = 0
                children.asReversed().forEach { child ->
                    child.placeRelative(0, y)
                    y += child.height + gap
                }
            } else {
                var x = (width - rowWidth).coerceAtLeast(0)
                children.forEach { child ->
                    child.placeRelative(x, (height - child.height) / 2)
                    x += child.width + gap
                }
            }
        }
    }
}

@Composable
fun ScanDialog(onDismissRequest: () -> Unit, title: @Composable () -> Unit,
    text: (@Composable () -> Unit)? = null, confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null) {
    AlertDialog(onDismissRequest = onDismissRequest, title = title, text = text,
        confirmButton = confirmButton, dismissButton = dismissButton)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanSheet(
    onDismissRequest: () -> Unit,
    skipPartiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = skipPartiallyExpanded)
    ModalBottomSheet(onDismissRequest = onDismissRequest, sheetState = sheetState, content = content)
}

@Composable
fun SettingsGroup(title: String) {
    Text(title, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(start = ScanSpacing.page, end = ScanSpacing.page,
            top = ScanSpacing.section, bottom = ScanSpacing.small))
}

@Composable
fun SettingsEntry(icon: ScanIcon, title: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    summary: String? = null) {
    val support: (@Composable () -> Unit)? = if (summary == null) null else { { Text(summary) } }
    ListItem(headlineContent = { Text(title) }, supportingContent = support,
        leadingContent = { ScanGlyph(icon) }, trailingContent = { ScanGlyph(ScanIcon.NEXT) },
        modifier = modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick),
        // Inherit the parent container (settings surface or modal sheet).
        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}
