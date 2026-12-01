package dev.nightjar.mast.ui.design.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.nightjar.mast.ui.design.theme.light.njLightColors

/** Colour tokens of the current theme. */
internal val LocalNjColors = staticCompositionLocalOf { njDarkColors }

/** Type styles of the current theme. */
internal val LocalNjType = staticCompositionLocalOf { njType }

/** Corner shapes of the current theme. */
internal val LocalNjShapes = staticCompositionLocalOf { njShapes }

/** Spacing scale of the current theme. */
internal val LocalNjSpacing = staticCompositionLocalOf { njSpacing }

/** Component sizes of the current theme. */
internal val LocalNjSizes = staticCompositionLocalOf { njSizes }

/**
 * Palettes by brightness: `true` is dark. Both palettes use the same token names.
 *
 * The light palette is derived from the dark roles, because no design light mock exists.
 */
private val palettes: Map<Boolean, NjColors> = mapOf(true to njDarkColors, false to njLightColors)

/** Returns the palette for [dark]. Dark is the default theme. */
internal fun njColorsFor(dark: Boolean): NjColors = palettes[dark] ?: njDarkColors

/**
 * The NightJar Mast theme. Every screen renders inside it.
 *
 * It provides [NjColors], [NjType], [NjShapes], [NjSpacing] and [NjSizes] through composition locals,
 * and fills the Material 3 colour scheme, typography and shapes, so M3 primitives render in design style.
 *
 * @param dark `true` (the default) selects the dark tokens. `false` selects the light tokens. The caller
 * chooses the value from the system setting or from the user's Dark, Light or System choice.
 */
@Composable
fun NjMastTheme(dark: Boolean = true, content: @Composable () -> Unit) {
    val colors = njColorsFor(dark)
    val colorScheme = remember(colors) { colors.toColorScheme() }
    val typography = remember { njType.toTypography() }
    val m3Shapes = remember { njShapes.toM3Shapes() }
    CompositionLocalProvider(
        LocalNjColors provides colors,
        LocalNjType provides njType,
        LocalNjShapes provides njShapes,
        LocalNjSpacing provides njSpacing,
        LocalNjSizes provides njSizes,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            shapes = m3Shapes,
            content = content,
        )
    }
}

/** Reads the tokens of the current [NjMastTheme]. */
object NjMastTheme {
    /** Colour tokens. */
    val colors: NjColors
        @Composable
        @ReadOnlyComposable
        get() = LocalNjColors.current

    /** Type styles. */
    val type: NjType
        @Composable
        @ReadOnlyComposable
        get() = LocalNjType.current

    /** Corner shapes. */
    val shapes: NjShapes
        @Composable
        @ReadOnlyComposable
        get() = LocalNjShapes.current

    /** Spacing scale. */
    val spacing: NjSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalNjSpacing.current

    /** Component sizes. */
    val sizes: NjSizes
        @Composable
        @ReadOnlyComposable
        get() = LocalNjSizes.current
}

/** Whether the system asks for a dark theme. The one place outside tests that reads it. */
@Composable
fun njSystemDark(): Boolean = isSystemInDarkTheme()
