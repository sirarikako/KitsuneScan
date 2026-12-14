package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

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

    private fun seedAlignedRestoration(source: ScanData, pageId: String) = runBlocking {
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
            241
        )
        val applied = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId, row)
        source.documents.commitDraft(pageId, applied.token, applied.generation)
    }

    private fun heightOf(tag: String): Float =
        ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.height

    private fun awaitEnabled(tag: String) = ui.waitUntil(20_000) {
        ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun initialEntryKeepsCompleteBottomChromeAndStableCanvasHeightAcrossAsyncLoadAndZeroMotion() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 bottom chrome entry") }
        val pages = seedPages(source, document.id, 2)
        seedAlignedRestoration(source, pages[1])
        val editor = EditorViewModel(app, SavedStateHandle())
        var useLiveEditor by mutableStateOf(false)
        var targetPage by mutableStateOf(pages[0])
        var targetSession by mutableStateOf("entry-unrestored")
        var hintAccess by mutableStateOf<BrushAccess?>(BrushAccess.NO_ALIGNED_RESULT)

        val snapshotEntered = CompletableDeferred<Unit>()
        val snapshotRelease = CompletableDeferred<Unit>()
        val bitmapEntered = CompletableDeferred<Unit>()
        val bitmapRelease = CompletableDeferred<Unit>()
        val page2BitmapEntered = CompletableDeferred<Unit>()
        val page2BitmapRelease = CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            when (stage) {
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
                if (!useLiveEditor) {
                    val snack = remember { SnackbarHostState() }
                    val host = rememberEditorWorkspaceHost(snack)
                    val anchor = rememberWorkspaceAnchor(targetPage, null)
                    DraftWorkspace(
                        state = EditorState(sessionId = targetSession, pageId = targetPage, pageIds = pages),
                        vm = editor,
                        workspaceHost = host,
                        ordinaryAnchor = anchor,
                        visualIdentity = null,
                        initialBrushAccess = hintAccess,
                        leave = {},
                        back = {},
                        onDone = {},
                        onSize = {}
                    )
                } else {
                    EditorScreen(
                        pageId = targetPage,
                        session = targetSession,
                        close = {},
                        vm = editor,
                        initialPageIds = pages,
                        initialBrushAccess = hintAccess
                    )
                }
            }
        }

        try {
            // Frame 1 with draft == null and snapshot == null must already show pager + 5 tools.
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-previous").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
            val frame1Bottom = heightOf("workspace-bottom")
            val frame1Canvas = heightOf("workspace-visual-canvas")

            // Live editor paused before SNAPSHOT: draft != null, snapshot == null.
            useLiveEditor = true
            ui.waitUntil(20_000) { snapshotEntered.isCompleted }
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
            assertEquals(frame1Bottom, heightOf("workspace-bottom"), 1f)
            assertEquals(frame1Canvas, heightOf("workspace-visual-canvas"), 1f)

            // Paused before BITMAP: snapshot != null, bitmap == null.
            snapshotRelease.complete(Unit)
            ui.waitUntil(20_000) { bitmapEntered.isCompleted }
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
            assertEquals(frame1Bottom, heightOf("workspace-bottom"), 1f)
            assertEquals(frame1Canvas, heightOf("workspace-visual-canvas"), 1f)

            // Settled: bitmap != null, busy == false.
            bitmapRelease.complete(Unit)
            awaitEnabled("editor-tab-0")
            (0..3).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            ui.onNodeWithTag("editor-previous").assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
            assertEquals(frame1Bottom, heightOf("workspace-bottom"), 1f)
            assertEquals(frame1Canvas, heightOf("workspace-visual-canvas"), 1f)

            // Restored page with system animations disabled (scaleFactor = 0f).
            editor.beforePreview = { stage ->
                if (stage == EditorPreviewStage.BITMAP) {
                    page2BitmapEntered.complete(Unit)
                    page2BitmapRelease.await()
                }
            }
            ui.runOnIdle {
                motion.scaleFactor = 0f
                useLiveEditor = false
                targetPage = pages[1]
                targetSession = "entry-restored"
                hintAccess = BrushAccess.AVAILABLE
            }
            ui.waitForIdle()
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 2))
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            val restoredBottom = heightOf("workspace-bottom")
            val restoredCanvas = heightOf("workspace-visual-canvas")

            ui.runOnIdle { useLiveEditor = true }
            ui.waitUntil(20_000) { page2BitmapEntered.isCompleted }
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(restoredBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(restoredCanvas, heightOf("workspace-visual-canvas"), 1f)

            page2BitmapRelease.complete(Unit)
            awaitEnabled("editor-tab-4")
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-previous").assertIsEnabled()
            ui.onNodeWithTag("editor-next").assertIsNotEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(restoredBottom, heightOf("workspace-bottom"), 1f)
            assertEquals(restoredCanvas, heightOf("workspace-visual-canvas"), 1f)
        } finally {
            snapshotRelease.complete(Unit)
            bitmapRelease.complete(Unit)
            page2BitmapRelease.complete(Unit)
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun unknownPageIdsDisplaysPlaceholderUntilLoaded() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 unknown page count") }
        val pages = seedPages(source, document.id, 3)
        val editor = EditorViewModel(app, SavedStateHandle())
        var useLiveEditor by mutableStateOf(false)

        ui.setContent {
            MaterialTheme {
                if (!useLiveEditor) {
                    val snack = remember { SnackbarHostState() }
                    val host = rememberEditorWorkspaceHost(snack)
                    val anchor = rememberWorkspaceAnchor(pages[1], null)
                    DraftWorkspace(
                        state = EditorState(sessionId = "unknown-count", pageId = pages[1], pageIds = emptyList()),
                        vm = editor,
                        workspaceHost = host,
                        ordinaryAnchor = anchor,
                        visualIdentity = null,
                        leave = {},
                        back = {},
                        onDone = {},
                        onSize = {}
                    )
                } else {
                    EditorScreen(
                        pageId = pages[1],
                        session = "unknown-count",
                        close = {},
                        vm = editor,
                        initialPageIds = emptyList()
                    )
                }
            }
        }

        try {
            val unknownText = context.getString(R.string.editor_page_count_unknown)
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(unknownText)
            ui.onNodeWithText("1 / 1").assertDoesNotExist()
            ui.onNodeWithTag("editor-previous").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-next").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }

            useLiveEditor = true
            awaitEnabled("editor-tab-0")
            ui.onNodeWithTag("editor-page-count").assertIsEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 2, 3))
            ui.onNodeWithTag("editor-previous").assertIsEnabled()
            ui.onNodeWithTag("editor-next").assertIsEnabled()
        } finally {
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

        ui.setContent {
            MaterialTheme {
                if (mounted) {
                    EditorScreen(
                        pageId = pages[0],
                        session = "close-stability",
                        close = { closeCount++ },
                        vm = editor,
                        initialPageIds = pages,
                        initialBrushAccess = BrushAccess.NO_ALIGNED_RESULT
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
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
            ui.onNodeWithTag("editor-done").assertIsNotEnabled()
            ui.onNodeWithTag("editor-back").assertIsNotEnabled()
            ui.onNodeWithText(context.getString(R.string.preview_failed)).assertDoesNotExist()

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
    fun snapshotPreviewFailureKeepsBottomChromeAndRecoversOnRetry() {
        val app = context.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("S05 snapshot retry") }
        val pages = seedPages(source, document.id, 2)
        val editor = EditorViewModel(app, SavedStateHandle())
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.SNAPSHOT) throw IOException("Injected snapshot failure")
        }

        ui.setContent {
            MaterialTheme {
                EditorScreen(
                    pageId = pages[0],
                    session = "snapshot-fail",
                    close = {},
                    vm = editor,
                    initialPageIds = pages,
                    initialBrushAccess = BrushAccess.NO_ALIGNED_RESULT
                )
            }
        }

        try {
            awaitEnabled("editor-preview-retry")
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(context.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }

            editor.beforePreview = {}
            ui.onNodeWithTag("editor-preview-retry").performClick()
            awaitEnabled("editor-tab-0")
            (0..3).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsEnabled() }
            ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            ui.onNodeWithTag("editor-brush-reason").assertIsDisplayed()
        } finally {
            editor.beforePreview = {}
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }
}
