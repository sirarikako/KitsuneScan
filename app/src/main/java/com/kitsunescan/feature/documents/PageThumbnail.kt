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

    // Synchronous cache lookup avoids a loading spinner flash when re-entering composition
    // with an unchanged committed revision. When observeHead has not emitted yet (head == null),
    // borrow the last-known committed revision only as a temporary visual source.
    val immediateBitmap = remember(data, page.id, confirmedRevision) {
        if (confirmedRevision != null) {
            data.thumbnails.peek(page.id, confirmedRevision, spec)
                ?: data.thumbnails.peekLastKnown(page.id, spec)?.second
        } else {
            data.thumbnails.peekLastKnown(page.id, spec)?.second
        }
    }

    var loadedRevision by remember(data, page.id) { mutableStateOf<String?>(null) }
    var loadedBitmap by remember(data, page.id) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(data, page.id, confirmedRevision) { mutableStateOf(false) }

    LaunchedEffect(data, page.id, confirmedRevision, confirmedGeneration) {
        val revision = confirmedRevision ?: return@LaunchedEffect
        val generation = confirmedGeneration ?: return@LaunchedEffect
        data.thumbnails.recordConfirmedHead(page.id, revision, generation)
        val cached = data.thumbnails.peek(page.id, revision, spec)
        if (cached != null) {
            loadedRevision = revision
            loadedBitmap = cached
            failed = false
            return@LaunchedEffect
        }
        failed = false
        try {
            val rendered = data.thumbnails.load(page.id, revision, generation, spec) {
                data.renderer.render(data.documents.renderSnapshot(page.id, revision), spec)
            }
            loadedRevision = revision
            loadedBitmap = rendered
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (loadedRevision != revision) {
                loadedBitmap = null
                failed = true
            }
        }
    }

    val displayed = when {
        confirmedRevision != null && loadedRevision == confirmedRevision && loadedBitmap?.isRecycled == false -> loadedBitmap
        immediateBitmap?.isRecycled == false -> immediateBitmap
        loadedBitmap?.isRecycled == false -> loadedBitmap
        else -> null
    }

    val boundsRegistry = if (registerBounds) LocalThumbnailBoundsRegistry.current else null
    val sharedTransition = if (registerBounds) LocalSharedImageTransition.current else null
    val hiddenByOverlay = sharedTransition?.isHidingPage(page.id) == true

    var lastContainerRect by remember(page.id) { mutableStateOf(Rect.Zero) }
    var lastVisible by remember(page.id) { mutableStateOf(false) }
    val targetReadyForClose = confirmedRevision != null && loadedRevision == confirmedRevision && displayed != null
    if (boundsRegistry != null) {
        SideEffect {
            if (lastVisible && !lastContainerRect.isEmpty) {
                val imgRect = displayed?.let { computeFitImageRect(lastContainerRect, it.width, it.height) } ?: Rect.Zero
                val anchor = ThumbnailAnchor(
                    pageId = page.id,
                    revisionId = confirmedRevision ?: loadedRevision,
                    bitmap = displayed,
                    containerRect = lastContainerRect,
                    imageRect = imgRect,
                    visible = true,
                    confirmed = targetReadyForClose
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
                            (flight.sourceRevisionId == null || confirmedRevision == flight.sourceRevisionId)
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
                                revisionId = confirmedRevision ?: loadedRevision,
                                bitmap = displayed,
                                containerRect = container,
                                imageRect = imgRect,
                                visible = visible,
                                confirmed = targetReadyForClose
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
                                        (flight.sourceRevisionId == null || confirmedRevision == flight.sourceRevisionId)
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
            } else if (failed) {
                Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
    }
}
