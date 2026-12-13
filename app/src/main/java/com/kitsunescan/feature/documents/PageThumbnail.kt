package com.kitsunescan.feature.documents

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.imaging.PageThumbnailCache
import com.kitsunescan.core.imaging.ThumbnailVisual
import kotlinx.coroutines.CancellationException

@Composable
internal fun PageThumbnail(
    data: ScanData,
    page: PageRow,
    modifier: Modifier,
    imageModifier: Modifier = Modifier,
    registerBounds: Boolean = false
) {
    val spec = PageThumbnailCache.DEFAULT_SPEC
    val head by remember(data, page.id) { data.documents.observeHead(page.id) }.collectAsStateWithLifecycle(null)
    val confirmedRevision = head?.revisionId
    val confirmedGeneration = head?.generation

    // Synchronous cache lookup binds every bitmap to its true revision identity via ThumbnailVisual.
    // A last-known visual carries confirmed == false and its own older revisionId so it never
    // masquerades as a newer confirmed revision.
    val immediateVisual = remember(data, page.id, confirmedRevision, confirmedGeneration) {
        if (confirmedRevision != null) {
            data.thumbnails.peekVisual(page.id, confirmedRevision, confirmedGeneration, spec)
                ?: data.thumbnails.peekLastKnownVisual(page.id, spec)
        } else {
            data.thumbnails.peekLastKnownVisual(page.id, spec)
        }
    }

    var loadedVisual by remember(data, page.id) { mutableStateOf<ThumbnailVisual?>(null) }
    var failedRevision by remember(data, page.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(data, page.id, confirmedRevision, confirmedGeneration) {
        val revision = confirmedRevision ?: return@LaunchedEffect
        val generation = confirmedGeneration ?: return@LaunchedEffect
        data.thumbnails.recordConfirmedHead(page.id, revision, generation)
        val cached = data.thumbnails.peekVisual(page.id, revision, generation, spec)
        if (cached != null) {
            loadedVisual = cached
            failedRevision = null
            return@LaunchedEffect
        }
        failedRevision = null
        try {
            val rendered = data.thumbnails.load(page.id, revision, generation, spec) {
                data.renderer.render(data.documents.renderSnapshot(page.id, revision), spec)
            }
            loadedVisual = ThumbnailVisual(
                pageId = page.id,
                revisionId = revision,
                generation = generation,
                spec = spec,
                bitmap = rendered,
                confirmed = true
            )
            failedRevision = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (loadedVisual?.revisionId != revision) {
                loadedVisual = null
                failedRevision = revision
            }
        } catch (_: OutOfMemoryError) {
            if (loadedVisual?.revisionId != revision) {
                loadedVisual = null
                failedRevision = revision
            }
        }
    }

    val loadFailed = confirmedRevision != null && failedRevision == confirmedRevision
    // When loading the latest confirmed revision has explicitly failed, do NOT fall back indefinitely
    // to a stale last-known bitmap; surface the explicit failure state instead.
    val displayedVisual = when {
        loadFailed -> null
        confirmedRevision != null &&
            loadedVisual?.revisionId == confirmedRevision &&
            loadedVisual?.bitmap?.isRecycled == false -> loadedVisual
        immediateVisual?.bitmap?.isRecycled == false -> immediateVisual
        loadedVisual?.bitmap?.isRecycled == false -> loadedVisual
        else -> null
    }
    val displayed = displayedVisual?.bitmap

    val boundsRegistry = if (registerBounds) LocalThumbnailBoundsRegistry.current else null
    val sharedTransition = if (registerBounds) LocalSharedImageTransition.current else null
    val hiddenByOverlay = sharedTransition?.isHidingPage(page.id) == true

    var lastContainerRect by remember(page.id) { mutableStateOf(Rect.Zero) }
    var lastVisible by remember(page.id) { mutableStateOf(false) }
    val targetReadyForClose = confirmedRevision != null &&
        displayedVisual != null &&
        displayedVisual.confirmed &&
        displayedVisual.revisionId == confirmedRevision
    if (boundsRegistry != null) {
        SideEffect {
            if (lastVisible && !lastContainerRect.isEmpty) {
                val imgRect = displayed?.let { computeFitImageRect(lastContainerRect, it.width, it.height) } ?: Rect.Zero
                val anchor = ThumbnailAnchor(
                    pageId = page.id,
                    revisionId = displayedVisual?.revisionId,
                    bitmap = displayed,
                    containerRect = lastContainerRect,
                    imageRect = imgRect,
                    visible = true,
                    confirmed = displayedVisual?.confirmed == true
                )
                boundsRegistry.update(anchor)
                val flight = sharedTransition?.activeFlight
                if (flight != null && flight.direction == SharedImageDirection.CLOSE && flight.pageId == page.id) {
                    val targetRect = anchor.targetRectForAspect(flight.sourceWidth, flight.sourceHeight)
                    sharedTransition.updateCloseTarget(
                        pageId = page.id,
                        targetRect = targetRect,
                        anchorEpoch = boundsRegistry.currentEpoch,
                        targetThumbnailReady = targetReadyForClose &&
                            (flight.sourceRevisionId == null || displayedVisual.revisionId == flight.sourceRevisionId)
                    )
                }
            }
        }
    }

    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(6.dp)
                .then(
                    if (boundsRegistry != null) {
                        Modifier.onGloballyPositioned { coords ->
                            val container = Rect(
                                coords.positionInRoot(),
                                Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                            )
                            val clipped = coords.boundsInRoot()
                            val visible = !clipped.isEmpty && clipped.width >= 1f && clipped.height >= 1f
                            lastContainerRect = container
                            lastVisible = visible
                            val imgRect = displayed?.let { computeFitImageRect(container, it.width, it.height) } ?: Rect.Zero
                            val anchor = ThumbnailAnchor(
                                pageId = page.id,
                                revisionId = displayedVisual?.revisionId,
                                bitmap = displayed,
                                containerRect = container,
                                imageRect = imgRect,
                                visible = visible,
                                confirmed = displayedVisual?.confirmed == true
                            )
                            boundsRegistry.update(anchor)
                            val flight = sharedTransition?.activeFlight
                            if (visible && flight != null && flight.direction == SharedImageDirection.CLOSE && flight.pageId == page.id) {
                                val targetRect = anchor.targetRectForAspect(flight.sourceWidth, flight.sourceHeight)
                                sharedTransition.updateCloseTarget(
                                    pageId = page.id,
                                    targetRect = targetRect,
                                    anchorEpoch = boundsRegistry.currentEpoch,
                                    targetThumbnailReady = targetReadyForClose &&
                                        (flight.sourceRevisionId == null || displayedVisual?.revisionId == flight.sourceRevisionId)
                                )
                            }
                        }
                    } else Modifier
                ),
            contentAlignment = Alignment.Center
        ) {
            if (displayed != null) {
                Image(
                    bitmap = displayed.asImageBitmap(),
                    contentDescription = stringResource(R.string.preview),
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = if (hiddenByOverlay) 0f else 1f }
                        .then(imageModifier),
                    contentScale = ContentScale.Fit
                )
            } else if (loadFailed) {
                Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
    }
}
