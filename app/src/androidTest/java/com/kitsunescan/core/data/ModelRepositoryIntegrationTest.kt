package com.kitsunescan.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.LocalRestorationAdapter
import com.kitsunescan.engine.ai.LocalRestorationParameters
import com.kitsunescan.engine.ai.ModelReference
import com.kitsunescan.engine.ai.RestorationCoordinator
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.importing.ImportCoordinator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ModelRepositoryIntegrationTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private lateinit var targetContext: Context
    private lateinit var db: ScanDatabase
    private lateinit var root: File
    private lateinit var store: AssetStore
    private lateinit var docs: DocumentRepository
    private lateinit var renderer: PageRenderer
    private lateinit var coordinator: RestorationCoordinator
    private lateinit var adapter: LocalRestorationAdapter
    private lateinit var models: ModelRepository

    @Before
    fun setup() {
        targetContext = inst.targetContext
        db = Room.inMemoryDatabaseBuilder(targetContext, ScanDatabase::class.java).build()
        root = File(targetContext.cacheDir, "model-repo-test-${UUID.randomUUID()}")
        store = AssetStore(db, File(root, "assets"))
        docs = DocumentRepository(db)
        renderer = PageRenderer(store)
        coordinator = RestorationCoordinator(docs, renderer)
        adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { pageId, _ -> docs.renderSnapshot(pageId) },
            modelResolver = { ref -> models.resolveDescriptor(ref) }
        )
        models = ModelRepository(db, File(root, "models")) { descriptor ->
            adapter.validateModel(descriptor)
        }
    }

    @After
    fun cleanup() {
        adapter.close()
        db.close()
        root.deleteRecursively()
    }

    @Test
    fun importAutoDetectsTileSupportsMultiModelAndPreservesExistingOnFailure() = runBlocking {
        // 1. First valid model (256 tile) is auto-detected and becomes default.
        val first = models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
        assertEquals("strnet2-256", first.displayName)
        assertEquals(256, first.tile)
        assertTrue("Validated ONNX import should allow runtime HTP verification", first.supportsHtp)
        assertTrue(first.isDefault)
        assertTrue(models.modelFile(first).isFile)

        // Toggling supportsHtp persists and legacy LOCAL_IMPORT migration restores false -> true.
        val disabled = models.setSupportsHtp(first.id, false)
        assertFalse(disabled.supportsHtp)
        assertFalse(checkNotNull(models.modelById(first.id)).supportsHtp)
        assertEquals(1, models.enableHtpForLegacyLocalImports())
        assertTrue(checkNotNull(models.modelById(first.id)).supportsHtp)

        // 2. Corrupt import must fail cleanly and leave the existing default model untouched.
        try {
            models.importModel("broken.onnx") { ByteArrayInputStream("not-onnx".toByteArray()) }
            fail("Corrupt ONNX import must fail")
        } catch (e: ModelImportException) {
            assertEquals(ModelImportFailure.SESSION_LOAD_FAILED, e.failure)
        }
        assertEquals(first.id, models.defaultModel()?.id)
        assertEquals(1, models.listModels().size)

        // 3. Duplicate import of the exact same model is rejected without corrupting existing row.
        try {
            models.importModel("duplicate-256.onnx") {
                inst.context.assets.open("generated/strnet2-256.onnx")
            }
            fail("Duplicate model import must fail")
        } catch (e: ModelImportException) {
            assertEquals(ModelImportFailure.DUPLICATE, e.failure)
        }
        assertEquals(1, models.listModels().size)

        // 4. Second valid model (512 tile) coexists without overwriting existing default.
        val second = models.importModel("strnet2-512.onnx") {
            inst.context.assets.open("generated/strnet2-512.onnx")
        }
        assertEquals(512, second.tile)
        assertFalse(second.isDefault)
        assertEquals(first.id, models.defaultModel()?.id)
        assertEquals(2, models.listModels().size)

        // 5. Explicit setDefault switches default cleanly.
        val promoted = models.setDefault(second.id)
        assertTrue(promoted.isDefault)
        assertEquals(second.id, models.defaultModel()?.id)
        assertFalse(checkNotNull(models.modelById(first.id)).isDefault)
    }

    @Test
    fun deletingModelPromotesRemainingAndRetainsHistoricalRestorationResults() = runBlocking {
        val m256 = models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
        val m512 = models.importModel("strnet2-512.onnx") {
            inst.context.assets.open("generated/strnet2-512.onnx")
        }

        // Run real restoration using m256 and commit to a page.
        val doc = docs.createDocument("history-doc")
        val pngBytes = inst.context.assets.open("generated/256-source.png").use { it.readBytes() }
        ImportCoordinator(db, store, docs).import(doc.id, "IMAGE") { ByteArrayInputStream(pngBytes) }
        val page = docs.observePages(doc.id).first().single()
        val draft = docs.beginDraft(page.id)
        val snap = docs.renderSnapshot(page.id, draft.workingRevisionId)
        val candidate = coordinator.process(
            draft = draft,
            snapshot = snap,
            model = ModelReference(m256.id, m256.version, m256.sha256),
            config = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2).toRestorationConfig(),
            engine = adapter
        ) {}
        try {
            val applied = coordinator.apply(candidate)
            docs.commitDraft(page.id, applied.token, applied.generation)
        } finally {
            candidate.before.recycle()
            candidate.after.recycle()
        }

        // Delete m256: file removed, m512 promoted to default, historical restoration stays intact & renderable.
        val deletedFile = models.modelFile(m256)
        models.deleteModel(m256.id)
        assertNull(models.modelById(m256.id))
        assertFalse(deletedFile.exists())
        assertEquals(m512.id, models.defaultModel()?.id)

        val committedSnap = docs.renderSnapshot(page.id)
        assertNotNull(committedSnap.restoration)
        assertEquals(m256.sha256, committedSnap.restoration?.modelSha256)
        val rendered = renderer.render(committedSnap, RenderSpec(maxEdge = 512))
        try {
            assertTrue(rendered.width > 0 && rendered.height > 0)
        } finally {
            rendered.recycle()
        }
    }

    @Test
    fun recoverStagingCleansOrphanModelFilesWithoutTouchingRegisteredModels() = runBlocking {
        val installed = models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
        val modelsDir = File(root, "models")
        val stagingFile = File(File(modelsDir, ".staging").apply { mkdirs() }, "interrupted.pending").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val orphanOnnx = File(modelsDir, "orphan-unregistered.onnx").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }

        models.recoverStaging()

        assertFalse("Stale staging file must be deleted on recovery", stagingFile.exists())
        assertFalse("Unregistered orphan .onnx file must be deleted on recovery", orphanOnnx.exists())
        assertTrue("Registered model file must remain intact", models.modelFile(installed).isFile)
        assertEquals(installed.id, models.defaultModel()?.id)
    }
}
