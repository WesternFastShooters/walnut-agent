package ai.walnut.app.ui.theme

import ai.walnut.app.settings.ThemeMode
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class AccentOption(
    val label: String,
    val primary: Color,
    val light: Color,
    val userTop: Color,
    val userBottom: Color,
) {
    Apricot(
        label = "杏橙",
        primary = Color(0xFFD98057),
        light = Color(0xFFE8916A),
        userTop = Color(0xFFE8916A),
        userBottom = Color(0xFFD0754D),
    ),
    Terracotta(
        label = "陶土",
        primary = Color(0xFFC96848),
        light = Color(0xFFD97757),
        userTop = Color(0xFFD97757),
        userBottom = Color(0xFFBD5D3E),
    ),
    Millet(
        label = "小米黄",
        primary = Color(0xFFC49A48),
        light = Color(0xFFE2B868),
        userTop = Color(0xFFE2B868),
        userBottom = Color(0xFFC49A48),
    ),
    SlateBlue(
        label = "灰蓝",
        primary = Color(0xFF6E8EB8),
        light = Color(0xFF8FB1DC),
        userTop = Color(0xFF7596C2),
        userBottom = Color(0xFF5D7EA9),
    ),
}

@Immutable
data class WalnutColors(
    val isDark: Boolean = true,
    val background: Color = Color(0xFF141413),
    val drawerBg: Color = Color(0xFF191817),
    val surface1: Color = Color(0xFF1C1B19),
    val surfaceCard: Color = Color(0xFF1F1E1C),
    val surfaceInner: Color = Color(0xFF1A1917),
    val inputPill: Color = Color(0xFF1F1E1C),
    val aiBubble: Color = Color(0xFF22211F),
    val userBubble: Color = Color(0xFF2A2927),
    val surfaceElevated: Color = Color(0xFF2C2B28),
    val hairline: Color = Color(0x14ECEAE4),
    val hairlineStrong: Color = Color(0x24ECEAE4),
    val textPrimary: Color = Color(0xFFECEAE4),
    val textBubble: Color = Color(0xFFECEAE4),
    val textSecondary: Color = Color(0xFF9C9A93),
    val textMuted: Color = Color(0xFF75736D),
    val textPlaceholder: Color = Color(0xFF75736D),
    val ctaBg: Color = Color(0xFFFAF9F5),
    val ctaFg: Color = Color(0xFF141413),
    val emerald: Color = Color(0xFF34D399),
    val emeraldTint: Color = Color(0x2634D399),
    val blueHighlight: Color = Color(0xFFE8916A),
    val amber: Color = Color(0xFFE2B868),
    val amberTint: Color = Color(0x26E2B868),
    val danger: Color = Color(0xFFE06C54),
    val redDot: Color = Color(0xFFE06C54),
    val redTint: Color = Color(0x26E06C54),
    val accent: AccentOption = AccentOption.Apricot,
)

fun darkWalnutColors(accent: AccentOption): WalnutColors = WalnutColors(
    isDark = true,
    blueHighlight = accent.light,
    accent = accent,
)

fun lightWalnutColors(accent: AccentOption): WalnutColors = WalnutColors(
    isDark = false,
    background = Color(0xFFFAF9F5),
    drawerBg = Color(0xFFF4F2EC),
    surface1 = Color(0xFFFFFFFF),
    surfaceCard = Color(0xFFFFFFFF),
    surfaceInner = Color(0xFFF3F1EA),
    inputPill = Color(0xFFFFFFFF),
    aiBubble = Color(0xFFF2EFE8),
    userBubble = Color(0xFFF0EEE6),
    surfaceElevated = Color(0xFFE9E6DD),
    hairline = Color(0xFFE3DACC),
    hairlineStrong = Color(0xFFD5CBB8),
    textPrimary = Color(0xFF141413),
    textBubble = Color(0xFF141413),
    textSecondary = Color(0xFF6B6A65),
    textMuted = Color(0xFF8F8D86),
    textPlaceholder = Color(0xFFA3A19A),
    ctaBg = Color(0xFF141413),
    ctaFg = Color(0xFFFAF9F5),
    emerald = Color(0xFF059669),
    emeraldTint = Color(0x1F059669),
    blueHighlight = accent.primary,
    amber = Color(0xFFC49A48),
    amberTint = Color(0x1FC49A48),
    danger = Color(0xFFDC2626),
    redDot = Color(0xFFE05D44),
    redTint = Color(0x1FDC2626),
    accent = accent,
)

val LocalWalnutColors = staticCompositionLocalOf { WalnutColors() }

@Composable
fun resolveDarkTheme(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Dark -> true
    ThemeMode.Light -> false
}

@Composable
fun WalnutTheme(
    dark: Boolean = true,
    accent: AccentOption = AccentOption.Apricot,
    content: @Composable () -> Unit,
) {
    val colors = if (dark) darkWalnutColors(accent) else lightWalnutColors(accent)
    val scheme = if (dark) {
        darkColorScheme(
            primary = accent.primary,
            background = colors.background,
            surface = colors.surfaceCard,
            onPrimary = Color.White,
            onBackground = colors.textPrimary,
            onSurface = colors.textPrimary,
        )
    } else {
        lightColorScheme(
            primary = accent.primary,
            background = colors.background,
            surface = colors.surfaceCard,
            onPrimary = Color.White,
            onBackground = colors.textPrimary,
            onSurface = colors.textPrimary,
        )
    }
    CompositionLocalProvider(LocalWalnutColors provides colors) {
        MaterialTheme(
            colorScheme = scheme,
            content = content,
        )
    }
}
