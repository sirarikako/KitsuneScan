package com.kitsunescan.core.data

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.core.designsystem.CanvasTone
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.QualityPreset
import com.kitsunescan.engine.ai.paper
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
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.FloatBuffer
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
                        UiPreferences(context).update { it.copy(canvas = CanvasTone.LIGHT_GRAY, pdfDpi = 600) }
                        LocalAiPreferences(context).apply {
                            update { it.copy(threads = 6, backend = LocalBackendChoice.CPU, strict = true, reuseSession = false) }
                            updatePaper { it.copy(enhancement = it.enhancement.copy(blackClip = .16)) }
                            updatePreset(QualityPreset.BALANCED) { it.copy(window = 81) }
                            updatePreset(QualityPreset.PRESERVE_CONTENT) { it.copy(window = 77) }
                            updatePreset(QualityPreset.REMOVE_HANDWRITING) { it.copy(offset = 14) }
                        }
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
                        val ui = UiPreferences(context).settings
                        assertEquals(600, ui.pdfDpi)
                        assertEquals(CanvasTone.LIGHT_GRAY, ui.canvas)
                        val ai = LocalAiPreferences(context)
                        assertEquals(6, ai.current.threads)
                        assertEquals(LocalBackendChoice.CPU, ai.current.backend)
                        assertTrue(ai.current.strict && !ai.current.reuseSession)
                        assertEquals(.16, ai.current.paper.enhancement.blackClip, 0.0)
                        assertEquals(81, ai.current.effectiveQuality.window)
                        assertEquals(77, ai.presets.value.getValue(QualityPreset.PRESERVE_CONTENT).window)
                        assertEquals(14, ai.presets.value.getValue(QualityPreset.REMOVE_HANDWRITING).offset)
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
                            verifyOpenCv(committedImage)
                            verifyPdfRoundTrip(context, committedImage)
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
                        verifyMlKitComponentRegistrars(context)
                        verifyOnnxCpu()
                    }
                    else -> error("Unknown upgrade phase: $phase")
                }
            } finally {
                db.close()
            }
        }
    }

    // Use the target APK's existing native bindings. No smoke-test keep rules or real weights.
    private fun verifyOpenCv(image: Bitmap) {
        check(OpenCVLoader.initLocal()) { "OpenCV initialization failed" }
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(image, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            assertEquals(1, gray.channels())
            // The committed page is pure green. BT.601 luma rounds to 150.
            assertEquals(150.0, Core.mean(gray).`val`[0], 1.0)
        } finally {
            gray.release()
            rgba.release()
        }
    }

    private fun verifyOnnxCpu() {
        // Generated by external/engine/scripts/synthetic_fixtures.py in the test APK only.
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val model = assets.open("generated/strnet2-256.onnx").use { it.readBytes() }
        val env = OrtEnvironment.getEnvironment()
        val tile = 256
        val input = FloatBuffer.wrap(FloatArray(3 * tile * tile) { 0.5f })
        val shape = longArrayOf(1, 3, tile.toLong(), tile.toLong())
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            env.createSession(model, options).use { session ->
                OnnxTensor.createTensor(env, input, shape).use { tensor ->
                    session.run(mapOf("image" to tensor)).use { outputs ->
                        // Channel 0 at x=128 has ramp=1/8. Check both named outputs.
                        val restored = outputs.get("restored").get() as OnnxTensor
                        val mask = outputs.get("mask").get() as OnnxTensor
                        assertEquals(0.375f, restored.floatBuffer.get(128), 1e-6f)
                        assertEquals(0.0625f, mask.floatBuffer.get(128), 1e-6f)
                    }
                }
            }
        }
    }

    private fun verifyPdfRoundTrip(context: Context, image: Bitmap) {
        val file = File.createTempFile("upgrade-page-", ".pdf", context.cacheDir)
        try {
            val doc = PdfDocument()
            try {
                val info = PdfDocument.PageInfo.Builder(image.width, image.height, 1).create()
                val page = doc.startPage(info)
                try {
                    page.canvas.drawBitmap(image, null, android.graphics.Rect(0, 0, image.width, image.height), null)
                } finally {
                    doc.finishPage(page)
                }
                file.outputStream().use { doc.writeTo(it) }
            } finally {
                doc.close()
            }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { pdf ->
                    assertEquals(1, pdf.pageCount)
                    pdf.openPage(0).use { page ->
                        assertEquals(image.width, page.width)
                        assertEquals(image.height, page.height)
                        val result = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            page.render(result, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pixel = result.getPixel(page.width / 2, page.height / 2)
                            assertTrue("PDF lost the green page", Color.green(pixel) > 240 &&
                                Color.red(pixel) < 15 && Color.blue(pixel) < 15)
                        } finally {
                            result.recycle()
                        }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun verifyMlKitComponentRegistrars(context: Context) {
        val service = ComponentName(
            context,
            "com.google.mlkit.common.internal.MlKitComponentDiscoveryService"
        )
        val metaData = checkNotNull(
            context.packageManager.getServiceInfo(
                service,
                PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            ).metaData
        ) { "Missing metadata on MlKitComponentDiscoveryService" }
        val classLoader = context.classLoader
        val registrarInterface = Class.forName("com.google.firebase.components.ComponentRegistrar", true, classLoader)
        val prefix = "com.google.firebase.components:"
        val registrars = metaData.keySet()
            .filter { key ->
                key.startsWith(prefix) &&
                    metaData.getString(key) == "com.google.firebase.components.ComponentRegistrar"
            }
            .map { it.removePrefix(prefix) }
        assertTrue(
            "Expected CommonComponentRegistrar in MlKitComponentDiscoveryService metadata, found $registrars",
            "com.google.mlkit.common.internal.CommonComponentRegistrar" in registrars
        )
        for (className in registrars) {
            val clazz = Class.forName(className, true, classLoader)
            assertTrue("$className does not implement ComponentRegistrar", registrarInterface.isAssignableFrom(clazz))
            val instance = clazz.getDeclaredConstructor().newInstance()
            assertTrue("$className failed reflective instantiation", registrarInterface.isInstance(instance))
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
