package com.kitsunescan.engine.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.DocumentRepository
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanDatabase
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.MaskRegions
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.restoration.ModelValidationFailure
import com.kitsunescan.restoration.ModelValidationResult
import com.kitsunescan.restoration.OutputGrid
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalRestorationIntegrationTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private lateinit var targetContext: Context
    private lateinit var db: ScanDatabase
    private lateinit var root: File
    private lateinit var modelsDir: File
    private lateinit var store: AssetStore
    private lateinit var repo: DocumentRepository
    private lateinit var renderer: PageRenderer
    private lateinit var coordinator: RestorationCoordinator

    @Before
    fun setup() {
        targetContext = inst.targetContext
        db = Room.inMemoryDatabaseBuilder(targetContext, ScanDatabase::class.java).build()
        root = File(targetContext.cacheDir, "local-ai-test-${UUID.randomUUID()}")
        modelsDir = File(root, "models").apply { mkdirs() }
        store = AssetStore(db, File(root, "assets"))
        repo = DocumentRepository(db)
        renderer = PageRenderer(store)
        coordinator = RestorationCoordinator(repo, renderer)
    }

    @After
    fun cleanup() {
        db.close()
        root.deleteRecursively()
    }

    private fun copySyntheticModel(assetName: String = "strnet2-256.onnx", tile: Int = 256): LocalModelDescriptor {
        val file = File(modelsDir, assetName)
        inst.context.assets.open("generated/$assetName").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        return LocalModelDescriptor(
            id = "synthetic-strnet2",
            version = "1",
            sha256 = sha,
            file = file,
            tile = tile
        )
    }

    private suspend fun importSyntheticPage(): PageRow {
        val doc = repo.createDocument("local-ai-doc")
        val pngBytes = inst.context.assets.open("generated/256-source.png").use { it.readBytes() }
        ImportCoordinator(db, store, repo).import(doc.id, "IMAGE") { ByteArrayInputStream(pngBytes) }
        return repo.observePages(doc.id).first().single()
    }

    private fun solidPng(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun endToEndAutoFallbackPersistsActualMetadataAndReusesSession() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val modelRef = ModelReference(descriptor.id, descriptor.version, descriptor.sha256)

        val adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { _, _ -> snapshot },
            modelResolver = { descriptor }
        )
        try {
            val events = mutableListOf<RestorationEvent>()
            val requestedAuto = LocalRestorationParameters(
                backend = LocalBackendChoice.AUTO,
                threads = 2,
                window = 101,
                offset = 10,
                reuseSession = true
            ).toRestorationConfig()

            val candidate = coordinator.process(draft, snapshot, modelRef, requestedAuto, adapter) {
                events.add(it)
            }
            try {
                assertTrue(events.any { it is RestorationEvent.Preparing })
                assertTrue(events.any { it is RestorationEvent.LoadingModel })
                assertTrue(events.any { it is RestorationEvent.Progress })
                assertTrue(events.any { it is RestorationEvent.Saving })

                // Coordinator must NOT release lifecycle-managed sessions after a single page.
                assertTrue("Session should remain cached after process()", adapter.hasCachedSession())
                // Model directory must never be polluted with ORT profiling files.
                assertEquals(listOf("strnet2-256.onnx"), modelsDir.list()?.toList().orEmpty())

                // RestorationRow must store actual executed backend (CPU), not requested AUTO.
                assertEquals("CPU", candidate.row.actualBackend)
                assertEquals(snapshot.geometry.width, candidate.row.width)
                assertEquals(snapshot.geometry.height, candidate.row.height)
                assertTrue(candidate.row.aligned)
                assertEquals(255, candidate.row.whiteBackground)
                val reference = store.openVerified(checkNotNull(candidate.row.binaryReferenceAssetId)).use {
                    com.kitsunescan.restoration.BinaryReference.read(it, candidate.row.width, candidate.row.height)
                }
                assertEquals(candidate.row.width, reference.width)
                assertEquals(candidate.row.height, reference.height)

                val json = JSONObject(candidate.row.configJson)
                assertEquals(1, json.getInt("schemaVersion"))
                assertEquals("AUTO", json.getJSONObject("requestedConfig").getString("backend"))
                assertEquals("kitsunescan-android", json.getJSONObject("engine").getString("engineId"))
                val eff = json.getJSONObject("effectiveConfig")
                assertTrue(eff.getBoolean("binarizationEnabled"))
                assertEquals(snapshot.geometry.width, eff.getInt("outputWidth"))
                assertEquals(snapshot.geometry.height, eff.getInt("outputHeight"))
                assertEquals(
                    "INPUT_GRID_RESTORED_CONTENT_UNVERIFIED",
                    eff.getJSONObject("mapping").getString("alignment")
                )
                val exec = json.getJSONObject("execution")
                assertEquals("AUTO", exec.getString("requestedBackend"))
                assertEquals("CPU", exec.getString("actualBackend"))
                assertFalse(exec.getBoolean("sessionHit"))
                assertTrue(exec.getBoolean("fallbackOccurred"))
                assertFalse(exec.isNull("wholeRunFallbackReason"))
                assertEquals("current_session_first_tile", exec.getString("verificationScope"))
                assertTrue(exec.getJSONObject("actualProviders").has("CPUExecutionProvider"))

                // Applying candidate commits to working draft and renders cleanly at full L1 size.
                val applied = coordinator.apply(candidate)
                val restoredSnap = repo.renderSnapshot(page.id, applied.workingRevisionId)
                assertEquals("CPU", restoredSnap.restoration?.actualBackend)
                val rendered = renderer.render(restoredSnap, RenderSpec(maxEdge = null))
                try {
                    assertEquals(snapshot.geometry.width, rendered.width)
                    assertEquals(snapshot.geometry.height, rendered.height)
                } finally {
                    rendered.recycle()
                }
            } finally {
                candidate.before.recycle()
                candidate.after.recycle()
            }

            // Second run with different window reuses the verified session.
            val secondDraft = repo.beginDraft(page.id)
            val secondSnap = repo.renderSnapshot(page.id, secondDraft.workingRevisionId)
            val requestedWarm = LocalRestorationParameters(
                backend = LocalBackendChoice.AUTO,
                threads = 2,
                window = 51,
                offset = 8,
                reuseSession = true
            ).toRestorationConfig()
            val warmCandidate = coordinator.process(secondDraft, secondSnap, modelRef, requestedWarm, adapter) {}
            try {
                val warmExec = JSONObject(warmCandidate.row.configJson).getJSONObject("execution")
                assertTrue("Second page should hit cached session", warmExec.getBoolean("sessionHit"))
                assertEquals("cached_session_first_tile", warmExec.getString("verificationScope"))
            } finally {
                warmCandidate.before.recycle()
                warmCandidate.after.recycle()
            }

            // Forwarding lifecycle signal releases the cached session cleanly.
            adapter.onLifecycle(EngineLifecycleEvent.BACKGROUND_IDLE)
            assertFalse(adapter.hasCachedSession())
        } finally {
            adapter.close()
        }
    }

    @Test
    fun retainedQualitySurvivesSessionReleaseAndStagesExactL2WithL3() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2)
            .withPreset(QualityPreset.BALANCED, QualityPresetConfig.factory(QualityPreset.BALANCED)
                .copy(scaleMode = QualityScaleMode.X2_5))
        val adapter = LocalRestorationAdapter(targetContext, store, renderer,
            snapshotResolver = { _, _ -> snapshot }, modelResolver = { descriptor })
        try {
            val candidate = coordinator.process(draft, snapshot,
                ModelReference(descriptor.id, descriptor.version, descriptor.sha256),
                params.toRestorationConfig(), adapter, retainForEditor = true) {}
            val retained = checkNotNull(candidate.retained)
            try {
                val initial = JSONObject(candidate.row.configJson)
                val referenceId = checkNotNull(candidate.row.binaryReferenceAssetId)
                val modelRuns = initial.getJSONObject("execution").getInt("modelRunCount")
                adapter.release()
                assertFalse(adapter.hasCachedSession())
                val binary = renderer.renderBinaryPreview(snapshot.copy(restoration = candidate.row), 83)
                try {
                    assertEquals(RenderSpec(83).size(snapshot.geometry.width, snapshot.geometry.height),
                        binary.width to binary.height)
                    for (y in 0 until binary.height) for (x in 0 until binary.width) {
                        assertTrue(binary.getPixel(x, y) == Color.BLACK || binary.getPixel(x, y) == Color.WHITE)
                    }
                } finally { binary.recycle() }
                var row = candidate.row
                val rect = com.kitsunescan.engine.renderer.MaskRect(0.1f, 0.1f, 0.3f, 0.3f)
                val stroke = com.kitsunescan.engine.renderer.BrushStroke(
                    com.kitsunescan.engine.renderer.BrushTool.ERASE, 0.15f,
                    com.kitsunescan.engine.renderer.MaskRect(0f, 0f, 1f, 1f),
                    listOf(listOf(com.kitsunescan.engine.renderer.BrushPoint(0.75f, 0.75f))))
                val mask = checkNotNull(com.kitsunescan.engine.renderer.BrushStrokes.mask(
                    row.geometryId, listOf(stroke), MaskRegions.toJson(listOf(rect))))
                for (preset in QualityPreset.entries) {
                    val base = QualityPresetConfig.factory(preset).composition.copy(handwritingThreshold = 0.6f)
                    val result = retained.recompose(base)
                    try {
                        assertEquals(modelRuns, result.output.execution.modelRunCount)
                        assertEquals(row.width, result.output.bitmap.width)
                        assertEquals(row.height, result.output.bitmap.height)
                        assertEquals(row.whiteBackground, result.output.whiteBackground)
                        val previous = row.outputAssetId
                        row = adapter.stageRecomposition(row, result, preset, base)
                        retained.trackOutput(row.outputAssetId)
                        retained.retireOutput(previous)
                        assertEquals(referenceId, row.binaryReferenceAssetId)
                        val metadata = JSONObject(row.configJson)
                        assertEquals(modelRuns, metadata.getJSONObject("execution").getInt("modelRunCount"))
                        assertEquals(preset.name, metadata.getJSONObject("effectiveConfig").getString("preset"))
                        assertEquals(0.6, metadata.getJSONObject("effectiveConfig").getJSONObject("compositionBase1x")
                            .getDouble("handwritingThreshold"), 0.0001)
                        val preview = renderer.render(snapshot.copy(restoration = row, mask = mask), RenderSpec())
                        try {
                            assertEquals(Color.WHITE, preview.getPixel((preview.width * .75f).toInt(), (preview.height * .75f).toInt()))
                            assertEquals(row.width, preview.width)
                        } finally { preview.recycle() }
                    } finally { result.output.bitmap.recycle() }
                }
                val applied = coordinator.apply(candidate.copy(row = row), mask)
                retained.close()
                retained.awaitClosed()
                assertTrue(retained.isClosed)
                try {
                    retained.recompose(QualityPresetConfig.factory(QualityPreset.BALANCED).composition)
                        .output.bitmap.recycle()
                    fail("Closed snapshot must reject recomposition")
                } catch (_: IllegalStateException) {}
                val committed = repo.renderSnapshot(page.id, applied.workingRevisionId)
                assertEquals(row.outputAssetId, committed.restoration?.outputAssetId)
                assertEquals(mask.regionsJson, committed.mask?.regionsJson)
                assertEquals(mask.strokesJson, committed.mask?.strokesJson)
                store.openVerified(row.outputAssetId).use { assertTrue(it.read() >= 0) }
                store.openVerified(referenceId).use { assertTrue(it.read() >= 0) }
            } finally {
                retained.close()
                retained.awaitClosed()
                candidate.retireBitmaps()
            }
        } finally { adapter.close() }
    }

    @Test
    fun allQualityModesRunOneShotOnOriginalGridWithActualMetadata() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val adapter = LocalRestorationAdapter(targetContext, store, renderer,
            snapshotResolver = { _, _ -> snapshot }, modelResolver = { descriptor })
        try {
            for (preset in QualityPreset.entries) {
                val config = QualityPresetConfig.factory(preset).copy(
                    mirror = if (preset == QualityPreset.REMOVE_HANDWRITING)
                        com.kitsunescan.restoration.MirrorEnhancement.HORIZONTAL_FLIP
                    else com.kitsunescan.restoration.MirrorEnhancement.NONE)
                val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2)
                    .withPreset(preset, config)
                val expected = params.resolveQuality(snapshot.geometry.width, snapshot.geometry.height)
                val request = RestorationRequest(
                    jobId = UUID.randomUUID().toString(), pageId = page.id,
                    geometryRevisionId = snapshot.geometry.id, inputAssetId = page.sourceAssetId,
                    model = ModelReference(descriptor.id, descriptor.version, descriptor.sha256),
                    config = params.toRestorationConfig(), outputTargetId = UUID.randomUUID().toString()
                )
                val events = adapter.process(request).toList()
                assertFalse(events.any { it is RestorationEvent.Failed })
                val completed = events.filterIsInstance<RestorationEvent.Completed>().single().result
                val metadata = JSONObject(checkNotNull(completed.execution).configJson).getJSONObject("effectiveConfig")
                assertEquals(preset.name, metadata.getString("preset"))
                assertEquals(expected.profile.scale, metadata.getDouble("scale"), 0.0)
                assertEquals(expected.options.mirror.name, metadata.getString("mirror"))
                assertEquals(expected.options.composition.mode.name, metadata.getJSONObject("composition").getString("mode"))
                assertEquals(expected.options.composition.residualCleanup.maxNeighborDistance,
                    metadata.getJSONObject("composition").getInt("residualMaxNeighborDistance"))
                assertEquals(snapshot.geometry.width, metadata.getInt("outputWidth"))
                assertEquals(snapshot.geometry.height, metadata.getInt("outputHeight"))
                assertEquals(255, completed.whiteBackground)
                val reference = store.openVerified(checkNotNull(completed.binaryReferenceAssetId)).use {
                    com.kitsunescan.restoration.BinaryReference.read(it, snapshot.geometry.width, snapshot.geometry.height)
                }
                assertEquals(snapshot.geometry.width, reference.width)
                val bitmap = store.openVerified(checkNotNull(completed.outputAssetId)).use { checkNotNull(android.graphics.BitmapFactory.decodeStream(it)) }
                try {
                    assertEquals(snapshot.geometry.width, bitmap.width)
                    assertEquals(snapshot.geometry.height, bitmap.height)
                } finally { bitmap.recycle() }
                assertTrue(adapter.hasCachedSession())
            }
        } finally { adapter.close() }
    }

    @Test
    fun rgbOneShotCommitsWithoutBinaryReferenceAndRendersRegionMask() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val adapter = LocalRestorationAdapter(targetContext, store, renderer,
            snapshotResolver = { _, _ -> snapshot }, modelResolver = { descriptor })
        try {
            val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2,
                binarizationEnabled = false).withPreset(QualityPreset.BALANCED,
                QualityPresetConfig.factory(QualityPreset.BALANCED))
            val candidate = coordinator.process(draft, snapshot,
                ModelReference(descriptor.id, descriptor.version, descriptor.sha256),
                params.toRestorationConfig(), adapter, retainForEditor = false) {}
            try {
                assertNull(candidate.retained)
                assertNull(candidate.row.binaryReferenceAssetId)
                assertNull(candidate.row.whiteBackground)
                val json = JSONObject(candidate.row.configJson)
                assertFalse(json.getJSONObject("effectiveConfig").getBoolean("binarizationEnabled"))
                assertFalse(json.has("binaryReference"))
                val rect = com.kitsunescan.engine.renderer.MaskRect(0.1f, 0.1f, 0.3f, 0.3f)
                val mask = checkNotNull(com.kitsunescan.engine.renderer.BrushStrokes.mask(
                    candidate.row.geometryId, emptyList(), MaskRegions.toJson(listOf(rect))))
                val applied = coordinator.apply(candidate, mask)
                val restored = repo.renderSnapshot(page.id, applied.workingRevisionId)
                assertEquals(candidate.row.id, restored.restoration?.id)
                assertEquals(mask.regionsJson, restored.mask?.regionsJson)
                val original = renderer.render(snapshot, RenderSpec())
                val rendered = renderer.render(restored, RenderSpec(maxEdge = null))
                try {
                    assertEquals(snapshot.geometry.width, rendered.width)
                    assertEquals(snapshot.geometry.height, rendered.height)
                    val x = rendered.width / 5
                    val y = rendered.height / 5
                    assertEquals(original.getPixel(x, y), rendered.getPixel(x, y))
                } finally { original.recycle(); rendered.recycle() }

                // Commit an RGB restoration, edit L4, then reset L4 without rerunning inference.
                val first = repo.commitDraft(page.id, applied.token, applied.generation)
                val nextDraft = repo.beginDraft(page.id)
                val adjusted = repo.saveEditorChange(nextDraft, null, com.kitsunescan.core.data.AdjustmentRow(
                    UUID.randomUUID().toString(), page.id,
                    com.kitsunescan.engine.renderer.Adjustment(filter = com.kitsunescan.engine.renderer.PageFilter.GRAYSCALE,
                        brightness = 10).json()))
                repo.commitDraft(page.id, adjusted.token, adjusted.generation)
                val filtered = repo.renderSnapshot(page.id)
                assertEquals(candidate.row.id, filtered.restoration?.id)
                assertEquals(mask, filtered.mask)
                assertNotNull(filtered.adjustment)
                val pdf = File(root, "rgb-result.pdf")
                val output = com.kitsunescan.engine.output.OutputPage(filtered,
                    com.kitsunescan.engine.output.LayoutRules())
                com.kitsunescan.engine.output.NativePdfExporter(renderer).write(listOf(output), pdf)
                android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    android.graphics.pdf.PdfRenderer(fd).use { reader ->
                        assertEquals(1, reader.pageCount)
                    }
                }
                val reset = repo.saveEditorChange(repo.beginDraft(page.id), null,
                    com.kitsunescan.core.data.AdjustmentRow(UUID.randomUUID().toString(), page.id,
                        com.kitsunescan.engine.renderer.Adjustment().json()))
                repo.commitDraft(page.id, reset.token, reset.generation)
                val historical = repo.renderSnapshot(page.id)
                assertTrue(first.id != historical.revision.id)
                assertEquals(mask, historical.mask)
                assertEquals(candidate.row.id, historical.restoration?.id)
                assertNull(historical.restoration?.binaryReferenceAssetId)
                assertNull(historical.restoration?.whiteBackground)
            } finally { candidate.retireBitmaps() }
        } finally { adapter.close() }
    }

    @Test
    fun explicitUnavailableNpuDoesNotSilentlyFallback() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val modelRef = ModelReference(descriptor.id, descriptor.version, descriptor.sha256)

        val adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { _, _ -> snapshot },
            modelResolver = { descriptor }
        )
        try {
            val npuConfig = LocalRestorationParameters(
                backend = LocalBackendChoice.NPU,
                threads = 2
            ).toRestorationConfig()
            try {
                coordinator.process(draft, snapshot, modelRef, npuConfig, adapter) {}
                fail("Explicit unavailable NPU must fail without silent CPU fallback")
            } catch (_: IllegalStateException) {}
            assertNull(repo.renderSnapshot(page.id, draft.workingRevisionId).restoration)
        } finally {
            adapter.close()
        }
    }

    @Test
    fun validateModelRejectsInvalidArtifactsWithoutTouchingCachedSession() = runBlocking {
        val descriptor = copySyntheticModel()
        val corruptFile = File(modelsDir, "corrupt.onnx").apply { writeBytes("bad-onnx".toByteArray()) }
        val corruptSha = MessageDigest.getInstance("SHA-256")
            .digest(corruptFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        val page = importSyntheticPage()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)

        val adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { _, _ -> snapshot },
            modelResolver = { descriptor }
        )
        try {
            val valid = adapter.validateModel(descriptor)
            assertTrue(valid is ModelValidationResult.Valid)
            assertEquals(256, (valid as ModelValidationResult.Valid).tile)

            val wrongTile = adapter.validateModel(descriptor.copy(tile = 512))
            assertEquals(
                ModelValidationFailure.INCOMPATIBLE_CONTRACT,
                (wrongTile as ModelValidationResult.Invalid).reason
            )

            val wrongHash = adapter.validateModel(descriptor.copy(sha256 = "0".repeat(64)))
            assertEquals(
                ModelValidationFailure.SHA256_MISMATCH,
                (wrongHash as ModelValidationResult.Invalid).reason
            )

            val corrupt = adapter.validateModel(
                LocalModelDescriptor("corrupt", "1", corruptSha, corruptFile, 256)
            )
            assertEquals(
                ModelValidationFailure.SESSION_LOAD_FAILED,
                (corrupt as ModelValidationResult.Invalid).reason
            )
        } finally {
            adapter.close()
        }
    }

    @Test
    fun oversizedGeometryFailsExplicitlyWithoutSilentDownscaling() = runBlocking {
        val descriptor = copySyntheticModel()
        val doc = repo.createDocument("oversize-doc")
        ImportCoordinator(db, store, repo).import(doc.id, "IMAGE") {
            ByteArrayInputStream(solidPng(64, 64, Color.WHITE))
        }
        val page = repo.observePages(doc.id).first().single()
        val baseSnap = repo.renderSnapshot(page.id)
        val oversizedGeometry = GeometryRow(
            id = "oversized-geom",
            pageId = page.id,
            transformJson = baseSnap.geometry.transformJson,
            width = 4000,
            height = 4000
        )
        assertTrue(oversizedGeometry.width.toLong() * oversizedGeometry.height > OutputGrid.MAX_INFERENCE_PIXELS)
        val oversizedSnap = RenderSnapshot(
            page = baseSnap.page,
            sourceWidth = baseSnap.sourceWidth,
            sourceHeight = baseSnap.sourceHeight,
            revision = baseSnap.revision.copy(geometryId = oversizedGeometry.id),
            geometry = oversizedGeometry,
            restoration = null,
            mask = null,
            adjustment = null
        )

        val adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { _, _ -> oversizedSnap },
            modelResolver = { descriptor }
        )
        try {
            val request = RestorationRequest(
                jobId = "oversize-job",
                pageId = page.id,
                geometryRevisionId = oversizedGeometry.id,
                inputAssetId = page.sourceAssetId,
                model = ModelReference(descriptor.id, descriptor.version, descriptor.sha256),
                config = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2).toRestorationConfig(),
                outputTargetId = "target"
            )
            val events = adapter.process(request).toList()
            val failure = events.filterIsInstance<RestorationEvent.Failed>().singleOrNull()
            assertNotNull("Expected explicit failure for >12MP geometry", failure)
            assertFalse(events.any { it is RestorationEvent.Completed })
        } finally {
            adapter.close()
        }
    }

    @Test
    fun cancelWhileSavingReclaimsStagedRgbBeforeCollectorAcceptsCompletion() = runBlocking {
        val descriptor = copySyntheticModel()
        val page = importSyntheticPage()
        val snapshot = repo.renderSnapshot(page.id)
        val adapter = LocalRestorationAdapter(targetContext, store, renderer,
            snapshotResolver = { _, _ -> snapshot }, modelResolver = { descriptor })
        try {
            val config = LocalRestorationParameters(backend = LocalBackendChoice.CPU).withPaper(
                com.kitsunescan.restoration.PreprocessingOptions(
                    mode = com.kitsunescan.restoration.PaperMode.COLOR_ENHANCEMENT))
            val request = RestorationRequest("job", page.id, snapshot.geometry.id, page.sourceAssetId,
                ModelReference(descriptor.id, descriptor.version, descriptor.sha256), config.toRestorationConfig(), "out")
            val before = db.assets().recoverable().map { it.id }.toSet()
            var sawPair = false
            val job = launch {
                adapter.process(request).collect { event ->
                    if (event == RestorationEvent.Saving) {
                        kotlinx.coroutines.withTimeout(30_000) {
                            while (adapter.isProcessing) kotlinx.coroutines.delay(10)
                        }
                        val staged = db.assets().recoverable().filter { it.id !in before }
                        assertEquals(setOf("RESTORATION", "RGB_REFERENCE"), staged.map { it.kind }.toSet())
                        sawPair = true
                        cancel()
                    }
                    if (event is RestorationEvent.Completed) fail("Cancelled result was handed off")
                }
            }
            job.join()
            assertTrue(sawPair)
            assertEquals(before, db.assets().recoverable().map { it.id }.toSet())
        } finally {
            adapter.close()
        }
    }

    @Test
    fun cancellationStopsSafelyWithoutPublishingOutput() = runBlocking {
        val descriptor = copySyntheticModel()
        // 1200x1200 with tile=256 (step=192) yields 7x7 = 49 tiles so mid-page cancellation is observable.
        val doc = repo.createDocument("cancel-multi-tile-doc")
        ImportCoordinator(db, store, repo).import(doc.id, "IMAGE") {
            ByteArrayInputStream(solidPng(1200, 1200, Color.WHITE))
        }
        val page = repo.observePages(doc.id).first().single()
        val draft = repo.beginDraft(page.id)
        val snapshot = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val modelRef = ModelReference(descriptor.id, descriptor.version, descriptor.sha256)

        val adapter = LocalRestorationAdapter(
            context = targetContext,
            assets = store,
            renderer = renderer,
            snapshotResolver = { _, _ -> snapshot },
            modelResolver = { descriptor }
        )
        try {
            val request = RestorationRequest(
                jobId = "cancel-job",
                pageId = page.id,
                geometryRevisionId = snapshot.geometry.id,
                inputAssetId = page.sourceAssetId,
                model = modelRef,
                config = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 1).toRestorationConfig(),
                outputTargetId = "target"
            )
            var completedEmitted = false
            var totalTiles = 0
            var maxCompleted = 0
            val job = launch {
                adapter.process(request).collect { event ->
                    when (event) {
                        is RestorationEvent.Progress -> {
                            totalTiles = event.total
                            maxCompleted = maxOf(maxCompleted, event.completed)
                            cancel()
                        }
                        is RestorationEvent.Completed -> completedEmitted = true
                        else -> Unit
                    }
                }
            }
            job.join()
            assertTrue("Expected multi-tile workload (>25 tiles), got $totalTiles", totalTiles >= 25)
            assertTrue("Engine should stop early after cancellation ($maxCompleted/$totalTiles)", maxCompleted < totalTiles)
            assertFalse("Cancelled restoration must never emit Completed", completedEmitted)
            // When engine.restore aborts mid-page via cancelled(), SessionCache closes the session;
            // if it had silently run to completion, the verified session would remain cached.
            assertFalse("Aborted mid-page inference must close session rather than finish all tiles", adapter.hasCachedSession())
            assertNull(repo.renderSnapshot(page.id, draft.workingRevisionId).restoration)
        } finally {
            adapter.close()
        }
    }
}
