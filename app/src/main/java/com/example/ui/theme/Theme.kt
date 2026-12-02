package com.example.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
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
    outlineVariant = HairlineWarm.copy(alpha = 0.65f),
    error = ErrorCrimson,
    onError = Color.White,
    errorContainer = ErrorContainerLight,
    onErrorContainer = InkCharcoal,
)

private val DarkColorScheme = darkColorScheme(
    primary = SageMint,
    onPrimary = Color(0xFF072118),
    primaryContainer = SageMintContainer,
    onPrimaryContainer = OnSageMintContainer,
    secondary = WarmTerracottaDark,
    onSecondary = Color(0xFF2B1C06),
    secondaryContainer = WarmTerracottaContainerDark,
    onSecondaryContainer = OnWarmTerracottaContainerDark,
    tertiary = SlateBlueDark,
    onTertiary = Color(0xFF0E2330),
    tertiaryContainer = SlateBlueContainerDark,
    onTertiaryContainer = IvoryInk,
    background = CharcoalBackground,
    onBackground = IvoryInk,
    surface = CharcoalSurface,
    onSurface = IvoryInk,
    surfaceVariant = GraphiteCard,
    onSurfaceVariant = IvoryMuted,
    surfaceContainerLowest = CharcoalSurface,
    surfaceContainerLow = GraphiteCard,
    surfaceContainer = GraphiteCard,
    surfaceContainerHigh = GraphiteElevated,
    outline = HairlineDark,
    outlineVariant = HairlineDark.copy(alpha = 0.7f),
    error = ErrorCoralDark,
    onError = Color(0xFF54120E),
    errorContainer = ErrorContainerDark,
    onErrorContainer = IvoryInk,
)

val ThreadPressShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun EditorialBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val bg = MaterialTheme.colorScheme.background
    val primaryGlow = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    val goldGlow = MaterialTheme.colorScheme.secondary.copy(alpha = 0.06f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bg)
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(primaryGlow, Color.Transparent),
                        center = Offset(size.width * 0.15f, size.height * 0.06f),
                        radius = size.width * 0.95f,
                    )
                )
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(goldGlow, Color.Transparent),
                        center = Offset(size.width * 0.9f, size.height * 0.22f),
                        radius = size.width * 0.75f,
                    )
                )
            },
        content = content,
    )
}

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
