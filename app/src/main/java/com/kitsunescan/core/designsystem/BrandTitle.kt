package com.kitsunescan.core.designsystem

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kitsunescan.R

private val BrandMarkerFontFamily = FontFamily(
    Font(R.font.brand_marker_gothic, FontWeight.Normal),
    Font(R.font.brand_marker_gothic, FontWeight.Medium),
    Font(R.font.brand_marker_gothic, FontWeight.SemiBold),
    Font(R.font.brand_marker_gothic, FontWeight.Bold)
)

/** Returns the character length of the brand prefix to accent with primary color + highlighter band. */
internal fun brandHighlightLength(title: String): Int = when {
    title.startsWith("冬狐") -> 2
    title.startsWith("Kitsune") -> 7
    else -> 0
}

/**
 * Shared home and About brand title using the subsetted LXGW Marker Gothic typeface,
 * duotone semantic coloring (primary prefix + onSurface suffix), and a subtle highlighter band beneath the prefix.
 */
@Composable
fun BrandTitle(
    title: String,
    localized: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current.copy(fontSize = if (localized) 22.5.sp else 22.sp),
    maxLines: Int = 1
) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalScanDark.current
    val highlightEnd = remember(title) { brandHighlightLength(title) }
    val styled = remember(title, highlightEnd, colors.primary, colors.onSurface) {
        buildAnnotatedString {
            if (highlightEnd > 0 && highlightEnd <= title.length) {
                withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.SemiBold)) {
                    append(title.substring(0, highlightEnd))
                }
                withStyle(SpanStyle(color = colors.onSurface)) {
                    append(title.substring(highlightEnd))
                }
            } else {
                withStyle(SpanStyle(color = colors.onSurface)) {
                    append(title)
                }
            }
        }
    }

    var layoutResult by remember(title) { mutableStateOf<TextLayoutResult?>(null) }
    val bandColor = colors.primary.copy(alpha = if (dark) 0.26f else 0.18f)

    Text(
        text = styled,
        style = style.copy(
            fontFamily = BrandMarkerFontFamily,
            fontWeight = FontWeight.Medium,
            letterSpacing = if (localized) 1.sp else 0.sp
        ),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layoutResult = it },
        modifier = modifier.drawBehind {
            val layout = layoutResult ?: return@drawBehind
            if (highlightEnd <= 0 || layout.lineCount <= 0) return@drawBehind
            for (line in 0 until layout.lineCount) {
                val startIndex = layout.getLineStart(line)
                if (startIndex >= highlightEnd) break
                val endIndex = minOf(highlightEnd, layout.getLineEnd(line, visibleEnd = true)) - 1
                if (endIndex < startIndex) continue

                val firstBox = layout.getBoundingBox(startIndex)
                val lastBox = layout.getBoundingBox(endIndex)
                val padStart = 1.dp.toPx()
                val padEnd = 1.dp.toPx()
                val left = (minOf(firstBox.left, lastBox.left) - padStart).coerceAtLeast(0f)
                val right = (maxOf(firstBox.right, lastBox.right) + padEnd).coerceAtMost(size.width)
                if (right <= left) continue

                val textHeight = (maxOf(firstBox.bottom, lastBox.bottom) - minOf(firstBox.top, lastBox.top))
                    .coerceAtLeast(1f)
                val bandHeight = (textHeight * 0.16f).coerceIn(3.dp.toPx(), 5.dp.toPx())
                val baseline = layout.getLineBaseline(line)
                val bandTop = (baseline - bandHeight * 0.35f)
                    .coerceIn(0f, (size.height - bandHeight).coerceAtLeast(0f))
                val radius = bandHeight / 2f

                drawRoundRect(
                    color = bandColor,
                    topLeft = Offset(left, bandTop),
                    size = Size(right - left, bandHeight),
                    cornerRadius = CornerRadius(radius, radius)
                )
            }
        }
    )
}
