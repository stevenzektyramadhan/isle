package io.github.stevenzektyramadhan.isle.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stevenzektyramadhan.isle.R

object IsleColors {
    val background = Color(0xFF101315)
    val surfaceDim = Color(0xFF0C0F11)
    val recessed = Color(0xFF14181B)
    val surface = Color(0xFF191D21)
    val surfaceStrong = Color(0xFF23292E)
    val surfaceHighest = Color(0xFF2D343B)

    val accent = Color(0xFF17738C)
    val onAccent = Color(0xFFF4F7F8)
    val accentInteractive = Color(0xFF2E92AC)
    val accentMuted = Color(0xFF56A9BF)
    val onAccentMuted = Color(0xFF082129)
    val accentSurface = Color(0xFF132E37)
    val onAccentSurface = Color(0xFFD8EBF0)
    val accentSubtleBorder = Color(0x4D2E92AC)
    val focusBorder = Color(0xFF56A9BF)

    val textPrimary = Color(0xFFEDF1F2)
    val textSecondary = Color(0xFFA6B3BA)
    val inkInverse = Color(0xFF101315)
    val onAccentSurfaceMuted = Color(0xFFAECAD3)
    val tabBadgeBg = Color(0xFF23292E)
    val tabBadgeActiveBg = Color(0xFF1C4452)

    val tertiary = Color(0xFF9DAAB2)
    val onTertiary = Color(0xFF141B20)
    val error = Color(0xFFEA9088)
    val onError = Color(0xFF3E1210)
    val errorContainer = Color(0xFF2F1A1B)
    val onErrorContainer = Color(0xFFF7D6D2)
    val errorBorder = Color(0x52EA9088)

    val divider = Color(0x14EDF1F2)
    val border = Color(0x24EDF1F2)
    val subtleBorder = Color(0x16EDF1F2)

    val miniPlayerBg = Color(0xFF1D2227)
    val miniPlayerBorder = Color(0x22EDF1F2)
    val miniPlayerThumbBg = Color(0xFF272E34)
    val miniPlayerTrackBg = Color(0x29EDF1F2)

    val sliderInactiveTrack = Color(0xFF5A6670)
    val vinylCanvas = Color(0xFF161A1E)
    val vinylDisc = Color(0xFF0C0F11)
    val vinylGroove = Color(0x1CEDF1F2)
    val vinylLabel = Color(0xFF132E37)
    val vinylHighlightActive = Color(0x552E92AC)
    val vinylHighlightIdle = Color(0x282E92AC)
    val badgeScrim = Color(0xCC101315)
    val scrim = Color(0x9E080B0D)
    val dragHandle = Color(0x3DEDF1F2)
    val lyricInactive = Color(0xFF9AA7AF)
    val switchTrackOff = Color(0xFF2C333A)
    val switchThumbOff = Color(0xFF95A0A6)
    val switchThumbOn = Color(0xFFF4F7F8)
}

object IsleTypography {
    val tabularTime = TextStyle(
        fontFamily = IsleUiFonts.mono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.02.sp,
        fontFeatureSettings = "tnum",
    )

    val tabularDuration = TextStyle(
        fontFamily = IsleUiFonts.mono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )
}

object IsleSpacing {
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val minTouchTarget = 48.dp
}

private val colors = darkColorScheme(
    primary = IsleColors.accentMuted,
    onPrimary = IsleColors.onAccentMuted,
    primaryContainer = IsleColors.accent,
    onPrimaryContainer = IsleColors.onAccent,
    inversePrimary = IsleColors.accentSurface,
    secondary = IsleColors.accentMuted,
    onSecondary = IsleColors.onAccentMuted,
    secondaryContainer = IsleColors.accentSurface,
    onSecondaryContainer = IsleColors.onAccentSurface,
    tertiary = IsleColors.tertiary,
    onTertiary = IsleColors.onTertiary,
    tertiaryContainer = IsleColors.surfaceStrong,
    onTertiaryContainer = IsleColors.textPrimary,
    error = IsleColors.error,
    onError = IsleColors.onError,
    errorContainer = IsleColors.errorContainer,
    onErrorContainer = IsleColors.onErrorContainer,
    background = IsleColors.background,
    onBackground = IsleColors.textPrimary,
    surface = IsleColors.surface,
    onSurface = IsleColors.textPrimary,
    surfaceVariant = IsleColors.surfaceStrong,
    onSurfaceVariant = IsleColors.textSecondary,
    surfaceTint = Color.Transparent,
    inverseSurface = IsleColors.textPrimary,
    inverseOnSurface = IsleColors.inkInverse,
    outline = IsleColors.border,
    outlineVariant = IsleColors.sliderInactiveTrack,
    surfaceDim = IsleColors.surfaceDim,
    surfaceBright = IsleColors.surfaceStrong,
    surfaceContainerLowest = IsleColors.surfaceDim,
    surfaceContainerLow = IsleColors.recessed,
    surfaceContainer = IsleColors.surface,
    surfaceContainerHigh = IsleColors.surfaceStrong,
    surfaceContainerHighest = IsleColors.surfaceHighest,
)

private val typography = Typography(
    displayLarge = role(20, 26, FontWeight.Bold, -0.2f),
    headlineLarge = role(20, 26, FontWeight.Bold, -0.2f),
    headlineMedium = role(20, 26, FontWeight.Bold, -0.2f),
    headlineSmall = role(20, 26, FontWeight.Bold, -0.2f),
    titleLarge = role(20, 26, FontWeight.Bold, -0.2f),
    titleMedium = role(15, 22, FontWeight.SemiBold, 0f),
    titleSmall = role(15, 22, FontWeight.SemiBold, 0f),
    bodyLarge = role(15, 22, FontWeight.Normal, 0f),
    bodyMedium = role(13, 18, FontWeight.Normal, 0f),
    bodySmall = role(13, 18, FontWeight.Normal, 0f),
    labelLarge = role(12, 16, FontWeight.SemiBold, 0.05f),
    labelMedium = role(12, 16, FontWeight.SemiBold, 0.05f),
    labelSmall = role(12, 16, FontWeight.SemiBold, 0.05f),
)

private fun role(size: Int, line: Int, weight: FontWeight, spacing: Float) =
    TextStyle(
        fontFamily = IsleUiFonts.inter,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = line.sp,
        letterSpacing = spacing.sp,
    )

internal object IsleUiFonts {
    val inter = FontFamily(
        Font(R.font.isle_inter_regular, FontWeight.Normal),
        Font(R.font.isle_inter_semibold, FontWeight.SemiBold),
        Font(R.font.isle_inter_bold, FontWeight.Bold),
    )
    val mono = FontFamily(Font(R.font.isle_jetbrains_mono_medium, FontWeight.Medium))
}

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun IsleTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMotionEnabled provides rememberMotionEnabled()) {
        MaterialTheme(colorScheme = colors, typography = typography, shapes = shapes, content = content)
    }
}
