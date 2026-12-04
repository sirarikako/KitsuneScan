package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FixedSignatureUpgradeTest {
    @Test fun documentSurvivesReplacement() {
        val phase = InstrumentationRegistry.getArguments().getString("upgradePhase")
        assumeNotNull(phase)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.filesDir, "signed-upgrade-fixture")
        runBlocking {
            val db = ScanDatabase.open(context)
            try {
                val store = AssetStore(db, File(context.filesDir, "scan-data"))
                val repository = DocumentRepository(db)
                when (phase) {
                    "seed" -> {
                        check(!marker.exists()) { "Use a fresh emulator for the seed step" }
                        val source = store.ingest("IMAGE") { png(40, 60, Color.BLUE).inputStream() }
                        val output = store.ingest("RESTORATION") { png(40, 60, Color.GREEN).inputStream() }
                        val document = repository.createDocument("Fixed signature test document")
                        val page = repository.appendPage(document.id, source.id, 40, 60)
                        val base = repository.renderSnapshot(page.id)
                        val candidate = RestorationRow(
                            UUID.randomUUID().toString(), base.geometry.id, source.id, output.id,
                            "upgrade-fixture", "1", "synthetic", "{}", "test", 40, 60, true
                        )
                        val initial = repository.beginDraft(page.id)
                        val applied = repository.applyRestorationCandidate(initial, base.revision.id, candidate)
                        val committed = repository.commitDraft(page.id, applied.token, applied.generation)
                        repository.finishDocument(document.id)
                        val draft = repository.saveEditorChange(
                            repository.beginDraft(page.id), GeometryEdits.rotateRight(base.geometry), null
                        )
                        marker.writeText(JSONObject()
                            .put("documentId", document.id)
                            .put("pageId", page.id)
                            .put("sourceId", source.id)
                            .put("outputId", output.id)
                            .put("committedRevision", committed.id)
                            .put("draftToken", draft.token)
                            .put("draftGeneration", draft.generation)
                            .put("draftRevision", draft.workingRevisionId)
                            .toString())
                    }
                    "verify" -> {
                        val expected = JSONObject(marker.readText())
                        val documentId = expected.getString("documentId")
                        val pageId = expected.getString("pageId")
                        val sourceId = expected.getString("sourceId")
                        val outputId = expected.getString("outputId")
                        val revisionId = expected.getString("committedRevision")
                        val document = checkNotNull(db.documents().document(documentId))
                        assertEquals("Fixed signature test document", document.name)
                        val snapshot = repository.outputSnapshots(documentId).single()
                        assertEquals(pageId, snapshot.page.id)
                        assertEquals(sourceId, snapshot.page.sourceAssetId)
                        assertEquals(outputId, snapshot.restoration?.outputAssetId)
                        assertEquals(revisionId, snapshot.revision.id)
                        assertArrayEquals(png(40, 60, Color.BLUE), store.openVerified(sourceId).use { it.readBytes() })
                        assertArrayEquals(png(40, 60, Color.GREEN), store.openVerified(outputId).use { it.readBytes() })
                        val draft = checkNotNull(db.documents().draft(pageId))
                        assertEquals(revisionId, draft.baseRevisionId)
                        assertEquals(expected.getString("draftToken"), draft.token)
                        assertEquals(expected.getLong("draftGeneration"), draft.generation)
                        assertEquals(expected.getString("draftRevision"), draft.workingRevisionId)
                        val renderer = PageRenderer(store)
                        val committedImage = renderer.render(snapshot, RenderSpec())
                        try {
                            assertEquals(Color.GREEN, committedImage.getPixel(10, 10))
                        } finally {
                            committedImage.recycle()
                        }
                        val draftImage = renderer.render(repository.renderSnapshot(pageId, draft.workingRevisionId), RenderSpec())
                        try {
                            assertEquals(60, draftImage.width)
                            assertEquals(40, draftImage.height)
                            assertEquals(Color.BLUE, draftImage.getPixel(10, 10))
                        } finally {
                            draftImage.recycle()
                        }
                    }
                    else -> error("Unknown upgrade phase: $phase")
                }
            } finally {
                db.close()
            }
        }
    }

    private fun png(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
