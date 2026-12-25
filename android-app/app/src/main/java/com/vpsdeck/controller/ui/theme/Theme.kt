package com.vpsdeck.controller.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.vpsdeck.controller.R

// Refined OLED Dark Utility Palette (Termius / Tailscale / ServerBox inspired)
object VpsColors {
    val Background = Color(0xFF080B10)
    val Surface = Color(0xFF10151D)
    val SurfaceElevated = Color(0xFF161D27)
    val Border = Color(0xFF1F2836)
    val BorderSubtle = Color(0xFF18202C)
    val TextPrimary = Color(0xFFEAF0F6)
    val TextSecondary = Color(0xFF8C98A9)
    val TextMuted = Color(0xFF566273)

    val Emerald = Color(0xFF10B981)
    val EmeraldDim = Color(0xFF064E3B)
    val EmeraldSoft = Color(0x2410B981)
    val Cyan = Color(0xFF22D3EE)
    val CyanSoft = Color(0x1F22D3EE)
    val Amber = Color(0xFFF59E0B)
    val AmberSoft = Color(0x1FF59E0B)
    val Rose = Color(0xFFEF4444)
    val RoseSoft = Color(0x1FEF4444)
}

private val DarkUtilityScheme = darkColorScheme(
    primary = VpsColors.Emerald,
    onPrimary = Color(0xFF041C13),
    secondary = VpsColors.Cyan,
    onSecondary = Color(0xFF041F24),
    tertiary = VpsColors.Amber,
    background = VpsColors.Background,
    onBackground = VpsColors.TextPrimary,
    surface = VpsColors.Surface,
    onSurface = VpsColors.TextPrimary,
    surfaceVariant = VpsColors.SurfaceElevated,
    onSurfaceVariant = VpsColors.TextSecondary,
    outline = VpsColors.Border,
    error = VpsColors.Rose,
    onError = Color.White
)

// Real bundled open-source fonts from rsms/inter (google/fonts) & JetBrains/JetBrainsMono
val InterFamily: FontFamily = FontFamily(
    Font(R.font.inter_var, FontWeight.Normal),
    Font(R.font.inter_var, FontWeight.Medium),
    Font(R.font.inter_var, FontWeight.SemiBold),
    Font(R.font.inter_var, FontWeight.Bold)
)

val JetBrainsMonoFamily: FontFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_semibold, FontWeight.SemiBold)
)

private val VpsTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.3).sp,
        color = VpsColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.15).sp,
        color = VpsColors.TextPrimary
    ),
    titleSmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = VpsColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        color = VpsColors.TextPrimary
    ),
    bodySmall = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        color = VpsColors.TextSecondary
    ),
    labelMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.25.sp,
        color = VpsColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = JetBrainsMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        fontFeatureSettings = "tnum",
        color = VpsColors.TextSecondary
    )
)

@Composable
fun VPSDeckTheme(content: @Composable () -> Unit) {
    androidx.compose.material3.MaterialTheme(
        colorScheme = DarkUtilityScheme,
        typography = VpsTypography,
        content = content
    )
}
