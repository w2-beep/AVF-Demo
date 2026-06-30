package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.audio_video_framework_demo.TextStyle
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState
import kotlin.math.roundToInt

// ============================================================================
// 文字→样式 / 花字 controls (剪映, ADR-0036). All magnitudes are em-relative
// fractions (resolution-independent). Live edits stream via SetTextStyleLive (no
// undo); a release / discrete tap fires SetTextStyleCommit (one undo). The whole
// TextStyle is the single source of truth, including the solid fill colour.
// ============================================================================

// Outline width (em) ceiling for a CLEAN edge: the core maps outline_t = 8·width
// and clamps it at kMaxOutlineT=0.5, so beyond 0.0625 the outline stops growing
// and aliases at the corners (MSDF spread edge, pad=3). Stay just under that.
private const val OUTLINE_CLEAN_MAX = 0.05f

private val SWATCHES: List<Long> = listOf(
    0xFFFFFFFFL, 0x000000FFL, 0xFF3B30FFL, 0xFF9500FFL, 0xFFD60AFFL,
    0x34C759FFL, 0x32ADE6FFL, 0x007AFFFFL, 0xAF52DEFFL, 0xFF2D55FFL,
)

private class GradientPreset(
    val label: String,
    val angle: Float,
    val positions: FloatArray,
    val colors: LongArray,
)

private val GRADIENTS: List<GradientPreset> = listOf(
    GradientPreset("日落", 90f, floatArrayOf(0f, 0.5f, 1f), longArrayOf(0xFF3B30FFL, 0xFF9500FFL, 0xFFD60AFFL)),
    GradientPreset("海洋", 90f, floatArrayOf(0f, 1f), longArrayOf(0x32ADE6FFL, 0x5856D6FFL)),
    GradientPreset("糖果", 90f, floatArrayOf(0f, 1f), longArrayOf(0xFF2D55FFL, 0xAF52DEFFL)),
    GradientPreset("青柠", 90f, floatArrayOf(0f, 1f), longArrayOf(0x34C759FFL, 0xFFD60AFFL)),
)

/** A 剪映 一键花字: a complete look (fill + decorations) that REPLACES the clip's
 *  whole TextStyle (the entrance animation is left untouched). */
private class FancyPreset(val label: String, val style: TextStyle)

private val FANCY: List<FancyPreset> = listOf(
    FancyPreset("默认", TextStyle()),
    FancyPreset("白底黑边", TextStyle(fillRgba = 0xFFFFFFFFL, outlineWidth = 0.05f, outlineRgba = 0x000000FFL)),
    FancyPreset("黄字描边", TextStyle(fillRgba = 0xFFD60AFFL, outlineWidth = 0.045f, outlineRgba = 0x000000FFL)),
    FancyPreset("红黑描边", TextStyle(fillRgba = 0xFF3B30FFL, outlineWidth = 0.05f, outlineRgba = 0x000000FFL)),
    FancyPreset(
        "霓虹发光",
        TextStyle(
            fillRgba = 0xFFFFFFFFL, outlineWidth = 0.03f, outlineRgba = 0x0A2A4AFFL,
            glowEnabled = true, glowRgba = 0x32D6E6FFL, glowRadius = 0.12f, glowIntensity = 1.5f,
        ),
    ),
    FancyPreset(
        "彩色渐变",
        TextStyle(
            outlineWidth = 0.045f, outlineRgba = 0x000000FFL,
            gradientAngle = 90f,
            gradientStopPositions = floatArrayOf(0f, 0.5f, 1f),
            gradientStopColors = longArrayOf(0xFF2D55FFL, 0xAF52DEFFL, 0x32ADE6FFL),
        ),
    ),
    FancyPreset(
        "阴影标题",
        TextStyle(
            fillRgba = 0xFFFFFFFFL,
            shadowEnabled = true, shadowDx = 0.02f, shadowDy = 0.02f,
            shadowSoftness = 0.02f, shadowRgba = 0x000000B0L,
        ),
    ),
    FancyPreset(
        "标签底",
        TextStyle(
            fillRgba = 0xFFFFFFFFL,
            backgroundEnabled = true, backgroundRgba = 0x000000FFL,
            backgroundRadius = 0.25f, backgroundPadding = 0.18f,
        ),
    ),
)

// --- 0xRRGGBBAA <-> Compose Color helpers ----------------------------------

private fun Long.argbInt(): Int {
    val r = ((this ushr 24) and 0xFF).toInt()
    val g = ((this ushr 16) and 0xFF).toInt()
    val b = ((this ushr 8) and 0xFF).toInt()
    val a = (this and 0xFF).toInt()
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

private fun Long.toColor(): Color = Color(this.argbInt())

private fun rgba(r: Int, g: Int, b: Int, a: Int): Long =
    ((r.toLong() and 0xFF) shl 24) or ((g.toLong() and 0xFF) shl 16) or
        ((b.toLong() and 0xFF) shl 8) or (a.toLong() and 0xFF)

private fun hsvToRgba(h: Float, s: Float, v: Float, a: Float): Long {
    val hsv = floatArrayOf(h, s, v)
    val argb = android.graphics.Color.HSVToColor((a * 255f).roundToInt().coerceIn(0, 255), hsv)
    return rgba(
        android.graphics.Color.red(argb),
        android.graphics.Color.green(argb),
        android.graphics.Color.blue(argb),
        android.graphics.Color.alpha(argb),
    )
}

// ============================================================================
// 样式 tab
// ============================================================================

@Composable
fun TextStyleTab(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    val clip = state.editingTextClipId?.let { state.project.findClip(it) }
        ?: state.selectedClip?.takeIf { it.isText }
    if (clip == null) {
        Text("请先选择一个文字片段", color = StudioColors.OnSurfaceMuted, fontSize = 13.sp)
        return
    }
    // Derive the working look straight from the clip every recomposition (no local
    // copy): onSetTextStyleLive updates the project synchronously, so sliders still
    // track the drag AND a 花字 preset applied on another tab shows up here with no
    // staleness (TextStyle's arrays make a remembered copy compare unreliable).
    val s = clip.textStyle ?: TextStyle()
    fun live(ns: TextStyle) { onIntent(EditorIntent.SetTextStyleLive(ns)) }
    fun commit(ns: TextStyle) { onIntent(EditorIntent.SetTextStyleCommit(ns)) }

    Column(
        Modifier
            .fillMaxWidth()
            .heightForPanel()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        FillSection(s, ::live, ::commit)
        OutlineSection(s, ::live, ::commit)
        ShadowSection(s, ::live, ::commit)
        BackgroundSection(s, ::live, ::commit)
        GlowSection(s, ::live, ::commit)
        AlignSection(s, ::commit)
        LabeledSlider("字间距", s.letterSpacing, -0.1f..0.6f, fmt(s.letterSpacing),
            { live(s.copy(letterSpacing = it)) }, { commit(s) })
        LabeledSlider("行间距", s.lineSpacing, 0.8f..2.5f, fmt(s.lineSpacing),
            { live(s.copy(lineSpacing = it)) }, { commit(s) })
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun FillSection(s: TextStyle, live: (TextStyle) -> Unit, commit: (TextStyle) -> Unit) {
    val gradientOn = s.gradientStopColors.size >= 2
    SectionHeader("填充")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SegChip("纯色", !gradientOn) {
            // Clear gradient → fall back to the solid fill (剪映: 纯色/渐变 互斥).
            commit(s.copy(gradientStopPositions = floatArrayOf(), gradientStopColors = longArrayOf()))
        }
        SegChip("渐变", gradientOn) {
            if (!gradientOn) {
                val g = GRADIENTS.first()
                commit(s.copy(gradientAngle = g.angle, gradientStopPositions = g.positions, gradientStopColors = g.colors))
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    if (!gradientOn) {
        ColorField("颜色", s.fillRgba, { live(s.copy(fillRgba = it)) }, { commit(s.copy(fillRgba = it)) })
    } else {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            for (g in GRADIENTS) {
                val selected = g.colors.contentEquals(s.gradientStopColors)
                GradientChip(g, selected) {
                    commit(s.copy(gradientAngle = g.angle, gradientStopPositions = g.positions, gradientStopColors = g.colors))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        LabeledSlider("角度", s.gradientAngle, 0f..360f, "${s.gradientAngle.roundToInt()}°",
            { live(s.copy(gradientAngle = it)) }, { commit(s) })
    }
}

@Composable
private fun OutlineSection(s: TextStyle, live: (TextStyle) -> Unit, commit: (TextStyle) -> Unit) {
    val on = s.outlineWidth > 0f
    ToggleHeader("描边", on) { enabled ->
        commit(s.copy(outlineWidth = if (enabled) 0.035f else 0f))
    }
    if (on) {
        // Cap at OUTLINE_CLEAN_MAX: above ~0.0625 em the core clamps outline_t at
        // its spread edge (kMaxOutlineT=0.5) where MSDF corners alias (锯齿角). The
        // slider stays inside the clean range so the outline never goes jagged.
        LabeledSlider("粗细", s.outlineWidth, 0.005f..OUTLINE_CLEAN_MAX, fmt(s.outlineWidth),
            { live(s.copy(outlineWidth = it)) }, { commit(s) })
        ColorField("颜色", s.outlineRgba, { live(s.copy(outlineRgba = it)) }, { commit(s.copy(outlineRgba = it)) })
    }
}

@Composable
private fun ShadowSection(s: TextStyle, live: (TextStyle) -> Unit, commit: (TextStyle) -> Unit) {
    ToggleHeader("阴影", s.shadowEnabled) { enabled ->
        commit(
            if (enabled) s.copy(shadowEnabled = true, shadowDx = 0.02f, shadowDy = 0.02f, shadowSoftness = 0.02f)
            else s.copy(shadowEnabled = false),
        )
    }
    if (s.shadowEnabled) {
        LabeledSlider("水平", s.shadowDx, -0.1f..0.1f, fmt(s.shadowDx),
            { live(s.copy(shadowDx = it)) }, { commit(s) })
        LabeledSlider("垂直", s.shadowDy, -0.1f..0.1f, fmt(s.shadowDy),
            { live(s.copy(shadowDy = it)) }, { commit(s) })
        LabeledSlider("柔和", s.shadowSoftness, 0f..0.1f, fmt(s.shadowSoftness),
            { live(s.copy(shadowSoftness = it)) }, { commit(s) })
        ColorField("颜色", s.shadowRgba, { live(s.copy(shadowRgba = it)) }, { commit(s.copy(shadowRgba = it)) })
    }
}

@Composable
private fun BackgroundSection(s: TextStyle, live: (TextStyle) -> Unit, commit: (TextStyle) -> Unit) {
    ToggleHeader("背景", s.backgroundEnabled) { enabled ->
        commit(
            if (enabled) s.copy(backgroundEnabled = true, backgroundRadius = 0.2f, backgroundPadding = 0.15f)
            else s.copy(backgroundEnabled = false),
        )
    }
    if (s.backgroundEnabled) {
        LabeledSlider("圆角", s.backgroundRadius, 0f..0.5f, fmt(s.backgroundRadius),
            { live(s.copy(backgroundRadius = it)) }, { commit(s) })
        LabeledSlider("边距", s.backgroundPadding, 0f..0.4f, fmt(s.backgroundPadding),
            { live(s.copy(backgroundPadding = it)) }, { commit(s) })
        ColorField("颜色", s.backgroundRgba, { live(s.copy(backgroundRgba = it)) }, { commit(s.copy(backgroundRgba = it)) })
    }
}

@Composable
private fun GlowSection(s: TextStyle, live: (TextStyle) -> Unit, commit: (TextStyle) -> Unit) {
    ToggleHeader("外发光", s.glowEnabled) { enabled ->
        commit(
            if (enabled) s.copy(glowEnabled = true, glowRadius = 0.1f, glowIntensity = 1.2f)
            else s.copy(glowEnabled = false),
        )
    }
    if (s.glowEnabled) {
        LabeledSlider("半径", s.glowRadius, 0f..0.2f, fmt(s.glowRadius),
            { live(s.copy(glowRadius = it)) }, { commit(s) })
        LabeledSlider("强度", s.glowIntensity, 0f..2f, fmt(s.glowIntensity),
            { live(s.copy(glowIntensity = it)) }, { commit(s) })
        ColorField("颜色", s.glowRgba, { live(s.copy(glowRgba = it)) }, { commit(s.copy(glowRgba = it)) })
    }
}

@Composable
private fun AlignSection(s: TextStyle, commit: (TextStyle) -> Unit) {
    SectionHeader("对齐")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SegChip("左", s.align == TextStyle.ALIGN_LEFT) { commit(s.copy(align = TextStyle.ALIGN_LEFT)) }
        SegChip("中", s.align == TextStyle.ALIGN_CENTER) { commit(s.copy(align = TextStyle.ALIGN_CENTER)) }
        SegChip("右", s.align == TextStyle.ALIGN_RIGHT) { commit(s.copy(align = TextStyle.ALIGN_RIGHT)) }
    }
}

// ============================================================================
// 花字 tab — one-tap full looks
// ============================================================================

@Composable
fun TextFancyTab(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    val clip = state.editingTextClipId?.let { state.project.findClip(it) }
        ?: state.selectedClip?.takeIf { it.isText }
    if (clip == null) {
        Text("请先选择一个文字片段", color = StudioColors.OnSurfaceMuted, fontSize = 13.sp)
        return
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (preset in FANCY) {
            FancyChip(preset) { onIntent(EditorIntent.SetTextStyleCommit(preset.style)) }
        }
    }
}

@Composable
private fun FancyChip(preset: FancyPreset, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(width = 72.dp, height = 56.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(StudioColors.SurfaceVariant)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            // A tiny preview of the look's fill (solid or first gradient stop).
            val sw = if (preset.style.gradientStopColors.size >= 2)
                preset.style.gradientStopColors.first() else preset.style.fillRgba
            Text(
                "字",
                color = sw.toColor(),
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(preset.label, color = StudioColors.OnSurfaceMuted, fontSize = 11.sp)
    }
}

// ============================================================================
// Reusable bits
// ============================================================================

private fun fmt(v: Float): String = "%.2f".format(v)

@Composable
private fun SectionHeader(title: String) {
    Text(title, color = StudioColors.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun ToggleHeader(title: String, checked: Boolean, onCheck: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = StudioColors.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheck,
            colors = SwitchDefaults.colors(checkedTrackColor = StudioColors.Accent),
        )
    }
}

@Composable
private fun SegChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) StudioColors.Accent.copy(alpha = 0.18f) else StudioColors.SurfaceVariant)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) StudioColors.Accent else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(label, color = if (selected) StudioColors.OnSurface else StudioColors.OnSurfaceMuted, fontSize = 13.sp)
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValue: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, color = StudioColors.OnSurfaceMuted, fontSize = 12.sp, modifier = Modifier.width(52.dp))
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValue,
            valueRange = range,
            onValueChangeFinished = onCommit,
            modifier = Modifier.weight(1f),
        )
        Text(valueText, color = StudioColors.OnSurfaceMuted, fontSize = 11.sp,
            modifier = Modifier.width(44.dp))
    }
}

@Composable
private fun GradientChip(g: GradientPreset, selected: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(width = 56.dp, height = 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Brush.horizontalGradient(g.colors.map { it.toColor() }))
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) StudioColors.Accent else Color.White.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(8.dp),
                )
                .clickable(onClick = onClick),
        )
        Spacer(Modifier.height(4.dp))
        Text(g.label, color = StudioColors.OnSurfaceMuted, fontSize = 11.sp)
    }
}

/** Swatch row (preset colours) + a 自定义 toggle that expands an inline HSV
 *  picker. A swatch tap commits immediately (one undo); the HSV picker streams
 *  Live while dragging and commits on release. */
@Composable
private fun ColorField(label: String, rgba: Long, onLive: (Long) -> Unit, onCommit: (Long) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = StudioColors.OnSurfaceMuted, fontSize = 12.sp, modifier = Modifier.width(52.dp))
            Box(
                Modifier.size(22.dp).clip(CircleShape).background(rgba.toColor())
                    .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
            )
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (c in SWATCHES) {
                Swatch(c, selected = c == rgba) { onCommit(c) }
            }
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(StudioColors.SurfaceVariant)
                    .border(1.dp, if (expanded) StudioColors.Accent else Color.White.copy(alpha = 0.2f), CircleShape)
                    .clickable { expanded = !expanded },
                contentAlignment = Alignment.Center,
            ) {
                Text("+", color = StudioColors.OnSurface, fontSize = 16.sp)
            }
        }
        if (expanded) HsvPicker(rgba, onLive, onCommit)
    }
}

@Composable
private fun Swatch(color: Long, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(color.toColor())
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) StudioColors.Accent else Color.White.copy(alpha = 0.2f),
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
    )
}

/** Inline HSV picker: a 2D Saturation/Value box + a hue bar + an alpha bar.
 *  Seeded once from [rgba]; thereafter it DRIVES the colour out (so dragging into
 *  a corner where S/V collapse doesn't lose the hue). */
@Composable
private fun HsvPicker(rgba: Long, onLive: (Long) -> Unit, onCommit: (Long) -> Unit) {
    // Seed ONCE from the colour the field had when the picker was opened; the
    // picker then drives the colour outward (so collapsing S/V never loses hue).
    val initHsv = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(rgba.argbInt(), it) } }
    var hue by remember { mutableFloatStateOf(initHsv[0]) }
    var sat by remember { mutableFloatStateOf(initHsv[1]) }
    var value by remember { mutableFloatStateOf(initHsv[2]) }
    var alpha by remember { mutableFloatStateOf((rgba and 0xFF).toInt() / 255f) }
    fun current() = hsvToRgba(hue, sat, value, alpha)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Saturation / Value box.
        var svSize by remember { mutableStateOf(IntSize.Zero) }
        Box(
            Modifier
                .fillMaxWidth()
                .height(130.dp)
                .clip(RoundedCornerShape(8.dp))
                .onSizeChanged { svSize = it }
                .background(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))))
                .pointerInput(svSize) {
                    detectTapGestures { o ->
                        if (svSize.width > 0 && svSize.height > 0) {
                            sat = (o.x / svSize.width).coerceIn(0f, 1f)
                            value = (1f - o.y / svSize.height).coerceIn(0f, 1f)
                            onCommit(current())
                        }
                    }
                }
                .pointerInput(svSize) {
                    detectDragGestures(onDragEnd = { onCommit(current()) }) { change, _ ->
                        if (svSize.width > 0 && svSize.height > 0) {
                            sat = (change.position.x / svSize.width).coerceIn(0f, 1f)
                            value = (1f - change.position.y / svSize.height).coerceIn(0f, 1f)
                            onLive(current())
                        }
                    }
                },
        ) {
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black))))
            val tx = (sat * svSize.width).roundToInt() - 8
            val ty = ((1f - value) * svSize.height).roundToInt() - 8
            Box(
                Modifier
                    .offset { IntOffset(tx, ty) }
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(2.dp, Color.Black.copy(alpha = 0.4f), CircleShape),
            )
        }
        // Hue bar.
        BarSlider(
            brush = Brush.horizontalGradient(
                (0..6).map { Color.hsv(it * 60f, 1f, 1f) },
            ),
            fraction = hue / 360f,
            onLive = { f -> hue = f * 360f; onLive(current()) },
            onCommit = { onCommit(current()) },
        )
        // Alpha bar.
        BarSlider(
            brush = Brush.horizontalGradient(
                listOf(hsvToRgba(hue, sat, value, 0f).toColor(), hsvToRgba(hue, sat, value, 1f).toColor()),
            ),
            fraction = alpha,
            onLive = { f -> alpha = f; onLive(current()) },
            onCommit = { onCommit(current()) },
        )
    }
}

@Composable
private fun BarSlider(
    brush: Brush,
    fraction: Float,
    onLive: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    var w by remember { mutableStateOf(0) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(22.dp)
            .clip(RoundedCornerShape(11.dp))
            .onSizeChanged { w = it.width }
            .background(brush)
            .pointerInput(w) {
                detectTapGestures { o -> if (w > 0) { onLive((o.x / w).coerceIn(0f, 1f)); onCommit() } }
            }
            .pointerInput(w) {
                detectDragGestures(onDragEnd = { onCommit() }) { change, _ ->
                    if (w > 0) onLive((change.position.x / w).coerceIn(0f, 1f))
                }
            },
    ) {
        Box(
            Modifier
                .offset { IntOffset((fraction.coerceIn(0f, 1f) * w).roundToInt() - 9, 0) }
                .size(width = 18.dp, height = 22.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(Color.White.copy(alpha = 0.9f))
                .border(2.dp, Color.Black.copy(alpha = 0.35f), RoundedCornerShape(9.dp)),
        )
    }
}

// A bounded height for the scrollable 样式 list so the panel never eats the whole
// screen (剪映 keeps the canvas visible above the panel).
private fun Modifier.heightForPanel(): Modifier = this.height(300.dp)
