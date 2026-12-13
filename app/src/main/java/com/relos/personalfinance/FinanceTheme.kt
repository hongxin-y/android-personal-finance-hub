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
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalTextApi::class)
private val LedgerSans = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(R.font.noto_sans_sc, weight = weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    },
)

// Scheme A · Grey Moonlight Studio. These source tokens are intentionally exact.
// Functional companions keep text and controls readable without mutating the
// personal preference colors used for grouping and selection.
private val MoonlightGrey01 = Color(0xFFE2E2E9)
private val MoonlightBlue01 = Color(0xFFBAD3EF)
private val MoonlightGrey02 = Color(0xFFC5C3CC)
private val MoonlightLavender01 = Color(0xFFAEB1C9)
private val MoonlightCanvas = Color(0xFFF4F5F8)
private val MoonlightInk = Color(0xFF1B202C)
private val MoonlightSecondaryInk = Color(0xFF434B5C)
private val MoonlightMutedInk = Color(0xFF525B6E)
private val MoonlightAction = Color(0xFF21436B)

private val LightLedgerColors = lightColorScheme(
    primary = MoonlightAction, onPrimary = Color.White,
    primaryContainer = MoonlightBlue01, onPrimaryContainer = MoonlightInk,
    secondary = MoonlightMutedInk, onSecondary = Color.White,
    secondaryContainer = MoonlightGrey01, onSecondaryContainer = MoonlightInk,
    tertiary = MoonlightLavender01, onTertiary = MoonlightInk,
    tertiaryContainer = MoonlightGrey02, onTertiaryContainer = MoonlightInk,
    error = Color(0xFF991B1B), onError = Color.White,
    errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF791B1B),
    background = MoonlightCanvas, onBackground = MoonlightInk,
    surface = Color(0xFFFFFFFF), onSurface = MoonlightInk,
    surfaceVariant = MoonlightGrey01, onSurfaceVariant = MoonlightSecondaryInk,
    surfaceContainerLow = MoonlightCanvas, surfaceContainer = Color(0xFFECEEF4),
    surfaceContainerHigh = MoonlightGrey01, surfaceContainerHighest = MoonlightGrey02,
    outline = Color(0xFF7E8195), outlineVariant = MoonlightGrey02,
)
private val DarkLedgerColors = darkColorScheme(
    primary = MoonlightBlue01, onPrimary = MoonlightInk,
    primaryContainer = Color(0xFF434B5C), onPrimaryContainer = MoonlightCanvas,
    secondary = MoonlightLavender01, onSecondary = MoonlightInk,
    secondaryContainer = Color(0xFF2D3342), onSecondaryContainer = MoonlightCanvas,
    tertiary = MoonlightGrey02, onTertiary = MoonlightInk,
    tertiaryContainer = Color(0xFF3A3F4D), onTertiaryContainer = MoonlightCanvas,
    error = Color(0xFFFFB4AB), onError = Color(0xFF601410),
    errorContainer = Color(0xFF532927), onErrorContainer = Color(0xFFFFDAD4),
    background = MoonlightInk, onBackground = MoonlightCanvas,
    surface = Color(0xFF242A38), onSurface = MoonlightCanvas,
    surfaceVariant = Color(0xFF2D3342), onSurfaceVariant = Color(0xFFD2D5DE),
    surfaceContainerLow = Color(0xFF242A38), surfaceContainer = Color(0xFF2D3342),
    surfaceContainerHigh = Color(0xFF353B4B), surfaceContainerHighest = Color(0xFF3A3F4D),
    outline = Color(0xFF9199AF), outlineVariant = Color(0xFF525B6E),
)

/**
 * 审计 U-03：主题在 App 内可选，而不是只能跟随系统。
 * 只影响显示，不写入任何账本数据。
 */
internal enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

internal object ThemeModeStore {
    private const val FILE = "summary_preferences"
    private const val KEY = "theme_mode_main"

    fun load(context: android.content.Context): ThemeMode = runCatching {
        val raw = context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE).getString(KEY, null)
        ThemeMode.entries.firstOrNull { it.name == raw }
    }.getOrNull() ?: ThemeMode.SYSTEM

    fun save(context: android.content.Context, mode: ThemeMode) {
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
    }

    fun isDark(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
}

@Composable
internal fun FinanceTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkLedgerColors else LightLedgerColors,
        typography = Typography(
            displaySmall = TextStyle(fontFamily = LedgerSans, fontSize = 32.sp, lineHeight = 39.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
            headlineSmall = TextStyle(fontFamily = LedgerSans, fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.45).sp),
            titleLarge = TextStyle(fontFamily = LedgerSans, fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            titleMedium = TextStyle(fontFamily = LedgerSans, fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
            titleSmall = TextStyle(fontFamily = LedgerSans, fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
            bodyLarge = TextStyle(fontFamily = LedgerSans, fontSize = 14.sp, lineHeight = 22.sp),
            bodyMedium = TextStyle(fontFamily = LedgerSans, fontSize = 14.sp, lineHeight = 21.sp),
            bodySmall = TextStyle(fontFamily = LedgerSans, fontSize = 12.sp, lineHeight = 18.sp),
            labelLarge = TextStyle(fontFamily = LedgerSans, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
            labelMedium = TextStyle(fontFamily = LedgerSans, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
            labelSmall = TextStyle(fontFamily = LedgerSans, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        ),
        shapes = Shapes(extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp)),
        content = {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
        },
    )
}
