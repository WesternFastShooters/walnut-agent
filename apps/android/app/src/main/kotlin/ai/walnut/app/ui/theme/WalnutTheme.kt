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
    SlateBlue(
        label = "灰蓝",
        primary = Color(0xFF6E8EB8),
        light = Color(0xFF8FB1DC),
        userTop = Color(0xFF7596C2),
        userBottom = Color(0xFF5D7EA9),
    ),
    Emerald(
        label = "翡翠",
        primary = Color(0xFF10B981),
        light = Color(0xFF34D399),
        userTop = Color(0xFF22B583),
        userBottom = Color(0xFF0E8F64),
    ),
    Amber(
        label = "琥珀",
        primary = Color(0xFFF59E0B),
        light = Color(0xFFFBBF24),
        userTop = Color(0xFFE29D28),
        userBottom = Color(0xFFB87811),
    ),
    Rose(
        label = "玫瑰",
        primary = Color(0xFFFB7185),
        light = Color(0xFFFDA4AF),
        userTop = Color(0xFFE06D82),
        userBottom = Color(0xFFB84D62),
    ),
}

@Immutable
data class WalnutColors(
    val isDark: Boolean = true,
    val background: Color = Color(0xFF000000),
    val drawerBg: Color = Color(0xFF111113),
    val surface1: Color = Color(0xFF18181A),
    val surfaceCard: Color = Color(0xFF1C1C1F),
    val surfaceInner: Color = Color(0xFF1A1A1D),
    val inputPill: Color = Color(0xFF1D1D20),
    val aiBubble: Color = Color(0xFF242426),
    val surfaceElevated: Color = Color(0xFF2C2C30),
    val hairline: Color = Color(0x0DFFFFFF),
    val hairlineStrong: Color = Color(0x12FFFFFF),
    val textPrimary: Color = Color(0xFFF5F5F7),
    val textBubble: Color = Color(0xFFF2F2F5),
    val textSecondary: Color = Color(0xFFA1A1AA),
    val textMuted: Color = Color(0xFF71717A),
    val textPlaceholder: Color = Color(0xFF787880),
    val emerald: Color = Color(0xFF34D399),
    val emeraldTint: Color = Color(0x2634D399),
    val blueHighlight: Color = Color(0xFF5B9EFF),
    val amber: Color = Color(0xFFFBBF24),
    val amberTint: Color = Color(0x26F59E0B),
    val danger: Color = Color(0xFFE06C54),
    val redDot: Color = Color(0xFFFF6347),
    val redTint: Color = Color(0x26EF4444),
    val accent: AccentOption = AccentOption.SlateBlue,
)

fun darkWalnutColors(accent: AccentOption): WalnutColors = WalnutColors(
    isDark = true,
    accent = accent,
)

fun lightWalnutColors(accent: AccentOption): WalnutColors = WalnutColors(
    isDark = false,
    background = Color(0xFFF4F4F6),
    drawerBg = Color(0xFFFAFAFC),
    surface1 = Color(0xFFFFFFFF),
    surfaceCard = Color(0xFFFFFFFF),
    surfaceInner = Color(0xFFF0F1F4),
    inputPill = Color(0xFFFFFFFF),
    aiBubble = Color(0xFFE9EBF0),
    surfaceElevated = Color(0xFFE2E4EA),
    hairline = Color(0x14000000),
    hairlineStrong = Color(0x22000000),
    textPrimary = Color(0xFF141418),
    textBubble = Color(0xFF18181D),
    textSecondary = Color(0xFF52525B),
    textMuted = Color(0xFF71717A),
    textPlaceholder = Color(0xFF8E8E98),
    emerald = Color(0xFF059669),
    emeraldTint = Color(0x1F059669),
    blueHighlight = Color(0xFF2563EB),
    amber = Color(0xFFD97706),
    amberTint = Color(0x1FD97706),
    danger = Color(0xFFDC2626),
    redDot = Color(0xFFEF4444),
    redTint = Color(0x1FEF4444),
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
    accent: AccentOption = AccentOption.SlateBlue,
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
