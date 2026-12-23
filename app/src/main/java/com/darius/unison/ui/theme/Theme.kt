package com.darius.unison.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp

/**
 * Android 11 has no dynamic color. Every role is set, because Material's defaults for the ones left
 * out are purple.
 */
internal val LightColors =
    lightColorScheme(
        primary = Color(0xFF345CA8),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD6E3FF),
        onPrimaryContainer = Color(0xFF284777),
        inversePrimary = Color(0xFFA9C7FF),
        secondary = Color(0xFF53607A),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFDAE2F9),
        onSecondaryContainer = Color(0xFF3E4759),
        tertiary = Color(0xFF6D5689),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFF0DBFF),
        onTertiaryContainer = Color(0xFF543F70),
        background = Color(0xFFF9F9FF),
        onBackground = Color(0xFF191C20),
        surface = Color(0xFFF9F9FF),
        onSurface = Color(0xFF191C20),
        surfaceVariant = Color(0xFFE0E2EC),
        onSurfaceVariant = Color(0xFF44474E),
        surfaceTint = Color(0xFF345CA8),
        inverseSurface = Color(0xFF2E3036),
        inverseOnSurface = Color(0xFFF0F0F7),
        outline = Color(0xFF74777F),
        outlineVariant = Color(0xFFC4C6D0),
        surfaceBright = Color(0xFFF9F9FF),
        surfaceDim = Color(0xFFD9D9E0),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF3F3FA),
        surfaceContainer = Color(0xFFEDEDF4),
        surfaceContainerHigh = Color(0xFFE7E8EE),
        surfaceContainerHighest = Color(0xFFE2E2E9),
    )

internal val DarkColors =
    darkColorScheme(
        primary = Color(0xFFA9C7FF),
        onPrimary = Color(0xFF0A305F),
        primaryContainer = Color(0xFF284777),
        onPrimaryContainer = Color(0xFFD6E3FF),
        inversePrimary = Color(0xFF345CA8),
        secondary = Color(0xFFBBC7E4),
        onSecondary = Color(0xFF283141),
        secondaryContainer = Color(0xFF3E4759),
        onSecondaryContainer = Color(0xFFDAE2F9),
        tertiary = Color(0xFFD8B9F5),
        onTertiary = Color(0xFF3D2858),
        tertiaryContainer = Color(0xFF543F70),
        onTertiaryContainer = Color(0xFFF0DBFF),
        background = Color(0xFF111318),
        onBackground = Color(0xFFE2E2E9),
        surface = Color(0xFF111318),
        onSurface = Color(0xFFE2E2E9),
        surfaceVariant = Color(0xFF44474E),
        onSurfaceVariant = Color(0xFFC4C6D0),
        surfaceTint = Color(0xFFA9C7FF),
        inverseSurface = Color(0xFFE2E2E9),
        inverseOnSurface = Color(0xFF2E3036),
        outline = Color(0xFF8E9099),
        outlineVariant = Color(0xFF44474E),
        surfaceBright = Color(0xFF37393E),
        surfaceDim = Color(0xFF111318),
        surfaceContainerLowest = Color(0xFF0C0E13),
        surfaceContainerLow = Color(0xFF191C20),
        surfaceContainer = Color(0xFF1D2024),
        surfaceContainerHigh = Color(0xFF282A2F),
        surfaceContainerHighest = Color(0xFF33353A),
    )

/**
 * Text takes its direction from its own words, not from the screen: song titles come in every
 * script, and "7 in room" must not turn into "in room 7" on a right-to-left phone.
 */
private fun TextStyle.byContent(weight: FontWeight? = null): TextStyle =
    copy(textDirection = TextDirection.Content, fontWeight = weight ?: fontWeight)

private val BaseTypography = Typography()
private val UnisonTypography =
    Typography(
        displayLarge = BaseTypography.displayLarge.byContent(),
        displayMedium = BaseTypography.displayMedium.byContent(),
        displaySmall = BaseTypography.displaySmall.byContent(),
        headlineLarge = BaseTypography.headlineLarge.byContent(),
        headlineMedium = BaseTypography.headlineMedium.byContent(),
        headlineSmall = BaseTypography.headlineSmall.byContent(FontWeight.Bold),
        titleLarge = BaseTypography.titleLarge.byContent(FontWeight.SemiBold),
        titleMedium = BaseTypography.titleMedium.byContent(FontWeight.SemiBold),
        titleSmall = BaseTypography.titleSmall.byContent(),
        bodyLarge = BaseTypography.bodyLarge.byContent(),
        bodyMedium = BaseTypography.bodyMedium.byContent(),
        bodySmall = BaseTypography.bodySmall.byContent(),
        labelLarge = BaseTypography.labelLarge.byContent(FontWeight.SemiBold),
        labelMedium = BaseTypography.labelMedium.byContent(),
        labelSmall = BaseTypography.labelSmall.byContent(),
    )

private val UnisonShapes =
    Shapes(
        extraSmall = RoundedCornerShape(10.dp),
        small = RoundedCornerShape(14.dp),
        medium = RoundedCornerShape(18.dp),
        large = RoundedCornerShape(26.dp),
        extraLarge = RoundedCornerShape(32.dp),
    )

@Composable
fun UnisonTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark ->
                dynamicDarkColorScheme(context)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
            dark -> DarkColors
            else -> LightColors
        }
    MaterialTheme(
        colorScheme = colors,
        typography = UnisonTypography,
        shapes = UnisonShapes,
        content = content,
    )
}
