package com.jacky.teslahotspot.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme

private val TeslaRed = Color(0xFFE31937)
private val SlateBlue = Color(0xFF1F6FEB)
private val EmeraldOk = Color(0xFF10B981)

private val DarkPalette = darkColorScheme(
    primary = TeslaRed,
    secondary = SlateBlue,
    tertiary = EmeraldOk,
    background = Color(0xFF0E1117),
    surface = Color(0xFF161B22),
    surfaceVariant = Color(0xFF21262D)
)

private val LightPalette = lightColorScheme(
    primary = TeslaRed,
    secondary = SlateBlue,
    tertiary = EmeraldOk,
    background = Color(0xFFF6F8FA),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEAEEF2)
)

@Composable
fun TeslaHotspotTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkPalette else LightPalette,
        content = content
    )
}
