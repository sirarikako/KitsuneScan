package com.kitsunescan

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.kitsunescan.feature.documents.DocumentScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { KitsuneScanTheme { DocumentScreen(this) } }
    }
}

@Composable
private fun KitsuneScanTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFFD0BCFF), onPrimary = Color(0xFF38265B),
            primaryContainer = Color(0xFF4F3D73), onPrimaryContainer = Color(0xFFEBDDFF),
            surface = Color(0xFF141218))
    } else {
        lightColorScheme(primary = Color(0xFF67558D), onPrimary = Color.White,
            primaryContainer = Color(0xFFEBDDFF), onPrimaryContainer = Color(0xFF251344),
            surface = Color(0xFFFDF8FF))
    }
    MaterialTheme(colorScheme = colors, content = content)
}
