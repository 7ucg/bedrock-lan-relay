package com.baron.mclan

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

private val Light = lightColorScheme(
    primary = Color(0xFF1B6D2F), onPrimary = Color.White,
    primaryContainer = Color(0xFFA6F5AB), onPrimaryContainer = Color(0xFF00210B),
    secondaryContainer = Color(0xFFD5E8D0), onSecondaryContainer = Color(0xFF101F10),
    background = Color(0xFFFBFDF7), surface = Color(0xFFFBFDF7),
    surfaceContainer = Color(0xFFEFF2EA), surfaceVariant = Color(0xFFDEE5D9),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF8BD991), onPrimary = Color(0xFF00390F),
    primaryContainer = Color(0xFF005319), onPrimaryContainer = Color(0xFFA6F5AB),
    secondaryContainer = Color(0xFF3B4B3A), onSecondaryContainer = Color(0xFFD5E8D0),
    background = Color(0xFF101510), surface = Color(0xFF101510),
    surfaceContainer = Color(0xFF1C211B), surfaceVariant = Color(0xFF424940),
)

@Composable
fun LanRelayTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
