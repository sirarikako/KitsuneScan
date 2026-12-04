package com.kitsunescan

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.kitsunescan.core.designsystem.KitsuneScanTheme
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.feature.documents.DocumentScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val preferences = UiPreferences(this)
        setContent { KitsuneScanTheme(this, preferences) { DocumentScreen(this) } }
    }
}
