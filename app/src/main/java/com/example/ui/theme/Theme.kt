package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val LightColorScheme = lightColorScheme(
    primary = ForestSage,
    onPrimary = Color.White,
    primaryContainer = ForestSageContainer,
    onPrimaryContainer = OnForestSageContainer,
    secondary = Terracotta,
    onSecondary = Color.White,
    secondaryContainer = TerracottaContainer,
    onSecondaryContainer = OnTerracottaContainer,
    tertiary = DeepSlateAccent,
    onTertiary = Color.White,
    tertiaryContainer = DeepSlateContainer,
    onTertiaryContainer = InkCharcoal,
    background = PaperBackground,
    onBackground = InkCharcoal,
    surface = PaperSurface,
    onSurface = InkCharcoal,
    surfaceVariant = SandstoneCard,
    onSurfaceVariant = InkMuted,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = SandstoneCard,
    surfaceContainer = SandstoneCard,
    surfaceContainerHigh = SandstoneElevated,
    outline = HairlineWarm,
    outlineVariant = HairlineWarm.copy(alpha = 0.6f),
    error = ErrorCrimson,
    onError = Color.White,
    errorContainer = ErrorContainerLight,
    onErrorContainer = InkCharcoal,
)

private val DarkColorScheme = darkColorScheme(
    primary = SageMint,
    onPrimary = Color(0xFF062118),
    primaryContainer = SageMintContainer,
    onPrimaryContainer = OnSageMintContainer,
    secondary = WarmTerracottaDark,
    onSecondary = Color(0xFF3A1207),
    secondaryContainer = WarmTerracottaContainerDark,
    onSecondaryContainer = OnWarmTerracottaContainerDark,
    tertiary = SlateBlueDark,
    onTertiary = Color(0xFF0F2533),
    tertiaryContainer = SlateBlueContainerDark,
    onTertiaryContainer = IvoryInk,
    background = CharcoalBackground,
    onBackground = IvoryInk,
    surface = CharcoalSurface,
    onSurface = IvoryInk,
    surfaceVariant = GraphiteCard,
    onSurfaceVariant = IvoryMuted,
    surfaceContainerLowest = CharcoalBackground,
    surfaceContainerLow = CharcoalSurface,
    surfaceContainer = GraphiteCard,
    surfaceContainerHigh = GraphiteElevated,
    outline = HairlineDark,
    outlineVariant = HairlineDark.copy(alpha = 0.65f),
    error = ErrorCoralDark,
    onError = Color(0xFF601410),
    errorContainer = ErrorContainerDark,
    onErrorContainer = IvoryInk,
)

val ThreadPressShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun ThreadPressTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = ThreadPressTypography,
        shapes = ThreadPressShapes,
        content = content,
    )
}
