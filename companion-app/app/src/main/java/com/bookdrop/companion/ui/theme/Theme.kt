package com.bookdrop.companion.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF1E3A2F),
    onPrimary = Color(0xFFF6F2EA),
    primaryContainer = Color(0xFFD6E5DD),
    onPrimaryContainer = Color(0xFF0E2119),
    secondary = Color(0xFF8A5A2B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF4E1CC),
    onSecondaryContainer = Color(0xFF341E07),
    background = Color(0xFFF7F4EE),
    onBackground = Color(0xFF1A1C1A),
    surface = Color(0xFFFCFAF6),
    onSurface = Color(0xFF1A1C1A),
    surfaceVariant = Color(0xFFEBE6DC),
    onSurfaceVariant = Color(0xFF494842),
    outline = Color(0xFFCBC4B7),
    error = Color(0xFFA63232),
    onError = Color(0xFFFFFFFF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9AC5AF),
    onPrimary = Color(0xFF0C231A),
    primaryContainer = Color(0xFF234236),
    onPrimaryContainer = Color(0xFFD6E5DD),
    secondary = Color(0xFFE0B280),
    onSecondary = Color(0xFF3E2406),
    secondaryContainer = Color(0xFF563718),
    onSecondaryContainer = Color(0xFFF8E4CE),
    background = Color(0xFF121412),
    onBackground = Color(0xFFE9E5DD),
    surface = Color(0xFF1A1D1A),
    onSurface = Color(0xFFE9E5DD),
    surfaceVariant = Color(0xFF282B27),
    onSurfaceVariant = Color(0xFFC3BEB4),
    outline = Color(0xFF4A4D47),
    error = Color(0xFFF28B82),
    onError = Color(0xFF4B1010),
)

@Composable
fun BookDropTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
