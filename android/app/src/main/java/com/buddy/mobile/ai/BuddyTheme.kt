package com.buddy.mobile.ai

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

private val BuddyDarkColorScheme = darkColorScheme(
    primary = BuddyPalette.ElectricCyan,
    onPrimary = Color(0xFF002633),
    primaryContainer = BuddyPalette.DeepCyanContainer,
    onPrimaryContainer = Color(0xFFB3F2FF),
    secondary = BuddyPalette.CloudViolet,
    onSecondary = Color(0xFF1E1044),
    secondaryContainer = BuddyPalette.DeepVioletContainer,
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

private val BuddyLightColorScheme = lightColorScheme(
    primary = Color(0xFF007799),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6F5FF),
    onPrimaryContainer = Color(0xFF002633),
    secondary = Color(0xFF6D28D9),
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
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0)
)

val BuddyTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp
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
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun BuddyTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) BuddyDarkColorScheme else BuddyLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = BuddyTypography,
        shapes = BuddyShapes,
        content = content
    )
}
