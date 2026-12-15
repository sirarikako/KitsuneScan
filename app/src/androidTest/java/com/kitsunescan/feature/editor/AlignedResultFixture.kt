package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Seed a committed, aligned result without changing the input pixels or the next draft's undo stack. */
internal fun seedAlignedRestoration(
    source: ScanData,
    pageId: String,
    white: Int? = 241,
    validRgbReference: Boolean? = null
) = runBlocking {
    val snapshot = source.documents.renderSnapshot(pageId)
    val rendered = source.renderer.render(snapshot, RenderSpec(maxEdge = null))
    val bytes = ByteArrayOutputStream().use { out ->
        try {
            check(rendered.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        } finally {
            rendered.recycle()
        }
    }
    val output = source.assets.ingest("RESTORATION") { ByteArrayInputStream(bytes) }
    val rgbReferenceId = when (validRgbReference) {
        true -> source.assets.ingest("RGB_REFERENCE") { ByteArrayInputStream(bytes) }.id
        false -> source.assets.ingest("RGB_REFERENCE") { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }.id
        null -> null
    }
    val g = snapshot.geometry
    val draft = source.documents.beginDraft(pageId)
    val row = RestorationRow(
        "p0-restored-$pageId",
        g.id,
        snapshot.page.sourceAssetId,
        output.id,
        "ci-synthetic",
        "1",
        "hash",
        "{}",
        "CPU",
        g.width,
        g.height,
        true,
        null,
        white,
        rgbReferenceId
    )
    val applied = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId, row)
    source.documents.commitDraft(pageId, applied.token, applied.generation)
}
