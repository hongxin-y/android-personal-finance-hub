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
    primary = Color(0xFF246B50), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2F2E8), onPrimaryContainer = Color(0xFF154A38),
    secondary = Color(0xFF718176), secondaryContainer = Color(0xFFEEF2ED),
    background = Color(0xFFF3F5F0), onBackground = Color(0xFF20352C),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF20352C),
    surfaceVariant = Color(0xFFEEF2ED), onSurfaceVariant = Color(0xFF718176),
    outline = Color(0xFFDDE5DD), outlineVariant = Color(0xFFDDE5DD),
)
private val DarkLedgerColors = darkColorScheme(
    primary = Color(0xFF83D4A8), onPrimary = Color(0xFF14241B),
    primaryContainer = Color(0xFF254536), onPrimaryContainer = Color(0xFFD0F5DB),
    secondary = Color(0xFFA9B9AC), secondaryContainer = Color(0xFF243329),
    background = Color(0xFF111A15), onBackground = Color(0xFFEDF5ED),
    surface = Color(0xFF19241E), onSurface = Color(0xFFEDF5ED),
    surfaceVariant = Color(0xFF243329), onSurfaceVariant = Color(0xFFA9B9AC),
    outline = Color(0xFF34473B), outlineVariant = Color(0xFF34473B),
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
            headlineSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp),
            titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
            titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
            bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 23.sp),
            bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 21.sp),
            bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 19.sp),
            labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            labelSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        ),
        shapes = Shapes(small = RoundedCornerShape(11.dp), medium = RoundedCornerShape(17.dp), large = RoundedCornerShape(23.dp)),
        content = {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
        },
    )
}
