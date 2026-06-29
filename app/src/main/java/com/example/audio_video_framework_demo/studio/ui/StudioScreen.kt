package com.example.audio_video_framework_demo.studio.ui

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Diamond
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState

@Composable
fun StudioScreen(
    state: StudioUiState,
    onIntent: (EditorIntent) -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onImportClick: () -> Unit,
    onImportImageClick: () -> Unit,
    onBack: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            onIntent(EditorIntent.ConsumeMessage)
        }
    }

    Scaffold(
        containerColor = StudioColors.Background,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .background(StudioColors.Background),
        ) {
            TopBar(
                exporting = state.exporting,
                canExport = state.hasContent && !state.exporting,
                onBack = onBack,
                onImport = onImportClick,
                onImportImage = onImportImageClick,
                onExport = { onIntent(EditorIntent.Export) },
            )

            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (state.hasContent) {
                    // 剪映-style: fit the video INSIDE the preview pane (letterboxed,
                    // centred, with margins) instead of stretching to full width.
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val ratio = state.project.projectWidth.toFloat() / state.project.projectHeight
                        val paneRatio = maxWidth.value / maxHeight.value
                        val fitW = if (paneRatio > ratio) maxHeight * ratio else maxWidth
                        val fitH = if (paneRatio > ratio) maxHeight else maxWidth / ratio
                        Box(Modifier.size(fitW, fitH)) {
                            PreviewSurface(
                                modifier = Modifier.fillMaxSize(),
                                onSurfaceAvailable = onSurfaceAvailable,
                                onSurfaceDestroyed = onSurfaceDestroyed,
                            )
                            // 剪映 canvas direct manipulation (ADR-0003): show the
                            // transform box when ANY clip (video / freeze / text)
                            // is selected and visible at the playhead. Text Clips
                            // carry their measured source dims so the box hugs the
                            // rendered text (Phase 2).
                            val sel = state.selectedClip
                            if (sel != null &&
                                state.playheadUs >= sel.timelineStartUs &&
                                state.playheadUs < sel.timelineEndUs
                            ) {
                                val density = LocalDensity.current
                                // Show the resolved pose at the playhead: static
                                // fields, or the animated curve sample for a
                                // keyframed clip (demo ADR-0004) so the box hugs
                                // the moving picture.
                                val fps = state.project.projectFps.coerceAtLeast(1)
                                val frameUs = 1_000_000L / fps
                                val gridUs = (state.playheadUs / frameUs) * frameUs
                                val pose = sel.evalAt(sel.keyframeAnchorAt(gridUs))
                                CanvasTransformOverlay(
                                    paneWidthPx = with(density) { fitW.toPx() },
                                    paneHeightPx = with(density) { fitH.toPx() },
                                    clip = sel,
                                    onIntent = onIntent,
                                    modifier = Modifier.fillMaxSize(),
                                    seedScale = pose.scale,
                                    seedTx = pose.translateX,
                                    seedTy = pose.translateY,
                                    seedRot = pose.rotationDeg,
                                )
                            }
                        }
                    }
                    if (state.isRebuilding) {
                        CircularProgressIndicator(color = StudioColors.Accent)
                    }
                } else {
                    EmptyState(onImportClick)
                }
            }

            if (state.hasContent) {
                TransportBar(state, onIntent)
                Timeline(
                    state = state,
                    onIntent = onIntent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .background(StudioColors.Background),
                )
            }

            ToolPanel(state, onIntent)
            BottomToolbar(state, onIntent)

            if (state.exporting) {
                LinearProgressIndicator(
                    progress = { state.exportProgress },
                    modifier = Modifier.fillMaxWidth(),
                    color = StudioColors.Accent,
                )
            }
        }
    }
}

@Composable
private fun TopBar(
    exporting: Boolean,
    canExport: Boolean,
    onBack: () -> Unit,
    onImport: () -> Unit,
    onImportImage: () -> Unit,
    onExport: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(StudioColors.Surface)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = StudioColors.OnSurface)
        }
        Text("剪辑", color = StudioColors.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onImport) {
            Icon(Icons.Filled.Add, contentDescription = "导入视频", tint = StudioColors.OnSurface)
        }
        IconButton(onClick = onImportImage) {
            Icon(Icons.Filled.Image, contentDescription = "导入图片", tint = StudioColors.OnSurface)
        }
        Button(
            onClick = onExport,
            enabled = canExport,
        ) {
            Text(if (exporting) "导出中…" else "导出")
        }
    }
}

@Composable
private fun PreviewSurface(
    modifier: Modifier,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        onSurfaceAvailable(holder.surface)
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        onSurfaceDestroyed()
                    }
                })
            }
        },
    )
}

@Composable
private fun EmptyState(onImportClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("还没有素材", color = StudioColors.OnSurfaceMuted, fontSize = 15.sp)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onImportClick) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("导入视频")
        }
    }
}

@Composable
private fun TransportBar(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { onIntent(EditorIntent.Undo) }, enabled = state.canUndo) {
            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "撤销", tint = iconTint(state.canUndo))
        }
        IconButton(onClick = { onIntent(EditorIntent.Redo) }, enabled = state.canRedo) {
            Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "重做", tint = iconTint(state.canRedo))
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = { onIntent(EditorIntent.PlayPause) }) {
            Icon(
                if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (state.isPlaying) "暂停" else "播放",
                tint = StudioColors.OnSurface,
            )
        }
        Spacer(Modifier.weight(1f))
        Text(
            "${formatClock(state.playheadUs)} / ${formatClock(state.durationUs)}",
            color = StudioColors.OnSurfaceMuted,
            fontSize = 12.sp,
        )
        // 剪映: the ◆ keyframe toggle lives on the right of this control row (next
        // to undo/redo), not in a panel. Enabled only when a clip is selected and
        // the playhead sits inside it; filled when the playhead is ON a Keyframe.
        val (kfEnabled, kfOn) = selectedClipKeyframeState(state)
        Spacer(Modifier.width(4.dp))
        IconButton(onClick = { onIntent(EditorIntent.ToggleKeyframe) }, enabled = kfEnabled) {
            Icon(
                if (kfOn) Icons.Filled.Diamond else Icons.Outlined.Diamond,
                contentDescription = if (kfOn) "删除关键帧" else "添加关键帧",
                tint = when {
                    !kfEnabled -> StudioColors.OnSurfaceMuted.copy(alpha = 0.4f)
                    kfOn -> StudioColors.Accent
                    else -> StudioColors.OnSurface
                },
            )
        }
    }
}

/** (enabled, onKeyframe) for the ◆ button: enabled when a clip is selected and
 *  the playhead sits inside it; onKeyframe when the grid-snapped playhead lands
 *  on one of its Keyframes (within half a frame). */
private fun selectedClipKeyframeState(state: StudioUiState): Pair<Boolean, Boolean> {
    val clip = state.selectedClip ?: return false to false
    if (state.playheadUs < clip.timelineStartUs || state.playheadUs >= clip.timelineEndUs) {
        return false to false
    }
    val frameUs = 1_000_000L / state.project.projectFps.coerceAtLeast(1)
    val gridUs = (state.playheadUs / frameUs) * frameUs
    val on = clip.keyframes.any { k ->
        val t = clip.keyframeTimelineUs(k.atUs)
        t != null && kotlin.math.abs(t - gridUs) <= frameUs / 2 + 1
    }
    return true to on
}

@Composable
private fun BottomToolbar(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(StudioColors.Surface)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        for (tool in StudioTools.all) {
            val active = state.activeTool == tool.id
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .size(width = 56.dp, height = 56.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) StudioColors.SurfaceVariant else Color.Transparent)
                    .clickableTool { onIntent(EditorIntent.SelectTool(if (active) null else tool.id)) },
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    tool.icon,
                    contentDescription = tool.label,
                    tint = if (active) StudioColors.Accent else StudioColors.OnSurface,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.height(4.dp))
                Text(tool.label, color = if (active) StudioColors.Accent else StudioColors.OnSurfaceMuted, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ToolPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    when (state.activeTool) {
        StudioTools.EDIT -> EditPanel(state, onIntent)
        StudioTools.TEXT -> TextPanel(onIntent)
        StudioTools.SPEED -> SpeedPanel(state, onIntent)
        StudioTools.EFFECT, StudioTools.TRANSITION, StudioTools.RATIO -> PlaceholderPanel(state.activeTool!!)
        else -> {}
    }
}

@Composable
private fun EditPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
            PanelAction(Icons.Filled.ContentCut, "分割") { onIntent(EditorIntent.SplitAtPlayhead) }
            PanelAction(Icons.Filled.AcUnit, "定格") { onIntent(EditorIntent.FreezeAtPlayhead) }
            PanelAction(Icons.Filled.Delete, "删除", enabled = state.selectedClipId != null) { onIntent(EditorIntent.DeleteSelected) }
            PanelAction(Icons.Filled.ContentCopy, "复制", enabled = state.selectedClipId != null) { onIntent(EditorIntent.DuplicateSelected) }
        }
    }
}

@Composable
private fun TextPanel(onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        var text by remember { mutableStateOf("") }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("输入文字") },
            modifier = Modifier.fillMaxWidth(),
            // 多行:软键盘回车插入换行(singleLine=true 会把 IME 动作变成「完成」,
            // 吞掉换行)。native Text Pass 支持 \n 换行(ADR-0037)。
            singleLine = false,
            minLines = 2,
            maxLines = 5,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { if (text.isNotBlank()) { onIntent(EditorIntent.AddText(text)); text = "" } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("添加文字") }
    }
}

@Composable
private fun SpeedPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        val clip = state.selectedClip
        if (clip == null) {
            Text("请先选择一个片段", color = StudioColors.OnSurfaceMuted, fontSize = 13.sp)
            return@PanelContainer
        }
        var speed by remember(clip.id) { mutableStateOf(clip.speed) }
        var pitchFollow by remember(clip.id) { mutableStateOf(clip.pitchFollow) }
        Text("速度 ${"%.2f".format(speed)}x", color = StudioColors.OnSurface, fontSize = 14.sp)
        androidx.compose.material3.Slider(
            value = speed,
            onValueChange = { speed = it },
            valueRange = 0.25f..4f,
            onValueChangeFinished = { onIntent(EditorIntent.SetSpeedSelected(speed, pitchFollow)) },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = pitchFollow, onCheckedChange = {
                pitchFollow = it
                onIntent(EditorIntent.SetSpeedSelected(speed, it))
            })
            Spacer(Modifier.width(8.dp))
            Text("变调（音高随速度）", color = StudioColors.OnSurface, fontSize = 13.sp)
        }
    }
}

@Composable
private fun PlaceholderPanel(toolId: String) {
    val label = StudioTools.all.firstOrNull { it.id == toolId }?.label ?: ""
    PanelContainer {
        Text("「$label」敬请期待", color = StudioColors.OnSurfaceMuted, fontSize = 14.sp)
        Spacer(Modifier.height(4.dp))
        Text("底层能力已具备，UI 接入中。", color = StudioColors.OnSurfaceMuted, fontSize = 12.sp)
    }
}

@Composable
private fun PanelContainer(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(StudioColors.Surface)
            .padding(16.dp),
        content = content,
    )
}

@Composable
private fun PanelAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickableTool(enabled, onClick),
    ) {
        Icon(icon, contentDescription = label, tint = iconTint(enabled), modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = iconTint(enabled), fontSize = 12.sp)
    }
}

private fun Modifier.clickableTool(enabled: Boolean = true, onClick: () -> Unit): Modifier =
    if (enabled) this.clickable(onClick = onClick) else this

private fun iconTint(enabled: Boolean): Color =
    if (enabled) StudioColors.OnSurface else StudioColors.OnSurfaceMuted.copy(alpha = 0.4f)

private fun formatClock(us: Long): String {
    val totalSec = (us / 1_000_000).coerceAtLeast(0)
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}
