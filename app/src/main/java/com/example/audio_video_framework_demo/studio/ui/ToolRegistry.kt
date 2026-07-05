package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Declarative tool registry (ADR-0001 extensibility): the bottom toolbar renders
 * this list. Add a feature = add a [StudioTool] here + a branch in the panel
 * switch; no edit to the toolbar body. [placeholder] tools render a "敬请期待"
 * panel (backend exists but UI not wired yet, or backend pending).
 */
data class StudioTool(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val placeholder: Boolean = false,
)

object StudioTools {
    const val EDIT = "edit"
    const val TEXT = "text"
    const val PIP = "pip"
    const val SPEED = "speed"
    const val EFFECT = "effect"
    const val TRANSITION = "transition"
    const val RATIO = "ratio"

    // Contextual ops for a SELECTED Effect Segment (特效段, 剪映 画面特效). Not in the
    // root menu — they appear only while a 特效段 is selected, mirroring how a
    // selected clip swaps the bar to its per-clip ops (demo ADR-0009).
    const val EFFECT_ADJUST = "effect_adjust"
    const val EFFECT_REPLACE = "effect_replace"

    // Every tool that can drive a panel/label. `root` (below) is the SUBSET shown
    // in the no-selection bar; the effect-context tools live here only for label
    // lookup + panel dispatch, not the root menu.
    val all: List<StudioTool> = listOf(
        StudioTool(EDIT, "剪辑", Icons.Filled.ContentCut),
        StudioTool(TEXT, "文字", Icons.Filled.TextFields),
        StudioTool(PIP, "画中画", Icons.Filled.PictureInPicture),
        StudioTool(SPEED, "变速", Icons.Filled.Speed),
        StudioTool(EFFECT, "特效", Icons.Filled.AutoAwesome),
        StudioTool(TRANSITION, "转场", Icons.Filled.Animation),
        StudioTool(RATIO, "比例", Icons.Filled.AspectRatio, placeholder = true),
        StudioTool(EFFECT_ADJUST, "调节", Icons.Filled.Tune),
        StudioTool(EFFECT_REPLACE, "替换", Icons.Filled.SwapHoriz),
    )

    private fun tool(id: String): StudioTool = all.first { it.id == id }

    // 剪映-style contextual bottom bar: the toolbar swaps to the selected clip's
    // operations, and falls back to the root add/project menu when nothing is
    // selected. Panels are unchanged — each tool already acts on the selection.

    /** Nothing selected: the root menu (add flows + project-level tools). */
    val root: List<StudioTool> = listOf(
        tool(EDIT), tool(TEXT), tool(PIP), tool(SPEED),
        tool(EFFECT), tool(TRANSITION), tool(RATIO),
    )

    /** A video / image / freeze clip is selected: per-clip editing ops. 特效 is NOT
     *  here — a 剪映 特效 is an independent Effect Segment placed from the root menu
     *  (demo ADR-0009), not a per-clip property. */
    val videoClipTools: List<StudioTool> = listOf(
        tool(EDIT), tool(SPEED),
    )

    /** A Text Clip is selected: 文字 (输入/样式/花字/动画) + 剪辑 (分割/删除/复制). */
    val textClipTools: List<StudioTool> = listOf(
        tool(TEXT), tool(EDIT),
    )

    /** An Effect Segment is selected (特效段, 剪映 画面特效): 调节 (强度 slider + 删除)
     *  and 替换 (swap effect from the catalogue). The catalogue itself is reached
     *  from the root 特效 tool to ADD a new segment (demo ADR-0009). */
    val effectClipTools: List<StudioTool> = listOf(
        tool(EFFECT_ADJUST), tool(EFFECT_REPLACE),
    )
}
