package chat.estuary.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.materialkolor.dynamiccolor.DynamicColor
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.dynamiccolor.DynamicScheme
import com.materialkolor.scheme.SchemeFidelity
import com.materialkolor.scheme.SchemeTonalSpot

/** Estuary's brand orange: the default theme seed, matching the launcher icon. */
val EstuaryOrange = Color(0xFFF26B1D)

/** Seed colors offered next to the custom hue picker. */
val SeedPresets = listOf(
    EstuaryOrange,
    Color(0xFFE5484D), // red
    Color(0xFFD6409F), // pink
    Color(0xFF8E4EC6), // purple
    Color(0xFF3E63DD), // indigo
    Color(0xFF0090FF), // blue
    Color(0xFF12A594), // teal
    Color(0xFF30A46C), // green
    Color(0xFFFFB224), // amber
    Color(0xFF8D6E63), // brown
)

/** WhatsApp's brand green, for its network badge. */
val WhatsAppGreen = Color(0xFF25D366)

/**
 * A Material 3 color scheme generated from [seed], the way Material You does from a wallpaper.
 * "Fidelity" keeps the primary color close to the seed, so the chosen color shows as chosen.
 */
fun seedColorScheme(seed: Color, dark: Boolean): ColorScheme =
    SchemeFidelity(Hct.fromInt(seed.toArgb()), dark, contrastLevel = 0.0).toColorScheme()

/**
 * A scheme from the system's accent color (the desktop's), made as Android makes Material You's
 * from the wallpaper ("tonal spot"): the accent for primary, related but distinct secondary and
 * tertiary colors, and calm, nearly neutral surfaces.
 */
fun accentColorScheme(accent: Color, dark: Boolean): ColorScheme =
    SchemeTonalSpot(Hct.fromInt(accent.toArgb()), dark, contrastLevel = 0.0).toColorScheme()

private fun DynamicScheme.toColorScheme(): ColorScheme {
    val scheme = this
    val roles = MaterialDynamicColors()
    fun DynamicColor.color() = Color(getArgb(scheme))
    // Every role is set, so the light builder serves for both modes (only defaults differ).
    return lightColorScheme(
        primary = roles.primary.color(),
        onPrimary = roles.onPrimary.color(),
        primaryContainer = roles.primaryContainer.color(),
        onPrimaryContainer = roles.onPrimaryContainer.color(),
        inversePrimary = roles.inversePrimary.color(),
        secondary = roles.secondary.color(),
        onSecondary = roles.onSecondary.color(),
        secondaryContainer = roles.secondaryContainer.color(),
        onSecondaryContainer = roles.onSecondaryContainer.color(),
        tertiary = roles.tertiary.color(),
        onTertiary = roles.onTertiary.color(),
        tertiaryContainer = roles.tertiaryContainer.color(),
        onTertiaryContainer = roles.onTertiaryContainer.color(),
        background = roles.background.color(),
        onBackground = roles.onBackground.color(),
        surface = roles.surface.color(),
        onSurface = roles.onSurface.color(),
        surfaceVariant = roles.surfaceVariant.color(),
        onSurfaceVariant = roles.onSurfaceVariant.color(),
        surfaceTint = roles.surfaceTint.color(),
        inverseSurface = roles.inverseSurface.color(),
        inverseOnSurface = roles.inverseOnSurface.color(),
        error = roles.error.color(),
        onError = roles.onError.color(),
        errorContainer = roles.errorContainer.color(),
        onErrorContainer = roles.onErrorContainer.color(),
        outline = roles.outline.color(),
        outlineVariant = roles.outlineVariant.color(),
        scrim = roles.scrim.color(),
        surfaceBright = roles.surfaceBright.color(),
        surfaceContainer = roles.surfaceContainer.color(),
        surfaceContainerHigh = roles.surfaceContainerHigh.color(),
        surfaceContainerHighest = roles.surfaceContainerHighest.color(),
        surfaceContainerLow = roles.surfaceContainerLow.color(),
        surfaceContainerLowest = roles.surfaceContainerLowest.color(),
        surfaceDim = roles.surfaceDim.color(),
        primaryFixed = roles.primaryFixed.color(),
        primaryFixedDim = roles.primaryFixedDim.color(),
        onPrimaryFixed = roles.onPrimaryFixed.color(),
        onPrimaryFixedVariant = roles.onPrimaryFixedVariant.color(),
        secondaryFixed = roles.secondaryFixed.color(),
        secondaryFixedDim = roles.secondaryFixedDim.color(),
        onSecondaryFixed = roles.onSecondaryFixed.color(),
        onSecondaryFixedVariant = roles.onSecondaryFixedVariant.color(),
        tertiaryFixed = roles.tertiaryFixed.color(),
        tertiaryFixedDim = roles.tertiaryFixedDim.color(),
        onTertiaryFixed = roles.onTertiaryFixed.color(),
        onTertiaryFixedVariant = roles.onTertiaryFixedVariant.color(),
    )
}
