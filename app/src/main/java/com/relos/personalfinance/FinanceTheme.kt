package com.relos.personalfinance

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightLedgerColors = lightColorScheme(
    primary = Color(0xFF147D5B), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2F3EA), onPrimaryContainer = Color(0xFF15583F),
    secondary = Color(0xFF52675C), secondaryContainer = Color(0xFFEAF0EC),
    background = Color(0xFFF7F9F7), onBackground = Color(0xFF18251E),
    surface = Color.White, onSurface = Color(0xFF18251E),
    surfaceVariant = Color(0xFFEEF3EF), onSurfaceVariant = Color(0xFF728078),
    outline = Color(0xFFBBC9C0), outlineVariant = Color(0xFFE8EDE9),
)
private val DarkLedgerColors = darkColorScheme(
    primary = Color(0xFF83D7AE), onPrimary = Color(0xFF093925),
    primaryContainer = Color(0xFF203E30), onPrimaryContainer = Color(0xFFA5E8C4),
    secondary = Color(0xFFB2C8BA), secondaryContainer = Color(0xFF29382F),
    background = Color(0xFF101612), onBackground = Color(0xFFE6EEE8),
    surface = Color(0xFF18201B), onSurface = Color(0xFFE6EEE8),
    surfaceVariant = Color(0xFF233027), onSurfaceVariant = Color(0xFF9DADA2),
    outline = Color(0xFF506457), outlineVariant = Color(0xFF2C382F),
)

@Composable
internal fun FinanceTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkLedgerColors else LightLedgerColors,
        typography = Typography(
            headlineSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold),
            titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
            titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
            bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 23.sp),
            bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 21.sp),
            bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 18.sp),
            labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            labelSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 11.sp, fontWeight = FontWeight.Medium),
        ),
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(18.dp), large = RoundedCornerShape(24.dp)),
        content = {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
        },
    )
}
