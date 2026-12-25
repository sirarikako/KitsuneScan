package com.kitsunescan.core.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import kotlin.math.roundToInt

/** Retains the search icon anchor across parent content transitions such as drill-downs. */
@Stable
class SearchBarMotionState {
    internal var anchorX by mutableStateOf<Float?>(null)
}

@Composable
fun rememberSearchBarMotionState(): SearchBarMotionState = remember { SearchBarMotionState() }

/** One capsule for the entire transition and the resting field, centered in its header slot. */
@Composable
fun SearchBarMotion(
    open: Boolean,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier,
    capsuleHeight: Dp = 48.dp,
    capsuleTag: String = "",
    state: SearchBarMotionState = rememberSearchBarMotionState(),
    label: String = "Search",
    search: @Composable () -> Unit,
    normal: @Composable (Modifier) -> Unit
) {
    val progress by animateFloatAsState(
        if (open) 1f else 0f, tween(if (open) 300 else 250), label = label
    )
    var containerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var originX by remember { mutableFloatStateOf(0f) }
    val color = MaterialTheme.colorScheme.surfaceContainerHigh
    // Outgoing controls must not receive taps or duplicate actions in accessibility.
    fun layer(active: Boolean) = if (active) Modifier else Modifier
        .clearAndSetSemantics {}
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

    Box(modifier.fillMaxWidth().onGloballyPositioned { containerCoords = it }) {
        if (!open || progress < .4f) {
            Box(layer(!open).graphicsLayer { alpha = (1f - progress / .4f).coerceIn(0f, 1f) }) {
                normal(Modifier.onGloballyPositioned { coords ->
                    val parent = containerCoords
                    state.anchorX = if (parent != null && parent.isAttached && coords.isAttached) {
                        parent.localPositionOf(coords, Offset(coords.size.width / 2f, 0f)).x
                    } else {
                        coords.positionInRoot().x + coords.size.width / 2f
                    }
                })
            }
        }
        if (open || progress > 0f) {
            Box(
                Modifier.fillMaxWidth().then(barModifier),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.fillMaxWidth().height(capsuleHeight).onGloballyPositioned { coords ->
                    val parent = containerCoords
                    originX = if (parent != null && parent.isAttached && coords.isAttached) {
                        parent.localPositionOf(coords, Offset.Zero).x
                    } else {
                        coords.positionInRoot().x
                    }
                }) {
                    // Resize the background alone. Text and touch targets always use the final bounds.
                    Spacer(Modifier.matchParentSize()
                        .layout { measurable, constraints ->
                            val t = progress
                            val w = constraints.maxWidth
                            val h = constraints.maxHeight
                            val d = minOf(40.dp.roundToPx(), w, h)
                            val width = d + ((w - d) * t).roundToInt()
                            val height = d + ((h - d) * t).roundToInt()
                            val start = state.anchorX?.minus(originX) ?: (w / 2f)
                            val x = ((start - d / 2f) * (1f - t)).roundToInt()
                            val capsule = measurable.measure(Constraints.fixed(width, height))
                            layout(w, h) { capsule.place(x, (h - height) / 2) }
                        }
                        .graphicsLayer { alpha = (progress / .35f).coerceIn(0f, 1f) }
                        .background(color, CircleShape)
                        .let { if (capsuleTag.isNotEmpty()) it.testTag(capsuleTag) else it })
                    if (open || progress > .65f) {
                        Box(layer(open).graphicsLayer {
                            alpha = ((progress - .65f) / .35f).coerceIn(0f, 1f)
                        }) { search() }
                    }
                }
            }
        }
    }
}

/** Shared single-line search capsule content centered vertically without tall field padding. */
@Composable
fun ScanSearchBarContent(
    state: TextFieldState,
    focusRequester: FocusRequester,
    onClose: () -> Unit,
    onClear: () -> Unit,
    onSearch: () -> Unit,
    closeTag: String,
    inputTag: String,
    hintTag: String,
    lineTag: String,
    clearTag: String = "",
    enabled: Boolean = true,
    trailing: @Composable (RowScope.() -> Unit)? = null
) {
    val query = state.text.toString()
    val hint = stringResource(R.string.search)
    val style = MaterialTheme.typography.bodyLarge
    Row(
        Modifier.fillMaxSize().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ScanIconButton(
            ScanIcon.BACK,
            stringResource(R.string.back),
            onClose,
            Modifier.testTag(closeTag),
            enabled = enabled
        )
        // Center the line itself. The standard search decoration reserves
        // vertical padding for a taller field and clips text at 48dp.
        BasicTextField(
            state = state,
            enabled = enabled,
            modifier = Modifier.weight(1f).fillMaxHeight()
                .focusRequester(focusRequester).testTag(inputTag)
                .semantics { contentDescription = hint },
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { onSearch() },
            decorator = { inner ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            hint,
                            Modifier.testTag(hintTag).clearAndSetSemantics {},
                            style = style,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(Modifier.fillMaxWidth().testTag(lineTag)) { inner() }
                }
            }
        )
        if (query.isNotEmpty()) {
            ScanIconButton(
                ScanIcon.CLOSE,
                stringResource(R.string.clear_search),
                onClear,
                Modifier.let { if (clearTag.isNotEmpty()) it.testTag(clearTag) else it },
                enabled = enabled
            )
        } else if (trailing == null) {
            Spacer(Modifier.width(12.dp))
        }
        trailing?.invoke(this)
    }
}
