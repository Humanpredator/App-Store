package dev.appstore.client.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Fallback palette for phones without dynamic colour (Android 11 and older).
private val Light = lightColorScheme(
    primary = Color(0xFF2F5BD8),
    secondary = Color(0xFF575E71),
    tertiary = Color(0xFF00696E),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFB4C5FF),
    secondary = Color(0xFFBFC6DC),
    tertiary = Color(0xFF80D4D9),
)

@Composable
fun StoreTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> {
            val ctx = LocalContext.current
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        }
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = colors, content = content)
}
