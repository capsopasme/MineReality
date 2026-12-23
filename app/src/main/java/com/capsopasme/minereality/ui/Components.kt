package com.capsopasme.minereality.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------- 页面骨架

/**
 * 二级页面：顶部一行（返回 + 右侧操作），下面是大标题，再下面是内容。
 * 内容区负责自己的滚动与底部导航栏留白。
 */
@Composable
fun Page(
    title: String,
    onBack: (() -> Unit)?,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxSize().background(p.bg).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) GlyphButton(Glyph.Back, "返回", onBack)
            Spacer(Modifier.weight(1f))
            actions()
        }
        Text(title, style = Type.largeTitle, color = p.text, modifier = Modifier.padding(horizontal = 20.dp))
        if (subtitle != null) {
            Text(
                subtitle,
                style = Type.caption,
                color = p.text2,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 2.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        content()
    }
}

// ---------------------------------------------------------------- 图标（线条绘制，不依赖图标库）

enum class Glyph { Back, Settings, Chevron, Check, Plus }

@Composable
fun GlyphIcon(glyph: Glyph, color: Color, size: Dp = 24.dp, background: Color = LocalPalette.current.bg) {
    Canvas(Modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val stroke = Stroke(width = 1.8f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun path(vararg pts: Pair<Float, Float>) = Path().apply {
            moveTo(pts[0].first * u, pts[0].second * u)
            for (i in 1 until pts.size) lineTo(pts[i].first * u, pts[i].second * u)
        }
        when (glyph) {
            Glyph.Back -> drawPath(path(15f to 5f, 8f to 12f, 15f to 19f), color, style = stroke)
            Glyph.Chevron -> drawPath(path(10f to 6f, 16f to 12f, 10f to 18f), color, style = stroke)
            Glyph.Check -> drawPath(path(5.5f to 12.5f, 10f to 17f, 18.5f to 7.5f), color, style = stroke)
            Glyph.Plus -> {
                drawPath(path(12f to 5f, 12f to 19f), color, style = stroke)
                drawPath(path(5f to 12f, 19f to 12f), color, style = stroke)
            }
            Glyph.Settings -> {
                // 三条滑杆：比齿轮更符合扁平风格
                val rows = listOf(7f to 15f, 12f to 8f, 17f to 13f)
                for ((y, knob) in rows) {
                    drawLine(color, Offset(4f * u, y * u), Offset(20f * u, y * u), 1.8f * u, StrokeCap.Round)
                    drawCircle(background, 2.6f * u, Offset(knob * u, y * u))
                    drawCircle(color, 2.6f * u, Offset(knob * u, y * u), style = Stroke(1.8f * u))
                }
            }
        }
    }
}

@Composable
fun GlyphButton(glyph: Glyph, description: String, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph, p.text)
    }
}

/** 顶部右侧的文字操作。 */
@Composable
fun TextAction(text: String, enabled: Boolean = true, color: Color? = null, style: TextStyle = Type.bodyMedium, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = style, color = if (!enabled) p.text3 else color ?: p.text)
    }
}

// ---------------------------------------------------------------- 列表行

@Composable
fun Hairline(inset: Dp = 20.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(start = inset),
        thickness = Dp.Hairline,
        color = LocalPalette.current.line,
    )
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text,
        style = Type.caption,
        color = LocalPalette.current.text2,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 6.dp),
    )
}

/** 标题 + 右侧值 + 箭头，单行。 */
@Composable
fun NavRow(title: String, value: String? = null, onClick: () -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = Type.body, color = p.text, modifier = Modifier.weight(1f))
        if (value != null) {
            Text(
                value,
                style = Type.body,
                color = p.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(start = 16.dp).weight(1f, fill = false),
            )
        }
        Spacer(Modifier.width(4.dp))
        GlyphIcon(Glyph.Chevron, p.text3, 20.dp)
    }
}

/** 标题 + 说明，可点击，右侧箭头。 */
@Composable
fun DetailRow(title: String, summary: String, warn: Boolean = false, onClick: () -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = Type.body, color = p.text)
            Text(summary, style = Type.caption, color = if (warn) p.danger else p.text2)
        }
        GlyphIcon(Glyph.Chevron, p.text3, 20.dp)
    }
}

@Composable
fun SwitchRow(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onChange(!checked) }
            .padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = Type.body, color = p.text)
            if (summary != null) Text(summary, style = Type.caption, color = p.text2)
        }
        FlatSwitch(checked, onChange)
    }
}

@Composable
fun FlatSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    Switch(
        checked = checked,
        onCheckedChange = onChange,
        colors = SwitchDefaults.colors(
            checkedThumbColor = p.bg,
            checkedTrackColor = p.text,
            checkedBorderColor = p.text,
            uncheckedThumbColor = p.text3,
            uncheckedTrackColor = p.fill,
            uncheckedBorderColor = p.ring,
        ),
    )
}

/** 扁平分段控件：选中段为正文色实底。 */
@Composable
fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(p.fill)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (o in options) {
            val on = o == selected
            val bg by animateColorAsState(if (on) p.text else Color.Transparent, tween(180), label = "seg")
            Box(
                Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .clickable(role = Role.RadioButton) { onSelect(o) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label(o), style = Type.caption, color = if (on) p.bg else p.text2)
            }
        }
    }
}

/** 圆形勾选标记：未选为细圆环，已选为正文色实心圆 + 勾。 */
@Composable
fun CheckMark(checked: Boolean, enabled: Boolean = true) {
    val p = LocalPalette.current
    val fill by animateColorAsState(if (checked) p.text else Color.Transparent, tween(150), label = "check")
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(fill)
            .border(1.5.dp, if (checked) p.text else if (enabled) p.ring else p.line, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) GlyphIcon(Glyph.Check, p.bg, 16.dp)
    }
}

/** 可切换的小药丸（筛选用）。 */
@Composable
fun Pill(text: String, on: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (on) p.text else p.fill)
            .clickable(role = Role.Checkbox, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.caption, color = if (on) p.bg else p.text2)
    }
}

// ---------------------------------------------------------------- 输入与对话框

@Composable
fun FlatField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = 1,
) {
    val p = LocalPalette.current
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else maxLines,
        textStyle = Type.body.copy(color = p.text),
        cursorBrush = SolidColor(p.text),
        modifier = modifier,
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(p.fill)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            ) {
                if (value.isEmpty()) Text(placeholder, style = Type.body, color = p.text3)
                inner()
            }
        },
    )
}

/** 扁平对话框：无阴影抬升、无色调，按钮为文字。 */
@Composable
fun FlatDialog(
    title: String,
    onDismiss: () -> Unit,
    confirm: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    destructive: Boolean = false,
    dismiss: String? = "取消",
    extra: (@Composable () -> Unit)? = null,
    body: @Composable () -> Unit,
) {
    val p = LocalPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.bg,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(18.dp),
        title = { Text(title, style = Type.bodyMedium.copy(fontSize = 18.sp, lineHeight = 24.sp), color = p.text) },
        text = body,
        confirmButton = {
            TextAction(confirm, confirmEnabled, color = if (destructive) p.danger else null, onClick = onConfirm)
        },
        dismissButton = {
            Row {
                extra?.invoke()
                if (dismiss != null) TextAction(dismiss, onClick = onDismiss)
            }
        },
    )
}
