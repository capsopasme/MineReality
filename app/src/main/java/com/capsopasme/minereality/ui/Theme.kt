package com.capsopasme.minereality.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 扁平极简配色：全部是中性灰阶，唯一的颜色是"已连接"的森林绿。
 * 不用壁纸取色，不用阴影和色调抬升。字体一律是系统字体（字体模块照常生效）。
 */
@Immutable
data class Palette(
    val bg: Color,
    /** 输入框、分段控件底色等极淡的填充。 */
    val fill: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    /** 分隔线。 */
    val line: Color,
    /** 比分隔线略深，用于未连接时的圆环。 */
    val ring: Color,
    val accent: Color,
    val onAccent: Color,
    val danger: Color,
    val dark: Boolean,
)

val LightPalette = Palette(
    bg = Color(0xFFFAFAF8),
    fill = Color(0xFFF0F0EC),
    text = Color(0xFF1A1A1A),
    text2 = Color(0xFF6E6E6A),
    text3 = Color(0xFFA6A6A1),
    line = Color(0xFFE6E6E2),
    ring = Color(0xFFD4D4CF),
    accent = Color(0xFF1F6F4A),
    onAccent = Color(0xFFFFFFFF),
    danger = Color(0xFFB0392C),
    dark = false,
)

val DarkPalette = Palette(
    bg = Color(0xFF0E0F0E),
    fill = Color(0xFF1A1B1A),
    text = Color(0xFFEDEDED),
    text2 = Color(0xFF9B9B97),
    text3 = Color(0xFF63635F),
    line = Color(0xFF232523),
    ring = Color(0xFF363835),
    accent = Color(0xFF5CC98F),
    onAccent = Color(0xFF0E0F0E),
    danger = Color(0xFFE07A6E),
    dark = true,
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

/** 字号阶梯：大标题 / 状态 / 正文 / 说明 / 脚注。 */
object Type {
    private val base = TextStyle(fontFamily = FontFamily.Default, letterSpacing = 0.sp)
    val largeTitle = base.copy(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium)
    val status = base.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium)
    val body = base.copy(fontSize = 16.sp, lineHeight = 22.sp)
    val bodyMedium = body.copy(fontWeight = FontWeight.Medium)
    val caption = base.copy(fontSize = 13.sp, lineHeight = 18.sp)
    val footnote = base.copy(fontSize = 12.sp, lineHeight = 16.sp)
    val mono = base.copy(fontSize = 12.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace)
}

@Composable
internal fun AppTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) DarkPalette else LightPalette
    // Material 组件（开关、对话框、文本选择等）也映射到同一套灰阶，主色是正文色而不是绿色。
    val scheme = if (p.dark) {
        darkColorScheme(
            primary = p.text, onPrimary = p.bg, primaryContainer = p.fill, onPrimaryContainer = p.text,
            secondary = p.text2, onSecondary = p.bg, secondaryContainer = p.fill, onSecondaryContainer = p.text,
            tertiary = p.text2, background = p.bg, onBackground = p.text,
            surface = p.bg, onSurface = p.text, surfaceVariant = p.fill, onSurfaceVariant = p.text2,
            surfaceTint = Color.Transparent, outline = p.ring, outlineVariant = p.line,
            error = p.danger, onError = p.bg,
            surfaceContainerLowest = p.bg, surfaceContainerLow = p.bg, surfaceContainer = p.bg,
            surfaceContainerHigh = p.bg, surfaceContainerHighest = p.fill,
        )
    } else {
        lightColorScheme(
            primary = p.text, onPrimary = p.bg, primaryContainer = p.fill, onPrimaryContainer = p.text,
            secondary = p.text2, onSecondary = p.bg, secondaryContainer = p.fill, onSecondaryContainer = p.text,
            tertiary = p.text2, background = p.bg, onBackground = p.text,
            surface = p.bg, onSurface = p.text, surfaceVariant = p.fill, onSurfaceVariant = p.text2,
            surfaceTint = Color.Transparent, outline = p.ring, outlineVariant = p.line,
            error = p.danger, onError = p.bg,
            surfaceContainerLowest = p.bg, surfaceContainerLow = p.bg, surfaceContainer = p.bg,
            surfaceContainerHigh = p.bg, surfaceContainerHighest = p.fill,
        )
    }
    val typography = Typography(
        bodyLarge = Type.body, bodyMedium = Type.caption, bodySmall = Type.footnote,
        titleLarge = Type.status, titleMedium = Type.bodyMedium, labelLarge = Type.bodyMedium,
        headlineSmall = Type.status,
    )
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}
