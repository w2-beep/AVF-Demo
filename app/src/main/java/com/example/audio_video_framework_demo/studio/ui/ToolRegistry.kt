package com.example.audio_video_framework_demo.studio.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.TextFields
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

    val all: List<StudioTool> = listOf(
        StudioTool(EDIT, "剪辑", Icons.Filled.ContentCut),
        StudioTool(TEXT, "文字", Icons.Filled.TextFields),
        StudioTool(PIP, "画中画", Icons.Filled.PictureInPicture),
        StudioTool(SPEED, "变速", Icons.Filled.Speed),
        StudioTool(EFFECT, "特效", Icons.Filled.AutoAwesome, placeholder = true),
        StudioTool(TRANSITION, "转场", Icons.Filled.Animation, placeholder = true),
        StudioTool(RATIO, "比例", Icons.Filled.AspectRatio, placeholder = true),
    )

    private fun tool(id: String): StudioTool = all.first { it.id == id }

    // 剪映-style contextual bottom bar: the toolbar swaps to the selected clip's
    // operations, and falls back to the root add/project menu when nothing is
    // selected. Panels are unchanged — each tool already acts on the selection.

    /** Nothing selected: the root menu (add flows + project-level tools). */
    val root: List<StudioTool> = all

    /** A video / image / freeze clip is selected: per-clip editing ops. */
    val videoClipTools: List<StudioTool> = listOf(
        tool(EDIT), tool(SPEED), tool(EFFECT),
    )

    /** A Text Clip is selected: 文字 (输入/样式/花字/动画) + 剪辑 (分割/删除/复制). */
    val textClipTools: List<StudioTool> = listOf(
        tool(TEXT), tool(EDIT),
    )
}
