package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val LoopVaultDarkColorScheme = darkColorScheme(
    primary = SteelBluePrimary,
    onPrimary = SlateBackground,
    primaryContainer = SteelBlueContainer,
    onPrimaryContainer = SteelBlueOnContainer,
    secondary = MutedAmberSecondary,
    onSecondary = SlateBackground,
    secondaryContainer = MutedAmberContainer,
    onSecondaryContainer = MutedAmberOnContainer,
    tertiary = SoftSageTertiary,
    onTertiary = SlateBackground,
    tertiaryContainer = SoftSageContainer,
    onTertiaryContainer = SoftSageOnContainer,
    error = DesaturatedCrimson,
    onError = SlateBackground,
    errorContainer = DesaturatedCrimsonContainer,
    onErrorContainer = DesaturatedCrimsonOnContainer,
    background = SlateBackground,
    onBackground = SlateOnBackground,
    surface = SlateSurface,
    onSurface = SlateOnSurface,
    surfaceVariant = SlateSurfaceHigh,
    onSurfaceVariant = SlateOnSurfaceVariant,
    surfaceContainerLowest = SlateSurfaceLowest,
    surfaceContainerLow = SlateSurface,
    surfaceContainer = SlateSurfaceHigh,
    surfaceContainerHigh = SlateSurfaceHighest,
    surfaceContainerHighest = SlateSurfaceHighest,
    outline = SlateOutline,
    outlineVariant = SlateOutlineSubtle
)

val LoopVaultShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun LoopVaultTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = LoopVaultDarkColorScheme,
        typography = LoopVaultTypography,
        shapes = LoopVaultShapes,
        content = content
    )
}
