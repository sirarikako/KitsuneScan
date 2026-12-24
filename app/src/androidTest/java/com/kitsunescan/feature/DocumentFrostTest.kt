package com.kitsunescan.feature

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import com.kitsunescan.core.designsystem.CardFrost
import com.kitsunescan.feature.documents.DocumentBackdrop
import com.kitsunescan.feature.documents.LocalCardOpacity
import com.kitsunescan.feature.documents.frostMask
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class DocumentFrostTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun fixedColorBoundarySurvivesStretchAndResume() {
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        android.graphics.Canvas(bitmap).drawRect(0f, 128f, 256f, 256f, android.graphics.Paint().apply {
            color = android.graphics.Color.BLUE
        })
        val artwork = bitmap.asImageBitmap()
        val stretch = mutableStateOf(1f)
        val pivot = mutableStateOf(0f)
        val style = mutableStateOf(CardFrost(12, 50))
        ui.setContent {
            MaterialTheme(colorScheme = lightColorScheme(surface = Color.White)) {
                Box(Modifier.size(180.dp).testTag("viewport").background(Color.White)) {
                    DocumentBackdrop(artwork, style.value) {
                        Box(Modifier.fillMaxSize().frostMask()) {
                            // A deterministic transform inside the mask, independent of device spring timing.
                            Box(Modifier.fillMaxHeight().fillMaxWidth(.5f).graphicsLayer {
                                transformOrigin = TransformOrigin(.5f, pivot.value)
                                scaleY = stretch.value
                            }.background(Color.White.copy(alpha = LocalCardOpacity.current)))
                        }
                    }
                }
            }
        }
        fun checkBoundary(blur: Boolean = true) {
            ui.waitForIdle()
            val pixels = ui.onNodeWithTag("viewport").captureToImage().toPixelMap()
            val mid = pixels.height / 2
            fun contrast(x: Int, y: Int): Float = pixels[x, y].let { it.red - it.blue }
            val card = pixels.width / 4
            val gap = card * 3
            assertTrue(contrast(gap, mid - 3) > .25f && contrast(gap, mid + 3) < -.25f)
            assertTrue(contrast(card, mid - mid / 5) > .08f && contrast(card, mid + mid / 5) < -.08f)
            val edge = abs(contrast(card, if (blur) mid else mid + 3))
            if (blur) assertTrue("Blurred edge contrast: $edge", edge < .10f)
            else assertTrue("Sharp edge contrast: $edge", edge > .20f)
        }
        checkBoundary()
        ui.runOnIdle { stretch.value = 1.35f }
        checkBoundary()
        ui.runOnIdle { pivot.value = 1f }
        checkBoundary()
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        checkBoundary()
        ui.runOnIdle { style.value = CardFrost(12, 0) }
        checkBoundary()
        ui.runOnIdle { style.value = CardFrost(0, 0) }
        checkBoundary(blur = false)
    }
}
