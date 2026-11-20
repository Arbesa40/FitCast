package com.fitcast.sender.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class AppScreen { HOME, SETTINGS, DIAGNOSTICS, KEEP_RUNNING }

// Brand colours, taken from the fitcast logo
object Brand {
    val Red = Color(0xFFD7262E)
    val RedDark = Color(0xFFB01D24)
    val Ink = Color(0xFF1E2127)
    val InkDark = Color(0xFF121418)
    val InkRaised = Color(0xFF23272E)
    val InkLine = Color(0xFF353A42)
}

private val DarkColors = darkColorScheme(
    primary = Brand.Red,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF3A1416),
    onPrimaryContainer = Color(0xFFFFDAD8),
    secondary = Color(0xFFB9BEC7),
    onSecondary = Brand.Ink,
    secondaryContainer = Brand.InkRaised,
    onSecondaryContainer = Color(0xFFE6E8EB),
    background = Brand.InkDark,
    onBackground = Color(0xFFF1F2F4),
    surface = Brand.InkDark,
    onSurface = Color(0xFFF1F2F4),
    surfaceVariant = Brand.Ink,
    onSurfaceVariant = Color(0xFFA3A8B1),
    surfaceContainer = Brand.Ink,
    surfaceContainerHigh = Brand.InkRaised,
    outline = Brand.InkLine,
    outlineVariant = Brand.InkLine,
    error = Color(0xFFFF8A80),
)

private val LightColors = lightColorScheme(
    primary = Brand.Red,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD8),
    onPrimaryContainer = Color(0xFF410004),
    secondary = Color(0xFF5B6069),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE9EBEE),
    onSecondaryContainer = Brand.Ink,
    background = Color(0xFFF6F6F8),
    onBackground = Brand.Ink,
    surface = Color(0xFFF6F6F8),
    onSurface = Brand.Ink,
    surfaceVariant = Color.White,
    onSurfaceVariant = Color(0xFF5B6069),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFEFF0F3),
    outline = Color(0xFFD5D8DD),
    outlineVariant = Color(0xFFE3E5E9),
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
)

// fitcast theme: brand red on charcoal (dark) or on light grey (light)
@Composable
fun FitCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        shapes = AppShapes,
        content = content,
    )
}
