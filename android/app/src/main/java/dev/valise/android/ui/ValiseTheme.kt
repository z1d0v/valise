package dev.valise.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "System"),
    DARK("dark", "Dark"),
    LIGHT("light", "Light");

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

@Immutable
data class ValisePalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceElev: Color,
    val border: Color,
    val borderGold: Color,
    val ink: Color,
    val inkSoft: Color,
    val muted: Color,
    val mutedDim: Color,
    val gold: Color,
    val goldBright: Color,
    val goldWash: Color,
    val onGold: Color,
    val green: Color,
    val greenWash: Color,
    val amber: Color,
    val amberWash: Color,
    val danger: Color,
    val dangerWash: Color,
    val scrim: Color,
)

/** OLED Pure Black + Warm Ivory + Brushed Champagne Gold */
val DarkValisePalette = ValisePalette(
    isDark = true,
    bg = Color(0xFF000000),
    surface = Color(0xFF0C0C10),
    surfaceElev = Color(0xFF141419),
    border = Color(0x18FFFFFF),
    borderGold = Color(0x55C5A164),
    ink = Color(0xFFF4F1EA),
    inkSoft = Color(0xCCFAF7F0),
    muted = Color(0xFF8C887F),
    mutedDim = Color(0x888C887F),
    gold = Color(0xFFC5A164),
    goldBright = Color(0xFFDFC28C),
    goldWash = Color(0x1EC5A164),
    onGold = Color(0xFF000000),
    green = Color(0xFF69B883),
    greenWash = Color(0x1E69B883),
    amber = Color(0xFFE59A38),
    amberWash = Color(0x22E59A38),
    danger = Color(0xFFD9534F),
    dangerWash = Color(0x22D9534F),
    scrim = Color(0xBB000000),
)

/** Washi Warm Paper + Sumi Ink + Burnished Gold */
val LightValisePalette = ValisePalette(
    isDark = false,
    bg = Color(0xFFF4EFE6),
    surface = Color(0xFFEBE4D7),
    surfaceElev = Color(0xFFF9F6F0),
    border = Color(0x1C24211E),
    borderGold = Color(0x669C7638),
    ink = Color(0xFF24211E),
    inkSoft = Color(0xD824211E),
    muted = Color(0xFF6E675E),
    mutedDim = Color(0x886E675E),
    gold = Color(0xFF9C7638),
    goldBright = Color(0xFF846026),
    goldWash = Color(0x1F9C7638),
    onGold = Color(0xFFF9F6F0),
    green = Color(0xFF2F7A4D),
    greenWash = Color(0x1E2F7A4D),
    amber = Color(0xFFC87414),
    amberWash = Color(0x1FC87414),
    danger = Color(0xFFB3302A),
    dangerWash = Color(0x1EB3302A),
    scrim = Color(0x7A161310),
)

val LocalValisePalette = staticCompositionLocalOf { DarkValisePalette }

object ValiseColors {
    val IsDark: Boolean @Composable @ReadOnlyComposable get() = LocalValisePalette.current.isDark
    val Bg: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.bg
    val Surface: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.surface
    val SurfaceElev: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.surfaceElev
    val Border: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.border
    val BorderGold: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.borderGold
    val Ink: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.ink
    val InkSoft: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.inkSoft
    val Muted: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.muted
    val MutedDim: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.mutedDim
    val Gold: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.gold
    val GoldBright: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.goldBright
    val GoldWash: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.goldWash
    val OnGold: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.onGold
    val Green: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.green
    val GreenWash: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.greenWash
    val Amber: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.amber
    val AmberWash: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.amberWash
    val Danger: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.danger
    val DangerWash: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.dangerWash
    val Scrim: Color @Composable @ReadOnlyComposable get() = LocalValisePalette.current.scrim
}

@Composable
fun resolveIsDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
}

@Composable
fun ValiseTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = resolveIsDark(themeMode)
    val palette = if (dark) DarkValisePalette else LightValisePalette

    val scheme = if (dark) {
        darkColorScheme(
            primary = palette.gold,
            onPrimary = palette.onGold,
            primaryContainer = palette.goldWash,
            onPrimaryContainer = palette.goldBright,
            secondary = palette.goldBright,
            onSecondary = palette.onGold,
            background = palette.bg,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surfaceElev,
            onSurfaceVariant = palette.muted,
            surfaceContainerLowest = palette.bg,
            surfaceContainerLow = palette.surface,
            surfaceContainer = palette.surface,
            surfaceContainerHigh = palette.surfaceElev,
            surfaceContainerHighest = palette.surfaceElev,
            outline = palette.border,
            outlineVariant = palette.border,
            error = palette.danger,
        )
    } else {
        lightColorScheme(
            primary = palette.gold,
            onPrimary = palette.onGold,
            primaryContainer = palette.goldWash,
            onPrimaryContainer = palette.goldBright,
            secondary = palette.goldBright,
            onSecondary = palette.onGold,
            background = palette.bg,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surfaceElev,
            onSurfaceVariant = palette.muted,
            surfaceContainerLowest = palette.bg,
            surfaceContainerLow = palette.surface,
            surfaceContainer = palette.surfaceElev,
            surfaceContainerHigh = palette.surfaceElev,
            surfaceContainerHighest = palette.surfaceElev,
            outline = palette.border,
            outlineVariant = palette.border,
            error = palette.danger,
        )
    }

    CompositionLocalProvider(LocalValisePalette provides palette) {
        MaterialTheme(
            colorScheme = scheme,
            content = content,
        )
    }
}
