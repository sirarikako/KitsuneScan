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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
    imageModifier: Modifier = Modifier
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

    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        if (displayed != null) {
            Image(
                bitmap = displayed.asImageBitmap(),
                contentDescription = stringResource(R.string.preview),
                modifier = Modifier.fillMaxSize().padding(6.dp).then(imageModifier),
                contentScale = ContentScale.Fit
            )
        } else if (failed) {
            Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            CircularProgressIndicator(Modifier.size(24.dp))
        }
    }
}
