package com.vpsdeck.controller.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont
import androidx.compose.ui.unit.sp

// OLED Dark Utility Palette (Termius / Tailscale / ServerBox inspired — NO generic purple)
object VpsColors {
    val Background = Color(0xFF0B0E14)
    val Surface = Color(0xFF131820)
    val SurfaceElevated = Color(0xFF19202B)
    val Border = Color(0xFF232A35)
    val TextPrimary = Color(0xFFE6EDF3)
    val TextSecondary = Color(0xFF8B949E)
    val TextMuted = Color(0xFF5A6575)
    val Emerald = Color(0xFF10B981)
    val EmeraldDim = Color(0xFF064E3B)
    val Cyan = Color(0xFF22D3EE)
    val Amber = Color(0xFFF59E0B)
    val Rose = Color(0xFFEF4444)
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

private val googleFontProvider = GoogleFont.Provider(
    providerAuthority = "com.google.android.gms.fonts",
    providerPackage = "com.google.android.gms",
    certificates = emptyList()
)

val InterFamily: FontFamily = FontFamily.SansSerif
val JetBrainsMonoFamily: FontFamily = FontFamily.Monospace

private val VpsTypography = Typography(
    titleLarge = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp, color = VpsColors.TextPrimary),
    titleMedium = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp, color = VpsColors.TextPrimary),
    titleSmall = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp, color = VpsColors.TextPrimary),
    bodyMedium = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp, color = VpsColors.TextPrimary),
    bodySmall = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.Normal, fontSize = 11.sp, lineHeight = 15.sp, color = VpsColors.TextSecondary),
    labelMedium = TextStyle(fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.2.sp, color = VpsColors.TextSecondary),
    labelSmall = TextStyle(fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Normal, fontSize = 10.sp, lineHeight = 13.sp, color = VpsColors.TextSecondary)
)

@Composable
fun VPSDeckTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkUtilityScheme,
        typography = VpsTypography,
        content = content
    )
}
