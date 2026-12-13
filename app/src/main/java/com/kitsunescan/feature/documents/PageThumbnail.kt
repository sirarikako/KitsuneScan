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
import androidx.compose.ui.draw.drawWithContent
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
    val knownHead = data.thumbnails.confirmedHead(page.id)
    val displayed = displayedVisual?.bitmap?.takeUnless {
        knownHead != null && knownHead.revisionId != displayedVisual.revisionId &&
            knownHead.generation >= (displayedVisual.generation ?: -1L)
    }

    val boundsRegistry = if (registerBounds) LocalThumbnailBoundsRegistry.current else null
    val sharedTransition = if (registerBounds) LocalSharedImageTransition.current else null
    val hiddenByOverlay = sharedTransition?.isHidingPage(page.id) == true

    val epoch = boundsRegistry?.currentEpoch ?: 0L
    val observed = sharedTransition?.activeFlight?.takeIf {
        it.direction == SharedImageDirection.CLOSE && it.pageId == page.id && it.documentId == page.documentId
    }
    // A retained cell must actually be placed again after the return. Never stamp
    // coordinates remembered before navigation with the new epoch.
    var measured by remember(page.id, epoch) { mutableStateOf<Rect?>(null) }
    DisposableEffect(boundsRegistry, page.id, epoch) {
        onDispose { boundsRegistry?.remove(page.id) }
    }
    DisposableEffect(observed?.nonce) {
        onDispose {
            if (observed != null) sharedTransition.markDegraded(observed.nonce)
        }
    }
    val container = measured
    if (boundsRegistry != null && container != null) {
        SideEffect {
            val confirmed = displayed != null && displayedVisual.confirmed && confirmedRevision == displayedVisual.revisionId &&
                displayedVisual.generation == confirmedGeneration
            val imgRect = displayed?.let { computeFitImageRect(container, it.width, it.height) } ?: Rect.Zero
            val anchor = ThumbnailAnchor(page.id, displayedVisual?.revisionId, displayed, container, imgRect,
                visible = !container.isEmpty, confirmed = confirmed, layoutEpoch = epoch)
            boundsRegistry.update(anchor)
            if (observed != null) {
                sharedTransition.updateCloseTarget(
                    page.id, if (confirmed) imgRect else anchor.targetRectForAspect(observed.sourceWidth, observed.sourceHeight),
                    epoch, page.documentId, observed, confirmedRevision, displayedVisual.takeIf { confirmed }, loadFailed
                )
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
                            measured = if (visible) container else Rect.Zero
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
                        .drawWithContent {
                            if (!hiddenByOverlay) drawContent()
                            else if (observed != null && measured == container && container?.isEmpty == false &&
                                !size.isEmpty() && boundsRegistry?.currentEpoch == epoch) {
                                sharedTransition.markHandedOff(observed, displayed)
                            }
                        }
                        .then(imageModifier),
                    contentScale = ContentScale.Fit
                )
            } else if (hiddenByOverlay) {
                // The flight owns these pixels until the target is drawable.
            } else if (loadFailed) {
                Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
    }
}
