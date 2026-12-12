package com.kitsunescan.feature.editor

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot

internal enum class BrushAccess(@StringRes val reason: Int?) {
    AVAILABLE(null),
    NO_ALIGNED_RESULT(R.string.brush_requires_result),
    CHECKING(R.string.brush_checking_sources),
    UNAVAILABLE(R.string.brush_no_sources)
}

internal fun RenderSnapshot.hasAlignedBrushResult(): Boolean =
    restoration?.let { it.aligned && it.geometryId == geometry.id && it.width == geometry.width && it.height == geometry.height } == true

/** Shared capability gate. Actual readability is checked by the renderer before enabling restore. */
internal fun RenderSnapshot.brushCapability(): BrushAccess {
    if (!hasAlignedBrushResult()) return BrushAccess.NO_ALIGNED_RESULT
    val result = checkNotNull(restoration)
    if (result.whiteBackground?.let { it in 0..255 } == true) return BrushAccess.AVAILABLE
    return if (result.binaryReferenceAssetId != null || result.rgbReferenceAssetId != null) BrushAccess.CHECKING
        else BrushAccess.AVAILABLE
}

@Composable
internal fun brushAccess(snapshot: RenderSnapshot, vm: EditorViewModel): BrushAccess {
    val capability = snapshot.brushCapability()
    if (capability != BrushAccess.CHECKING) return capability
    val result = checkNotNull(snapshot.restoration)
    val key = snapshot.geometry.id to result.id
    val checked by produceState<Pair<Pair<String, String>, BrushAccess>?>(null, vm, key) {
        val access = if (vm.hasReadableBrushReference(snapshot)) BrushAccess.AVAILABLE else BrushAccess.UNAVAILABLE
        value = key to access
    }
    return checked?.takeIf { it.first == key }?.second ?: BrushAccess.CHECKING
}
