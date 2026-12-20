package com.buddy.mobile.ai

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class BuddyThemeMode(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System")
}

enum class BuddyAccentPalette(
    val label: String,
    val darkPrimary: Color,
    val darkOnPrimary: Color,
    val darkPrimaryContainer: Color,
    val darkOnPrimaryContainer: Color,
    val darkSecondary: Color,
    val lightPrimary: Color,
    val lightOnPrimary: Color,
    val lightPrimaryContainer: Color,
    val lightOnPrimaryContainer: Color,
    val lightSecondary: Color
) {
    CYAN(
        label = "Cyber Cyan",
        darkPrimary = Color(0xFF00D4FF),
        darkOnPrimary = Color(0xFF002633),
        darkPrimaryContainer = Color(0xFF063B52),
        darkOnPrimaryContainer = Color(0xFFB8F3FF),
        darkSecondary = Color(0xFFA78BFA),
        lightPrimary = Color(0xFF0284C7),
        lightOnPrimary = Color.White,
        lightPrimaryContainer = Color(0xFFE0F2FE),
        lightOnPrimaryContainer = Color(0xFF0C4A6E),
        lightSecondary = Color(0xFF7C3AED)
    ),
    VIOLET(
        label = "Nebula Violet",
        darkPrimary = Color(0xFFA78BFA),
        darkOnPrimary = Color(0xFF21104C),
        darkPrimaryContainer = Color(0xFF332063),
        darkOnPrimaryContainer = Color(0xFFEDE9FE),
        darkSecondary = Color(0xFF38BDF8),
        lightPrimary = Color(0xFF6D28D9),
        lightOnPrimary = Color.White,
        lightPrimaryContainer = Color(0xFFEDE9FE),
        lightOnPrimaryContainer = Color(0xFF3B0764),
        lightSecondary = Color(0xFF0284C7)
    ),
    EMERALD(
        label = "Emerald Lab",
        darkPrimary = Color(0xFF34D399),
        darkOnPrimary = Color(0xFF022C22),
        darkPrimaryContainer = Color(0xFF064E3B),
        darkOnPrimaryContainer = Color(0xFFD1FAE5),
        darkSecondary = Color(0xFF22D3EE),
        lightPrimary = Color(0xFF059669),
        lightOnPrimary = Color.White,
        lightPrimaryContainer = Color(0xFFD1FAE5),
        lightOnPrimaryContainer = Color(0xFF064E3B),
        lightSecondary = Color(0xFF0891B2)
    ),
    AMBER(
        label = "Solar Amber",
        darkPrimary = Color(0xFFFBBF24),
        darkOnPrimary = Color(0xFF3B2200),
        darkPrimaryContainer = Color(0xFF4A2B04),
        darkOnPrimaryContainer = Color(0xFFFEF3C7),
        darkSecondary = Color(0xFFFB7185),
        lightPrimary = Color(0xFFD97706),
        lightOnPrimary = Color.White,
        lightPrimaryContainer = Color(0xFFFEF3C7),
        lightOnPrimaryContainer = Color(0xFF78350F),
        lightSecondary = Color(0xFFE11D48)
    )
}

@Immutable
data class BuddyAppearanceState(
    val mode: BuddyThemeMode = BuddyThemeMode.DARK,
    val accent: BuddyAccentPalette = BuddyAccentPalette.CYAN,
    val onModeChange: (BuddyThemeMode) -> Unit = {},
    val onAccentChange: (BuddyAccentPalette) -> Unit = {}
)

val LocalBuddyAppearance = staticCompositionLocalOf { BuddyAppearanceState() }

class BuddyThemePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadMode(): BuddyThemeMode {
        val raw = prefs.getString(KEY_MODE, BuddyThemeMode.DARK.name)
        return BuddyThemeMode.entries.firstOrNull { it.name == raw } ?: BuddyThemeMode.DARK
    }

    fun saveMode(mode: BuddyThemeMode) {
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun loadAccent(): BuddyAccentPalette {
        val raw = prefs.getString(KEY_ACCENT, BuddyAccentPalette.CYAN.name)
        return BuddyAccentPalette.entries.firstOrNull { it.name == raw } ?: BuddyAccentPalette.CYAN
    }

    fun saveAccent(accent: BuddyAccentPalette) {
        prefs.edit().putString(KEY_ACCENT, accent.name).apply()
    }

    companion object {
        private const val PREFS_NAME = "buddy_appearance_prefs"
        private const val KEY_MODE = "theme_mode"
        private const val KEY_ACCENT = "accent_palette"
    }
}

object BuddyPalette {
    val MidnightBg = Color(0xFF0A0F1C)
    val DeepSurface = Color(0xFF121A2B)
    val CardSurfaceVariant = Color(0xFF1B263B)
    val ElevatedSurface = Color(0xFF1E293B)
    val ElectricCyan = Color(0xFF00D4FF)
    val DeepCyanContainer = Color(0xFF063B52)
    val CloudViolet = Color(0xFFA78BFA)
    val DeepVioletContainer = Color(0xFF31215E)
    val EmeraldReady = Color(0xFF10B981)
    val DeepEmeraldContainer = Color(0xFF064E3B)
    val CrimsonStop = Color(0xFFEF4444)
    val DeepCrimsonContainer = Color(0xFF5F1418)
    val AmberOffline = Color(0xFFF59E0B)
    val SlateText = Color(0xFFF1F5F9)
    val MutedSlate = Color(0xFF94A3B8)
    val BorderSlate = Color(0xFF28354E)
}

private fun buildDarkColorScheme(accent: BuddyAccentPalette): ColorScheme = darkColorScheme(
    primary = accent.darkPrimary,
    onPrimary = accent.darkOnPrimary,
    primaryContainer = accent.darkPrimaryContainer,
    onPrimaryContainer = accent.darkOnPrimaryContainer,
    secondary = accent.darkSecondary,
    onSecondary = Color(0xFF1A103D),
    secondaryContainer = Color(0xFF2D2152),
    onSecondaryContainer = Color(0xFFEDE9FE),
    tertiary = BuddyPalette.EmeraldReady,
    onTertiary = Color(0xFF022C22),
    tertiaryContainer = BuddyPalette.DeepEmeraldContainer,
    onTertiaryContainer = Color(0xFFD1FAE5),
    error = BuddyPalette.CrimsonStop,
    onError = Color.White,
    errorContainer = BuddyPalette.DeepCrimsonContainer,
    onErrorContainer = Color(0xFFFEE2E2),
    background = BuddyPalette.MidnightBg,
    onBackground = BuddyPalette.SlateText,
    surface = BuddyPalette.DeepSurface,
    onSurface = BuddyPalette.SlateText,
    surfaceVariant = BuddyPalette.CardSurfaceVariant,
    onSurfaceVariant = BuddyPalette.MutedSlate,
    surfaceContainerLowest = Color(0xFF070B14),
    surfaceContainerLow = Color(0xFF0E1525),
    surfaceContainer = BuddyPalette.DeepSurface,
    surfaceContainerHigh = BuddyPalette.CardSurfaceVariant,
    surfaceContainerHighest = BuddyPalette.ElevatedSurface,
    outline = Color(0xFF384863),
    outlineVariant = BuddyPalette.BorderSlate
)

private fun buildLightColorScheme(accent: BuddyAccentPalette): ColorScheme = lightColorScheme(
    primary = accent.lightPrimary,
    onPrimary = accent.lightOnPrimary,
    primaryContainer = accent.lightPrimaryContainer,
    onPrimaryContainer = accent.lightOnPrimaryContainer,
    secondary = accent.lightSecondary,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDE9FE),
    onSecondaryContainer = Color(0xFF2E1065),
    tertiary = Color(0xFF059669),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD1FAE5),
    onTertiaryContainer = Color(0xFF064E3B),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
    background = Color(0xFFF1F5F9),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFF1F5F9),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFDCE4EE)
)

@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme {
    val spec = remember { tween<Color>(durationMillis = 280) }
    val primary by animateColorAsState(target.primary, spec, label = "primary")
    val onPrimary by animateColorAsState(target.onPrimary, spec, label = "onPrimary")
    val primaryContainer by animateColorAsState(target.primaryContainer, spec, label = "primaryContainer")
    val onPrimaryContainer by animateColorAsState(target.onPrimaryContainer, spec, label = "onPrimaryContainer")
    val secondary by animateColorAsState(target.secondary, spec, label = "secondary")
    val background by animateColorAsState(target.background, spec, label = "background")
    val onBackground by animateColorAsState(target.onBackground, spec, label = "onBackground")
    val surface by animateColorAsState(target.surface, spec, label = "surface")
    val onSurface by animateColorAsState(target.onSurface, spec, label = "onSurface")
    val surfaceVariant by animateColorAsState(target.surfaceVariant, spec, label = "surfaceVariant")
    val onSurfaceVariant by animateColorAsState(target.onSurfaceVariant, spec, label = "onSurfaceVariant")
    val outlineVariant by animateColorAsState(target.outlineVariant, spec, label = "outlineVariant")
    return target.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        background = background,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        outlineVariant = outlineVariant
    )
}

val BuddyTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(
        fontSize = 17.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.2.sp
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.3.sp
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp
    )
)

val BuddyShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun resolveIsDarkTheme(mode: BuddyThemeMode): Boolean = when (mode) {
    BuddyThemeMode.DARK -> true
    BuddyThemeMode.LIGHT -> false
    BuddyThemeMode.SYSTEM -> isSystemInDarkTheme()
}

@Composable
fun BuddyTheme(
    darkTheme: Boolean = true,
    accentPalette: BuddyAccentPalette = BuddyAccentPalette.CYAN,
    appearanceState: BuddyAppearanceState? = null,
    content: @Composable () -> Unit
) {
    val targetScheme = if (darkTheme) {
        buildDarkColorScheme(accentPalette)
    } else {
        buildLightColorScheme(accentPalette)
    }
    val animatedScheme = animateColorScheme(targetScheme)
    val state = appearanceState ?: BuddyAppearanceState(
        mode = if (darkTheme) BuddyThemeMode.DARK else BuddyThemeMode.LIGHT,
        accent = accentPalette
    )

    CompositionLocalProvider(LocalBuddyAppearance provides state) {
        MaterialTheme(
            colorScheme = animatedScheme,
            typography = BuddyTypography,
            shapes = BuddyShapes,
            content = content
        )
    }
}
