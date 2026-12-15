package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import com.kitsunescan.core.data.AdjustmentRow
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class EditorBottomChromeStabilityTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor: Float = 1f
    }

    @get:Rule
    val ui = createComposeRule(effectContext = motion)

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext

    private fun seedPages(source: ScanData, documentId: String, count: Int): List<String> = runBlocking {
        val bitmap = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.rgb(32, 93, 184) }
        canvas.drawRect(20f, 30f, 140f, 210f, paint)
        val image = ByteArrayOutputStream().use { bytes ->
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                bytes.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
        repeat(count) { source.importer.import(documentId, "IMAGE") { ByteArrayInputStream(image) } }
        source.documents.pages(documentId).map { it.id }
    }

    private fun seedAlignedRestoration(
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

    private fun heightOf(tag: String): Float =
        ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.height

    private fun awaitEnabled(tag: String) = ui.waitUntil(20_000) {
        ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun assertSnackbarAboveBottom(message: String) {
        val snackBounds = ui.onNodeWithText(message).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val bottomBounds = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected Snackbar above workspace-bottom (${snackBounds.bottom} <= ${bottomBounds.top})",
            snackBounds.bottom <= bottomBounds.top + 1f
        )
    }

    private fun assertDisabledBrushAccessibility(expectedReason: String) {
        val brushTitle = context.getString(R.string.brush_title)
        val tab = ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
        tab.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tab.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expectedReason))
        tab.assert(SemanticsMatcher("brush contentDescription contains $brushTitle") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { brushTitle in it } == true
        })
        tab.assert(SemanticsMatcher("disabled brush advertises no custom click label") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == null
        })
    }

    private fun assertEnabledBrushAccessibility() {
        val brushTitle = context.getString(R.string.brush_title)
        val tab = ui.onNodeWithTag("editor-tab-4").assertIsEnabled()
        tab.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tab.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        tab.assert(SemanticsMatcher("brush contentDescription contains $brushTitle") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { brushTitle in it } == true
        })
    }

    @Test
    fun realEditorScreenKeepsStableBottomAndCanvasHeightThroughDraftSnapshotBitmapAndZeroMotion() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 real editor stability") }
        val pages = seedPages(source, document.id, 2)
        seedAlignedRestoration(source, pages[1])
        val editor = EditorViewModel(app, SavedStateHandle())
        var targetPage by mutableStateOf(pages[0])
        var targetSession by mutableStateOf("entry-unrestored")

        var draftGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        var snapshotGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        var bitmapGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            when (stage) {
                EditorPreviewStage.DRAFT -> {
                    draftGate.first.complete(Unit)
                    draftGate.second.await()
                }
                EditorPreviewStage.SNAPSHOT -> {
                    snapshotGate.first.complete(Unit)
                    snapshotGate.second.await()
                }
                EditorPreviewStage.BITMAP -> {
                    bitmapGate.first.complete(Unit)
                    bitmapGate.second.await()
                }
                else -> Unit
            }
        }

        val brushRequiresResult = context.getString(R.string.brush_requires_result)
        val brushWait = context.getString(R.string.brush_wait_for_edit)

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = targetPage,
                    session = targetSession,
                    close = {},
                    vm = editor,
                    initialPageIds = pages
                )
            }
        }

        try {
            // Unrestored page: DRAFT stage (draft == null, snapshot == null, bitmap == null).
            ui.waitUntil(20_000) { draftGate.first.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-previous").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertDisabledBrushAccessibility(brushWait)
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            ui.onNodeWithText(brushWait).assertDoesNotExist()
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            val draftBottom = heightOf("workspace-bottom")
            val draftCanvas = heightOf("workspace-visual-canvas")

            // SNAPSHOT stage (snapshot == null while beginDraft completed).
            draftGate.second.complete(Unit)
            ui.waitUntil(20_000) { snapshotGate.first.isCompleted }
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            // BITMAP stage (snapshot != null, bitmap == null).
            snapshotGate.second.complete(Unit)
            ui.waitUntil(20_000) { bitmapGate.first.isCompleted }
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertDisabledBrushAccessibility(brushRequiresResult)
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            // Settled unrestored page: tools ready, disabled touch shows Snackbar without height jump.
            bitmapGate.second.complete(Unit)
            awaitEnabled("editor-tab-0")
            (0..3).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-previous").assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertDisabledBrushAccessibility(brushRequiresResult)
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            // Restored page with system animations disabled (scaleFactor = 0f).
            draftGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            snapshotGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            bitmapGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            ui.runOnIdle {
                motion.scaleFactor = 0f
                targetPage = pages[1]
                targetSession = "entry-restored"
            }

            ui.waitUntil(20_000) { draftGate.first.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 2))
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            draftGate.second.complete(Unit)
            ui.waitUntil(20_000) { snapshotGate.first.isCompleted }
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            snapshotGate.second.complete(Unit)
            ui.waitUntil(20_000) { bitmapGate.first.isCompleted }
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            bitmapGate.second.complete(Unit)
            awaitEnabled("editor-tab-4")
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-previous").assertIsEnabled()
            ui.onNodeWithTag("editor-next").assertIsNotEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEnabledBrushAccessibility()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            awaitEnabled("brush-back")
            ui.onNodeWithTag("brush-canvas").assertIsDisplayed()
            ui.onNodeWithTag("brush-back").performClick()
            awaitEnabled("editor-tab-4")
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            motion.scaleFactor = 1f
            draftGate.second.complete(Unit)
            snapshotGate.second.complete(Unit)
            bitmapGate.second.complete(Unit)
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun unknownPageIdsAndRecoveredDraftShowPlaceholderWithoutHeightJump() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 recovered unknown count") }
        val pages = seedPages(source, document.id, 3)
        runBlocking {
            val draft = source.documents.beginDraft(pages[1])
            source.documents.saveEditorChange(
                draft,
                null,
                AdjustmentRow(UUID.randomUUID().toString(), pages[1], Adjustment(brightness = 15).json())
            )
        }
        val editor = EditorViewModel(app, SavedStateHandle())
        val draftEntered = CompletableDeferred<Unit>()
        val draftRelease = CompletableDeferred<Unit>()
        val snapshotEntered = CompletableDeferred<Unit>()
        val snapshotRelease = CompletableDeferred<Unit>()
        val bitmapEntered = CompletableDeferred<Unit>()
        val bitmapRelease = CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            when (stage) {
                EditorPreviewStage.DRAFT -> {
                    draftEntered.complete(Unit)
                    draftRelease.await()
                }
                EditorPreviewStage.SNAPSHOT -> {
                    snapshotEntered.complete(Unit)
                    snapshotRelease.await()
                }
                EditorPreviewStage.BITMAP -> {
                    bitmapEntered.complete(Unit)
                    bitmapRelease.await()
                }
                else -> Unit
            }
        }

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = pages[1],
                    session = "unknown-count-recovered",
                    close = {},
                    vm = editor,
                    initialPageIds = emptyList(),
                    initialPagePosition = 0,
                    initialPageTotal = 0
                )
            }
        }

        try {
            val unknownText = context.getString(R.string.editor_page_count_unknown)
            val recoveredText = context.getString(R.string.editor_recovered)
            val brushRequiresResult = context.getString(R.string.brush_requires_result)

            ui.waitUntil(20_000) { draftEntered.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(unknownText)
            ui.onNodeWithText("1 / 1").assertDoesNotExist()
            ui.onNodeWithTag("editor-previous").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            val baselineBottom = heightOf("workspace-bottom")
            val baselineCanvas = heightOf("workspace-visual-canvas")

            draftRelease.complete(Unit)
            ui.waitUntil(20_000) { snapshotEntered.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 3))
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            snapshotRelease.complete(Unit)
            ui.waitUntil(20_000) { bitmapEntered.isCompleted }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            bitmapRelease.complete(Unit)
            awaitEnabled("editor-tab-0")
            ui.onNodeWithTag("editor-page-count").assertIsEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 3))
            ui.onNodeWithTag("editor-previous").assertIsEnabled()
            ui.onNodeWithTag("editor-next").assertIsEnabled()
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertSnackbarAboveBottom(recoveredText)
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            // Brush unavailable hint must not preempt active recovery notice or alter heights.
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(recoveredText)
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            draftRelease.complete(Unit)
            snapshotRelease.complete(Unit)
            bitmapRelease.complete(Unit)
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun brushAccessCheckingTransitionsAndUnavailableSnackbarKeepLayoutStable() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 brush checking transitions") }
        val pages = seedPages(source, document.id, 2)
        seedAlignedRestoration(source, pages[0], white = null, validRgbReference = true)
        seedAlignedRestoration(source, pages[1], white = null, validRgbReference = false)
        val editor = EditorViewModel(app, SavedStateHandle())

        var targetPage by mutableStateOf(pages[0])
        var targetSession by mutableStateOf("checking-to-available")
        var brushCheckCount = 0
        var checkGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? =
            CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.BRUSH_CHECK) {
                brushCheckCount++
                val gate = checkGate
                if (gate != null) {
                    gate.first.complete(Unit)
                    gate.second.await()
                }
            }
        }

        val checkingText = context.getString(R.string.brush_checking_sources)
        val noSourcesText = context.getString(R.string.brush_no_sources)

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = targetPage,
                    session = targetSession,
                    close = {},
                    vm = editor,
                    initialPageIds = pages
                )
            }
        }

        try {
            // Page 0: CHECKING -> AVAILABLE clears active checking Snackbar promptly without re-checking.
            val page1Gate = checkNotNull(checkGate)
            ui.waitUntil(20_000) { page1Gate.first.isCompleted }
            awaitEnabled("editor-tab-0")
            assertEquals(1, brushCheckCount)
            assertDisabledBrushAccessibility(checkingText)
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            val checkingBottom = heightOf("workspace-bottom")
            val checkingCanvas = heightOf("workspace-visual-canvas")

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            val page1HintShownAt = ui.mainClock.currentTime
            assertSnackbarAboveBottom(checkingText)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)

            checkGate = null
            page1Gate.second.complete(Unit)
            awaitEnabled("editor-tab-4")
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText(checkingText).fetchSemanticsNodes().isEmpty()
            }
            assertTrue(
                "Checking hint should clear promptly on CHECKING -> AVAILABLE",
                ui.mainClock.currentTime - page1HintShownAt < 2_000L
            )
            assertEquals(1, brushCheckCount)
            assertEnabledBrushAccessibility()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            awaitEnabled("brush-back")
            ui.onNodeWithTag("brush-canvas").assertIsDisplayed()
            ui.onNodeWithTag("brush-back").performClick()
            awaitEnabled("editor-tab-4")

            // Page 1: CHECKING -> UNAVAILABLE clears checking hint without auto-showing new reason.
            val beforePage2CheckCount = brushCheckCount
            val page2Gate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            checkGate = page2Gate
            ui.runOnIdle {
                targetPage = pages[1]
                targetSession = "checking-to-unavailable"
            }

            ui.waitUntil(20_000) { page2Gate.first.isCompleted }
            awaitEnabled("editor-tab-0")
            assertEquals(beforePage2CheckCount + 1, brushCheckCount)
            assertDisabledBrushAccessibility(checkingText)
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            val page2HintShownAt = ui.mainClock.currentTime
            assertSnackbarAboveBottom(checkingText)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)

            checkGate = null
            page2Gate.second.complete(Unit)
            ui.waitUntil(20_000) {
                ui.onNodeWithTag("editor-tab-4").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.StateDescription) == noSourcesText
            }
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText(checkingText).fetchSemanticsNodes().isEmpty()
            }
            assertTrue(
                "Checking hint should clear promptly on CHECKING -> UNAVAILABLE",
                ui.mainClock.currentTime - page2HintShownAt < 2_000L
            )
            ui.onNodeWithText(noSourcesText).assertDoesNotExist()
            assertEquals(beforePage2CheckCount + 1, brushCheckCount)
            assertDisabledBrushAccessibility(noSourcesText)
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText(noSourcesText).fetchSemanticsNodes().isNotEmpty()
            }
            assertSnackbarAboveBottom(noSourcesText)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(beforePage2CheckCount + 1, brushCheckCount)
            assertEquals(checkingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(checkingCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            checkGate?.second?.complete(Unit)
            checkGate = null
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun disabledBrushSnackbarDeduplicatesYieldsToBusinessErrorsAndClearsOnPageChange() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 snackbar policy") }
        val pages = seedPages(source, document.id, 2)
        val editor = EditorViewModel(app, SavedStateHandle())
        var targetPage by mutableStateOf(pages[0])
        var targetSession by mutableStateOf("snackbar-page-1")
        var pageSwitchDraftGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.DRAFT) {
                val gate = pageSwitchDraftGate
                if (gate != null) {
                    gate.first.complete(Unit)
                    gate.second.await()
                }
            }
        }

        val brushRequiresResult = context.getString(R.string.brush_requires_result)
        val editorError = context.getString(R.string.editor_error)

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = targetPage,
                    session = targetSession,
                    close = { nextPage ->
                        if (nextPage != null) {
                            targetPage = nextPage
                            targetSession = "snackbar-page-$nextPage"
                        }
                    },
                    vm = editor,
                    initialPageIds = pages
                )
            }
        }

        try {
            awaitEnabled("editor-tab-0")
            val settledBottom = heightOf("workspace-bottom")
            val settledCanvas = heightOf("workspace-visual-canvas")

            // 1. Rapid repeated clicks show a single Short Snackbar without queuing duplicates.
            ui.mainClock.autoAdvance = false
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.mainClock.advanceTimeBy(300)
            assertEquals(1, ui.onAllNodesWithText(brushRequiresResult).fetchSemanticsNodes().size)
            assertSnackbarAboveBottom(brushRequiresResult)
            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)

            repeat(3) {
                ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
                ui.mainClock.advanceTimeBy(100)
                assertEquals(1, ui.onAllNodesWithText(brushRequiresResult).fetchSemanticsNodes().size)
                assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
                assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)
            }

            ui.mainClock.advanceTimeBy(4_400)
            assertEquals(0, ui.onAllNodesWithText(brushRequiresResult).fetchSemanticsNodes().size)
            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)
            ui.mainClock.autoAdvance = true

            // 2. Business error dismisses active brush hint and blocks brush hints while error is visible.
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)

            editor.beforeWrite = { throw IOException("Injected physicalSize write failure") }
            ui.runOnIdle { editor.physicalSize(MmSize(210.0, 297.0)) }
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText(editorError).fetchSemanticsNodes().isNotEmpty()
            }
            assertSnackbarAboveBottom(editorError)
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(editorError)
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()

            // Dismiss business error before checking page transition cleanup.
            ui.mainClock.autoAdvance = false
            ui.mainClock.advanceTimeBy(5_000)
            ui.mainClock.autoAdvance = true
            ui.onNodeWithText(editorError).assertDoesNotExist()

            // 3. Switching page immediately clears active brush hint before next page settles.
            editor.beforeWrite = {}
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)

            val switchGate = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            pageSwitchDraftGate = switchGate
            ui.onNodeWithTag("editor-next").performClick()

            ui.waitUntil(20_000) { switchGate.first.isCompleted }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)

            pageSwitchDraftGate = null
            switchGate.second.complete(Unit)
            awaitEnabled("editor-tab-0")
            ui.onNodeWithTag("editor-page-count")
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 2))
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            ui.mainClock.autoAdvance = true
            pageSwitchDraftGate?.second?.complete(Unit)
            pageSwitchDraftGate = null
            editor.beforeWrite = {}
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun snapshotFailureAndRetryKeepExactBottomAndCanvasHeight() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 snapshot retry") }
        val pages = seedPages(source, document.id, 2)
        val editor = EditorViewModel(app, SavedStateHandle())
        var failSnapshot = true
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.SNAPSHOT && failSnapshot) {
                throw IOException("Injected snapshot failure")
            }
        }
        val brushRequiresResult = context.getString(R.string.brush_requires_result)
        val editorError = context.getString(R.string.editor_error)

        fun expireActiveErrorSnackbar() {
            ui.mainClock.autoAdvance = false
            try {
                ui.mainClock.advanceTimeBy(5_000)
            } finally {
                ui.mainClock.autoAdvance = true
            }
            ui.onNodeWithText(editorError).assertDoesNotExist()
        }

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = pages[0],
                    session = "snapshot-fail",
                    close = {},
                    vm = editor,
                    initialPageIds = pages
                )
            }
        }

        try {
            // Initial SNAPSHOT failure before any preview loaded.
            awaitEnabled("editor-preview-retry")
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            val baselineBottom = heightOf("workspace-bottom")
            val baselineCanvas = heightOf("workspace-visual-canvas")

            // Retry recovers with identical chrome and canvas heights.
            failSnapshot = false
            ui.onNodeWithTag("editor-preview-retry").performClick()
            awaitEnabled("editor-tab-0")
            (0..3).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            expireActiveErrorSnackbar()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            // Mid-session SNAPSHOT failure during edit must also preserve exact heights and dismiss brush hint.
            failSnapshot = true
            ui.runOnIdle { editor.adjustment(Adjustment(brightness = 10)) }
            awaitEnabled("editor-preview-retry")
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()

            // Second recovery preserves exact heights and re-enables unavailable brush Snackbar hint.
            failSnapshot = false
            ui.onNodeWithTag("editor-preview-retry").performClick()
            awaitEnabled("editor-tab-0")
            (0..3).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)

            expireActiveErrorSnackbar()
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)
            assertEquals(baselineBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(baselineCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            ui.mainClock.autoAdvance = true
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun closingEditorKeepsBottomChromeWithoutPreviewFailedFlashAndReleasesOnDispose() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 close stability") }
        val pages = seedPages(source, document.id, 2)
        val editor = EditorViewModel(app, SavedStateHandle())
        var mounted by mutableStateOf(true)
        var closeCount by mutableIntStateOf(0)
        val brushRequiresResult = context.getString(R.string.brush_requires_result)

        ui.setContent {
            MaterialTheme {
                if (mounted) {
                    EditorScreen(
                        pageId = pages[0],
                        session = "close-stability",
                        close = { closeCount++ },
                        vm = editor,
                        initialPageIds = pages
                    )
                }
            }
        }

        try {
            awaitEnabled("editor-done")
            val settledBottom = heightOf("workspace-bottom")
            val settledCanvas = heightOf("workspace-visual-canvas")

            ui.onNodeWithTag("editor-done").performClick()
            ui.waitUntil(20_000) { editor.state.value.closed && closeCount == 1 }

            assertEquals(settledBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(settledCanvas, heightOf("workspace-visual-canvas"), 1f)
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            ui.onNodeWithTag("editor-done").assertIsNotEnabled()
            ui.onNodeWithTag("editor-back").assertIsNotEnabled()
            ui.onNodeWithText(context.getString(R.string.preview_failed)).assertDoesNotExist()

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushRequiresResult).assertDoesNotExist()
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()

            ui.runOnIdle {
                editor.openGeometry(CanvasAnchor())
                editor.setPanel(EditorPanel.ADJUST)
            }
            ui.waitForIdle()
            assertEquals(WorkspaceMode.EDIT, editor.state.value.workspace.mode)
            assertNull(editor.state.value.tool)

            ui.runOnIdle { mounted = false }
            ui.waitForIdle()
            val disposedState = editor.state.value
            assertTrue(disposedState.closed)
            assertNull(disposedState.snapshot)
            assertNull(disposedState.bitmap)
            assertTrue(disposedState.pageIds.isEmpty())
        } finally {
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun snapshotCloseKeepsVerifiedEntryPixelsUntilUnmount() =
        closeWhileLoading(EditorPreviewStage.SNAPSHOT, withThumbnail = true)

    @Test
    fun bitmapCloseKeepsVerifiedEntryPixelsUntilUnmount() =
        closeWhileLoading(EditorPreviewStage.BITMAP, withThumbnail = true)

    @Test
    fun snapshotCloseWithoutThumbnailKeepsTheCanvasNeutral() =
        closeWhileLoading(EditorPreviewStage.SNAPSHOT, withThumbnail = false)

    @Test
    fun bitmapCloseWithRejectedThumbnailKeepsTheCanvasNeutral() =
        closeWhileLoading(EditorPreviewStage.BITMAP, withThumbnail = true, staleThumbnail = true)

    private fun closeWhileLoading(
        stage: EditorPreviewStage,
        withThumbnail: Boolean,
        staleThumbnail: Boolean = false
    ) {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 close during ${stage.name}") }
        val page = seedPages(source, document.id, 1).single()
        val session = "loading-close"
        val entry = if (withThumbnail) runBlocking {
            val head = checkNotNull(source.documents.observeHead(page).first())
            val snapshot = source.documents.renderSnapshot(page)
            val bitmap = source.renderer.render(snapshot, RenderSpec(maxEdge = 96))
            val expectedHead = if (staleThumbnail) head.copy(generation = head.generation + 1) else head
            EditorEntryPreview(session, PageThumbnailRaster(snapshot.page, expectedHead, snapshot.geometry, false, bitmap))
        } else null
        val editor = EditorViewModel(app, SavedStateHandle())
        val previewEntered = CompletableDeferred<Unit>()
        val previewCancelled = CompletableDeferred<Unit>()
        editor.beforePreview = {
            if (it == stage) {
                previewEntered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    previewCancelled.complete(Unit)
                }
            }
        }
        var mounted by mutableStateOf(true)
        var closeCount by mutableIntStateOf(0)
        ui.setContent {
            MaterialTheme {
                if (mounted) EditorScreen(pageId = page, session = session, vm = editor,
                    entryPreview = entry, close = { closeCount++ })
            }
        }

        fun canvasPixel(): Int {
            val bitmap = ui.onNodeWithTag("workspace-visual-canvas").captureToImage().asAndroidBitmap()
            return try {
                bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            } finally {
                bitmap.recycle()
            }
        }

        try {
            ui.waitUntil(20_000) { previewEntered.isCompleted }
            awaitEnabled("editor-back")
            val validEntry = withThumbnail && !staleThumbnail
            val thumbnail = ui.onNodeWithTag("editor-entry-preview")
            val before = if (validEntry) {
                thumbnail.assertIsDisplayed()
                canvasPixel()
            } else null
            if (!validEntry) thumbnail.assertDoesNotExist()

            ui.onNodeWithTag("editor-back").performClick()
            // The host acknowledges close and deliberately keeps the editor mounted.
            ui.waitUntil(20_000) { editor.state.value.closed && closeCount == 1 && previewCancelled.isCompleted }
            assertNull(editor.state.value.bitmap)
            ui.onNodeWithTag("workspace-visual-canvas").assertIsDisplayed()
            ui.onNodeWithText(context.getString(R.string.preview_failed)).assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-retry").assertDoesNotExist()
            if (validEntry) {
                thumbnail.assertIsDisplayed()
                assertEquals(before, canvasPixel())
            } else {
                thumbnail.assertDoesNotExist()
                if (stage == EditorPreviewStage.BITMAP) ui.onNodeWithTag("editor-preview-empty").assertIsDisplayed()
            }

            if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true" && stage == EditorPreviewStage.SNAPSHOT && validEntry) {
                val directory = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
                val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
                try {
                    File(directory, "p1c1-s05-closed.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally {
                    bitmap.recycle()
                }
            }
            ui.runOnIdle { mounted = false }
            ui.onNodeWithTag("workspace-visual-canvas").assertDoesNotExist()
            assertNull(entry?.candidate)
            assertEquals(1, closeCount)
        } finally {
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun narrowScreenAndLargeFontKeepBottomAndCanvasHeightStableThroughLoadAndSnackbar() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 narrow 200 percent font") }
        val pages = seedPages(source, document.id, 2)
        val editor = EditorViewModel(app, SavedStateHandle())
        val draftEntered = CompletableDeferred<Unit>()
        val draftRelease = CompletableDeferred<Unit>()
        val snapshotEntered = CompletableDeferred<Unit>()
        val snapshotRelease = CompletableDeferred<Unit>()
        val bitmapEntered = CompletableDeferred<Unit>()
        val bitmapRelease = CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            when (stage) {
                EditorPreviewStage.DRAFT -> {
                    draftEntered.complete(Unit)
                    draftRelease.await()
                }
                EditorPreviewStage.SNAPSHOT -> {
                    snapshotEntered.complete(Unit)
                    snapshotRelease.await()
                }
                EditorPreviewStage.BITMAP -> {
                    bitmapEntered.complete(Unit)
                    bitmapRelease.await()
                }
                else -> Unit
            }
        }
        val brushRequiresResult = context.getString(R.string.brush_requires_result)

        ui.setContent {
            MaterialTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)
                ) {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        EditorScreen(
                            pageId = pages[0],
                            session = "narrow-large-font",
                            close = {},
                            vm = editor,
                            initialPageIds = pages
                        )
                    }
                }
            }
        }

        try {
            ui.waitUntil(20_000) { draftEntered.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            val draftBottom = heightOf("workspace-bottom")
            val draftCanvas = heightOf("workspace-visual-canvas")

            draftRelease.complete(Unit)
            ui.waitUntil(20_000) { snapshotEntered.isCompleted }
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            snapshotRelease.complete(Unit)
            ui.waitUntil(20_000) { bitmapEntered.isCompleted }
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            bitmapRelease.complete(Unit)
            awaitEnabled("editor-tab-0")
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            assertSnackbarAboveBottom(brushRequiresResult)
            assertEquals(draftBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(draftCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            draftRelease.complete(Unit)
            snapshotRelease.complete(Unit)
            bitmapRelease.complete(Unit)
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun savedPositionAndTotalDisplayBeforeRoomPageIdsLoad() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 saved count hint") }
        val pages = seedPages(source, document.id, 3)
        val editor = EditorViewModel(app, SavedStateHandle())
        val draftEntered = CompletableDeferred<Unit>()
        val draftRelease = CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.DRAFT) {
                draftEntered.complete(Unit)
                draftRelease.await()
            }
        }

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = pages[1],
                    session = "saved-count-only",
                    close = {},
                    vm = editor,
                    initialPageIds = emptyList(),
                    initialPagePosition = 2,
                    initialPageTotal = 3
                )
            }
        }

        try {
            ui.waitUntil(20_000) { draftEntered.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 3))
            ui.onNodeWithTag("editor-previous").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsDisplayed().assertIsNotEnabled()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            val loadingBottom = heightOf("workspace-bottom")
            val loadingCanvas = heightOf("workspace-visual-canvas")

            draftRelease.complete(Unit)
            awaitEnabled("editor-tab-0")
            ui.onNodeWithTag("editor-page-count").assertIsEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 3))
            ui.onNodeWithTag("editor-previous").assertIsEnabled()
            ui.onNodeWithTag("editor-next").assertIsEnabled()
            assertEquals(loadingBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(loadingCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            draftRelease.complete(Unit)
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }
}
