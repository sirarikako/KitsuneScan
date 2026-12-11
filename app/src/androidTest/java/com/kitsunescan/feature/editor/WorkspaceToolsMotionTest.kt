package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.Adjustment
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class WorkspaceToolsMotionTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor: Float = 1f
    }
    @get:Rule val ui = createComposeRule(effectContext = motion)

    @Test fun toolHeightAndActionStayConsistentWhenMotionIsEnabledDisabledOrInterrupted() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Workspace motion test") }
        val editor = EditorViewModel(app, SavedStateHandle())
        val adjustment = Adjustment(brightness = 25)
        val panel = mutableStateOf(EditorPanel.MAIN)
        var applications = 0
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        val image = ByteArrayOutputStream().use { bytes ->
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                bytes.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
        val pages = runBlocking {
            repeat(3) { source.importer.import(document.id, "IMAGE") { ByteArrayInputStream(image) } }
            source.documents.pages(document.id).map { it.id }
        }
        fun openPage(index: Int) {
            ui.runOnIdle { editor.open(pages[index], "motion-$index") }
            runBlocking { withTimeout(20_000) { editor.state.first { !it.busy && it.bitmap != null } } }
        }
        fun assertCommitted(index: Int) {
            val changed = runBlocking { withTimeout(20_000) { editor.state.first { !it.busy && it.dirty } } }
            assertTrue(changed.canUndo)
            assertEquals(adjustment, Adjustment.parse(changed.snapshot?.adjustment?.parametersJson))
            ui.runOnIdle { editor.finish(save = true) }
            runBlocking {
                withTimeout(20_000) { editor.state.first { !it.busy && it.closed } }
                val persisted = source.documents.renderSnapshot(pages[index])
                assertEquals(adjustment, Adjustment.parse(persisted.adjustment?.parametersJson))
                assertEquals(80, persisted.geometry.width)
                assertEquals(120, persisted.geometry.height)
            }
        }
        ui.setContent {
            Column(Modifier.height(400.dp).fillMaxWidth()) {
                Box(Modifier.weight(1f).fillMaxWidth().testTag("motion-canvas"))
                WorkspaceTools(panel.value) { displayed, interactive ->
                    when (displayed) {
                        EditorPanel.ADJUST -> Box(Modifier.height(220.dp)) {
                            Button(
                                enabled = interactive,
                                onClick = {
                                    applications++
                                    editor.adjustment(adjustment)
                                },
                                modifier = Modifier.testTag("motion-confirm")
                            ) { Text("Apply") }
                        }
                        else -> Box(Modifier.height(120.dp))
                    }
                }
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            val canvas = ui.onNodeWithTag("motion-canvas")
            fun canvasHeight() = canvas.getUnclippedBoundsInRoot().let { it.bottom - it.top }
            val initial = canvasHeight()
            val confirm = ui.onNodeWithTag("motion-confirm")
            openPage(0)
            ui.runOnIdle { panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(96)
            val middle = canvasHeight()
            assertTrue(middle < initial)
            assertTrue(middle > 180.dp)
            confirm.assertIsNotEnabled()
            ui.mainClock.advanceTimeBy(360)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()
            assertCommitted(0)

            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(360)
            openPage(1)

            ui.runOnIdle { motion.scaleFactor = 0f; panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(64)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()
            assertCommitted(1)
            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(64)

            openPage(2)
            ui.runOnIdle { motion.scaleFactor = 1f; panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(64)
            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(64)
            ui.runOnIdle { panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(400)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()
            assertCommitted(2)
            ui.runOnIdle { assertEquals(3, applications) }
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }
}
