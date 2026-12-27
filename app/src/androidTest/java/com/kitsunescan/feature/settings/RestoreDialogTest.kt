package com.kitsunescan.feature.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.kitsunescan.core.data.RestoreMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RestoreDialogTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun replacementRequiresSecondConfirmation() {
        var mode: RestoreMode? = null
        ui.setContent { RestoreDialog(true, 2, 3, {}) { mode = it } }
        ui.onNodeWithTag("restore-append").assertIsSelected()
        ui.onNodeWithTag("restore-replace").performClick()
        ui.onNodeWithTag("restore-confirm").performClick()
        ui.onNodeWithTag("restore-cancel").performClick()
        ui.onNodeWithTag("restore-replace").assertIsSelected()
        ui.onNodeWithTag("restore-confirm").performClick()
        ui.runOnIdle { assertNull(mode) }
        ui.onNodeWithTag("restore-confirm").performClick()
        ui.runOnIdle { assertEquals(RestoreMode.REPLACE, mode) }
    }

    @Test fun settingsOnlyHasNoDocumentOptions() {
        ui.setContent { RestoreDialog(false, 0, 0, {}) {} }
        ui.onNodeWithTag("restore-append").assertDoesNotExist()
        ui.onNodeWithTag("restore-replace").assertDoesNotExist()
    }
}
