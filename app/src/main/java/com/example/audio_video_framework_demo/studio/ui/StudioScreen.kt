package com.example.audio_video_framework_demo.studio.ui

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.audio_video_framework_demo.TextAnim
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Diamond
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.audio_video_framework_demo.NativeEditor
import com.example.audio_video_framework_demo.studio.EditorIntent
import com.example.audio_video_framework_demo.studio.StudioUiState
import com.example.audio_video_framework_demo.studio.model.CanvasRatio
import com.example.audio_video_framework_demo.studio.model.EffectCatalog
import com.example.audio_video_framework_demo.studio.model.TransitionMath

@Composable
fun StudioScreen(
    state: StudioUiState,
    onIntent: (EditorIntent) -> Unit,
    filmPresented: kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow(),
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onImportClick: () -> Unit,
    onImportImageClick: () -> Unit,
    onAddPipClick: () -> Unit,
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
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .background(StudioColors.Background),
        ) {
        Column(Modifier.fillMaxSize()) {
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
                    // 剪映: the preview fills the whole pane above the control stack
                    // (BIG, like CapCut), letterboxing the video inside. Its size is
                    // stable because the control stack below has a constant height and
                    // the keyboard pans rather than resizes (manifest adjustPan), so a
                    // ratio change only re-letterboxes within this same pane.
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val ratio = state.project.projectWidth.toFloat() / state.project.projectHeight
                        val paneRatio = maxWidth.value / maxHeight.value
                        val fitW = if (paneRatio > ratio) maxHeight * ratio else maxWidth
                        val fitH = if (paneRatio > ratio) maxHeight else maxWidth / ratio
                        // 预览 SurfaceView 铺满整个(尺寸恒定的)面板;native sink 把画布
                        // aspect-fit(letterbox)进这个固定 surface(ADR-0020)。换比例时
                        // surface 尺寸不变——SurfaceFlinger 不会把旧帧缓冲拉伸到新边界,
                        // 只有 native 的 letterbox 在新画布帧到达时改变,故不再出现短暂
                        // 拉伸/压缩(避免了把 surface 尺寸绑到视频框的旧写法)。
                        PreviewSurface(
                            modifier = Modifier.fillMaxSize(),
                            onSurfaceAvailable = onSurfaceAvailable,
                            onSurfaceDestroyed = onSurfaceDestroyed,
                        )
                        // 画布边界(剪映): the sink black-fills the whole (constant)
                        // surface, so on its own the canvas rectangle is invisible —
                        // you can't tell the ratio. Paint the app background over the
                        // SURROUND (everything outside the centered canvas rect) and
                        // stroke a thin border on the rect, so the canvas reads as a
                        // distinct ratio-shaped rectangle that changes shape with the
                        // ratio, while the surface itself never resizes (no stretch).
                        val chromeColor = StudioColors.Background
                        val canvasBorder = StudioColors.OnSurfaceMuted.copy(alpha = 0.6f)
                        Canvas(Modifier.fillMaxSize()) {
                            val cw = fitW.toPx()
                            val ch = fitH.toPx()
                            val left = ((size.width - cw) / 2f).coerceAtLeast(0f)
                            val top = ((size.height - ch) / 2f).coerceAtLeast(0f)
                            // Only one orientation's bands are non-zero (centered fit).
                            if (top > 0.5f) {
                                drawRect(chromeColor, Offset(0f, 0f), Size(size.width, top))
                                drawRect(chromeColor, Offset(0f, top + ch), Size(size.width, size.height - top - ch))
                            }
                            if (left > 0.5f) {
                                drawRect(chromeColor, Offset(0f, top), Size(left, ch))
                                drawRect(chromeColor, Offset(left + cw, top), Size(size.width - left - cw, ch))
                            }
                            drawRect(
                                color = canvasBorder,
                                topLeft = Offset(left, top),
                                size = Size(cw, ch),
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        }
                        // 剪映 canvas direct manipulation (ADR-0003): show the transform
                        // box when ANY clip (video / freeze / text) is selected and
                        // visible at the playhead. The box is pinned to the centered
                        // video rect (fitW×fitH) that mirrors the native letterbox, so
                        // its geometry matches the drawn picture, not the full surface.
                        val sel = state.selectedClip
                        if (sel != null &&
                            state.playheadUs >= sel.timelineStartUs &&
                            state.playheadUs < sel.timelineEndUs
                        ) {
                            val density = LocalDensity.current
                            // Show the resolved pose at the playhead: static fields, or
                            // the animated curve sample for a keyframed clip (demo
                            // ADR-0004) so the box hugs the moving picture.
                            val fps = state.project.projectFps.coerceAtLeast(1)
                            val frameUs = 1_000_000L / fps
                            val gridUs = (state.playheadUs / frameUs) * frameUs
                            val pose = sel.evalAt(sel.keyframeAnchorAt(gridUs))
                            Box(Modifier.size(fitW, fitH)) {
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
                    // 倒放后台任务浮标 (剪映「N个任务进行中」/「倒放 X%」, ADR-0031):
                    // 非阻塞地贴在预览左下角，带进度与取消，整个界面照常可操作。
                    if (state.reversingClipId != null) {
                        ReverseTaskPill(
                            progress = state.reverseProgress,
                            onCancel = { onIntent(EditorIntent.CancelReverse) },
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = 12.dp, bottom = 12.dp),
                        )
                    }
                } else {
                    EmptyState(onImportClick)
                }
            }

            // The control stack (transport + timeline + toolbar) is ALWAYS in flow at
            // a constant height, so the preview above it (weight 1f) stays a constant
            // BIG size — opening a tool never reflows it. Tools render as a floating
            // overlay over this stack (below), and the soft keyboard pans the whole
            // window up (manifest adjustPan) instead of resizing it, so even text
            // editing only SLIDES the canvas, never shrinks it.
            // 剪映: the whole control stack — transport, timeline AND the bottom tool
            // bar — only exists once there's a clip. On an empty project the tools
            // (剪辑/文字/变速/…) would act on nothing, so import happens solely via the
            // top +/图片 buttons and the empty-state 导入视频 button. No content ⇒ no
            // bottom bar (avoids showing a dead control state).
            if (state.hasContent) {
                TransportBar(state, onIntent)
                Timeline(
                    state = state,
                    onIntent = onIntent,
                    filmPresented = filmPresented,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StudioColors.Background),
                )
                BottomToolbar(state, onIntent)
            }
        }
        // 剪映-style floating tool page (ADR-0005 UX): the active tool renders as its
        // own bottom layer OVER the control stack — it never reflows the column, so
        // the preview keeps its size. TEXT included: its keyboard pans the window
        // (adjustPan), it doesn't resize the canvas.
        if (state.activeTool != null) {
            ToolOverlay(state, onIntent, onAddPipClick)
        }
        // 导出进度窗：全屏模态遮罩 + 居中卡片，导出期间挡住所有交互（scrim 吞点击），
        // 完成/失败由 ViewModel 翻 exporting=false 后自动消失，结果走 Snackbar 提示。
        if (state.exporting) {
            ProcessingOverlay(
                progress = state.exportProgress,
                title = "正在导出…",
                subtitle = "请勿退出或锁屏",
            )
        }
        }
    }
}

// 全屏进度窗（导出 / 倒放共用）：铺满屏幕的半透明遮罩，中央一张卡片显示圆形进度、
// 百分比与提示文字。遮罩自身 clickable 无操作（吞掉点击 + 关闭涟漪），处理期间用户
// 无法误触下层。[title] 主提示（正在导出… / 正在倒放…），[subtitle] 副提示。
@Composable
private fun ProcessingOverlay(progress: Float, title: String, subtitle: String) {
    val pct = (progress.coerceIn(0f, 1f) * 100).toInt()
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(StudioColors.Surface)
                .padding(horizontal = 32.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.size(72.dp),
                    color = StudioColors.Accent,
                    trackColor = StudioColors.SurfaceVariant,
                    strokeWidth = 6.dp,
                )
                Text(
                    "$pct%",
                    color = StudioColors.OnSurface,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(title, color = StudioColors.OnSurface, fontSize = 15.sp,
                 fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, color = StudioColors.OnSurfaceMuted, fontSize = 12.sp)
        }
    }
}

// 倒放后台任务浮标 (剪映「N个任务进行中」/「倒放 X%」, ADR-0031): a small non-blocking
// pill over the preview showing a determinate spinner + progress and a ✕ to cancel.
// It never intercepts editing gestures elsewhere — only its own surface is clickable.
@Composable
private fun ReverseTaskPill(progress: Float, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val pct = (progress.coerceIn(0f, 1f) * 100).toInt()
    Row(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xE6000000))
            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.size(16.dp),
            color = StudioColors.Accent,
            trackColor = StudioColors.SurfaceVariant,
            strokeWidth = 2.dp,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            "倒放 $pct%",
            color = StudioColors.OnSurface,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = "取消倒放",
                tint = StudioColors.OnSurfaceMuted,
                modifier = Modifier.size(16.dp),
            )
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
        // 剪映: the bar follows the selection — a selected clip shows its own ops,
        // an empty selection shows the root add/project menu.
        val sel = state.selectedClip
        val tools = when {
            state.selectedEffect != null -> StudioTools.effectClipTools
            sel == null -> StudioTools.root
            sel.isText -> StudioTools.textClipTools
            else -> StudioTools.videoClipTools
        }
        for (tool in tools) {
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

/** 剪映-style panel header: tool title on the left, 完成 on the right. 完成 just
 *  closes the tool (SelectTool null); for TEXT the panel's DisposableEffect
 *  finalises the typing burst as it leaves composition. */
@Composable
private fun PanelHeader(label: String, onDone: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = StudioColors.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        Text(
            "完成",
            color = StudioColors.Accent,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onDone)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun BoxScope.ToolOverlay(
    state: StudioUiState,
    onIntent: (EditorIntent) -> Unit,
    onAddPipClick: () -> Unit,
) {
    val toolId = state.activeTool ?: return
    val label = StudioTools.all.firstOrNull { it.id == toolId }?.label ?: ""
    Column(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .background(StudioColors.Surface)
            // Swallow taps that land on the panel's empty areas so they don't fall
            // THROUGH to the bottom toolbar behind this floating panel (tapping in
            // e.g. the 特效 page must not hit the 转场 button underneath). The panel's
            // own controls still work — child buttons/sliders consume their events
            // first; this no-op only claims the leftover blank space. No ripple.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {}
            // Float the whole panel (incl. its text field) above the soft keyboard.
            // The window itself does NOT move/resize (adjustNothing + edge-to-edge),
            // so the canvas above stays put — the keyboard just overlays the bottom.
            .imePadding(),
    ) {
        PanelHeader(label) { onIntent(EditorIntent.SelectTool(null)) }
        when (toolId) {
            StudioTools.EDIT -> EditPanel(state, onIntent)
            StudioTools.TEXT -> TextPanel(state, onIntent)
            StudioTools.PIP -> PipPanel(onAddPipClick)
            StudioTools.SPEED -> SpeedPanel(state, onIntent)
            StudioTools.TRANSITION -> TransitionPanel(state, onIntent)
            StudioTools.EFFECT -> EffectCatalogPanel(state, onIntent, replacing = false)
            StudioTools.EFFECT_REPLACE -> EffectCatalogPanel(state, onIntent, replacing = true)
            StudioTools.EFFECT_ADJUST -> EffectAdjustPanel(state, onIntent)
            StudioTools.RATIO -> RatioPanel(state, onIntent)
        }
    }
}

@Composable
private fun EditPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        // 倒放 (剪映, avf ADR-0031): acts on a selected media clip (video / PiP), not
        // a still. Highlighted (Accent) + labelled 取消倒放 when the clip is already
        // reversed. Materialization runs in the BACKGROUND (non-blocking), so the
        // button stays enabled — a re-tap while one is still processing just toasts.
        val sel = state.selectedClip
        val canReverse = sel != null && !sel.isStill
        val reversed = sel?.reversed == true
        Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
            PanelAction(Icons.Filled.ContentCut, "分割") { onIntent(EditorIntent.SplitAtPlayhead) }
            PanelAction(Icons.Filled.AcUnit, "定格") { onIntent(EditorIntent.FreezeAtPlayhead) }
            PanelAction(
                Icons.Filled.FastRewind,
                if (reversed) "取消倒放" else "倒放",
                enabled = canReverse,
                active = reversed,
            ) { onIntent(EditorIntent.ReverseSelected) }
            PanelAction(Icons.Filled.Delete, "删除", enabled = state.selectedClipId != null) { onIntent(EditorIntent.DeleteSelected) }
            PanelAction(Icons.Filled.ContentCopy, "复制", enabled = state.selectedClipId != null) { onIntent(EditorIntent.DuplicateSelected) }
        }
    }
}

/** 画中画 (ADR-0006) panel: 「新增画中画」 launches the system media picker (video
 *  + image); the pick lands on an Overlay lane at the playhead, centered & scaled
 *  to 50%, auto-selected. Per-clip operations (分割/删除/复制 …) are NOT duplicated
 *  here — they all live under the 剪辑 tool, which acts on the selected clip
 *  regardless of which lane it's on. */
@Composable
private fun PipPanel(onAddPipClick: () -> Unit) {
    PanelContainer {
        Button(onClick = onAddPipClick) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("新增画中画")
        }
    }
}

// 剪映 文字面板的子页签：输入 | 动画。动画作用于当前正在编辑的文字 clip。
private const val TEXT_TAB_INPUT = 0
private const val TEXT_TAB_STYLE = 1
private const val TEXT_TAB_FANCY = 2
private const val TEXT_TAB_ANIM = 3

@Composable
private fun TextPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        // 剪映 输入即显示: bind the field to the ACTIVE session's clip (the selected
        // clip being edited, or a fresh draft) — not the selection — and stream every
        // keystroke to the live session so the picture updates as you type. Keying on
        // the session clip id means 「新建文本」 (which mints a new draft id) reliably
        // clears the field for the next clip. The old code keyed on the selection;
        // since a finished clip stays selected, re-entry EDITED it instead of adding
        // a new one — that was the "can't add a 2nd text clip" bug.
        val editingId = state.editingTextClipId
        // `text` lives at panel scope (not inside the 输入 branch) so it survives a
        // switch to the 动画 tab and back without losing the in-progress content.
        var text by remember(editingId) {
            mutableStateOf(editingId?.let { state.project.findClip(it) }?.text ?: "")
        }
        var tab by remember { mutableStateOf(TEXT_TAB_INPUT) }
        // Open a session the moment the panel appears so the text track is built
        // during the panel-open animation; the first keystroke is then a cheap
        // in-place SetText (ADR-0005) rather than a structural reconcile.
        LaunchedEffect(Unit) { onIntent(EditorIntent.TextSessionStart) }
        // Leaving the panel (完成 / tool switched) finalises the session so the
        // typing burst collapses into one undo entry.
        DisposableEffect(Unit) { onDispose { onIntent(EditorIntent.TextInputDone) } }

        TextTabBar(tab) { tab = it }
        Spacer(Modifier.height(12.dp))

        when (tab) {
            TEXT_TAB_STYLE -> TextStyleTab(state, onIntent)
            TEXT_TAB_FANCY -> TextFancyTab(state, onIntent)
            TEXT_TAB_ANIM -> TextAnimPicker(state, onIntent)
            else -> {
                // 剪映: a single compact input row above the keyboard so the panel
                // covers as little of the canvas as possible (it grows to a few
                // lines only when you actually type multiple lines). A floating
                // `label` reserves extra vertical space, so use a `placeholder`
                // instead and keep the field starting at one line.
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; onIntent(EditorIntent.TextInput(it)) },
                    placeholder = { Text("输入文字") },
                    modifier = Modifier.fillMaxWidth(),
                    // 多行:软键盘回车插入换行(singleLine=true 会把 IME 动作变成「完成」,
                    // 吞掉换行)。native Text Pass 支持 \n 换行(ADR-0037)。
                    singleLine = false,
                    minLines = 1,
                    maxLines = 4,
                )
            }
        }
    }
}

@Composable
private fun TextTabBar(selected: Int, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        TextTab("输入", selected == TEXT_TAB_INPUT) { onSelect(TEXT_TAB_INPUT) }
        TextTab("样式", selected == TEXT_TAB_STYLE) { onSelect(TEXT_TAB_STYLE) }
        TextTab("花字", selected == TEXT_TAB_FANCY) { onSelect(TEXT_TAB_FANCY) }
        TextTab("动画", selected == TEXT_TAB_ANIM) { onSelect(TEXT_TAB_ANIM) }
    }
}

@Composable
private fun TextTab(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (active) StudioColors.OnSurface else StudioColors.OnSurfaceMuted,
        fontSize = 15.sp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** A 剪映-style entrance-animation preset (CONTEXT "TextAnim"). [anim] is the
 *  resolved per-glyph animation; equal to TextAnim() for 无. */
private data class TextAnimItem(val label: String, val anim: TextAnim)

// The few presets the demo built (issue 0038), verbatim from the legacy
// EditorActivity 逐字动画 list — 无 / 打字机 / 弹入 / 上落, fixed parameters.
private val TEXT_ANIM_ITEMS: List<TextAnimItem> = listOf(
    TextAnimItem("无", TextAnim()),
    TextAnimItem("打字机", TextAnim.Presets.typewriter(staggerMs = 80)),
    TextAnimItem("弹入", TextAnim.Presets.popIn(staggerMs = 60, durMs = 280)),
    TextAnimItem("上落", TextAnim.Presets.dropDown(staggerMs = 70, durMs = 320)),
)

@Composable
private fun TextAnimPicker(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    // The clip the 动画 tab acts on: the live text session clip, else a selected
    // Text Clip. Its current textAnim drives which chip reads as selected
    // (structural equality against each preset's resolved TextAnim).
    val clip = state.editingTextClipId?.let { state.project.findClip(it) }
        ?: state.selectedClip?.takeIf { it.isText }
    val current = clip?.textAnim ?: TextAnim()
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (item in TEXT_ANIM_ITEMS) {
            TextAnimChip(
                label = item.label,
                selected = current == item.anim,
                onClick = { onIntent(EditorIntent.SetTextAnimSelected(item.anim)) },
            )
        }
    }
}

@Composable
private fun TextAnimChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(width = 76.dp, height = 56.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) StudioColors.Accent.copy(alpha = 0.18f) else StudioColors.SurfaceVariant)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) StudioColors.Accent else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) StudioColors.OnSurface else StudioColors.OnSurfaceMuted,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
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

// 剪映-style Chinese labels for the native Transition Definition catalogue
// (NativeEditor.availableTransitions()). Unmapped names fall back to their id.
private val TRANSITION_LABELS = linkedMapOf(
    "dissolve" to "叠化",
    "fade" to "闪黑",
    "wipe-left" to "左擦",
    "wipe-right" to "右擦",
    "wipe-up" to "上擦",
    "wipe-down" to "下擦",
    "crosswarp" to "交叉扭曲",
    "directional-warp" to "方向扭曲",
    "wind" to "风声",
    "ripple" to "波纹",
    "crosshatch" to "网格",
)

private fun transitionLabel(name: String): String = TRANSITION_LABELS[name] ?: name

/**
 * 转场 panel (剪映-style): edits the Transition on the selected Transition Boundary.
 * A grid of the native catalogue (「无」 removes it) + a window-length slider +
 * 「应用到全部」. Each discrete choice is one undo + a warm reconcile; the slider
 * re-applies the current Transition with the new length on release.
 */
@Composable
private fun TransitionPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        if (state.selectedBoundaryId == null) {
            Text(
                "点击主轨两个片段之间的转场按钮来添加转场",
                color = StudioColors.OnSurfaceMuted, fontSize = 13.sp,
            )
            return@PanelContainer
        }
        val applied = state.selectedBoundaryTransition
        val currentName = applied?.name
        var durationUs by remember(state.selectedBoundaryId) {
            mutableStateOf(applied?.durationUs ?: TransitionMath.DEFAULT_US)
        }
        val names = remember { NativeEditor.availableTransitions().toList() }
        // 「无」 (null) first, then the whole catalogue.
        val options: List<String?> = listOf(null) + names
        options.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { name ->
                    TransitionOption(
                        label = name?.let { transitionLabel(it) } ?: "无",
                        selected = name == currentName,
                        modifier = Modifier.weight(1f),
                    ) { onIntent(EditorIntent.SetTransitionSelected(name, durationUs)) }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "时长 ${"%.1f".format(durationUs / 1_000_000f)}s",
            color = StudioColors.OnSurface, fontSize = 14.sp,
        )
        androidx.compose.material3.Slider(
            value = (durationUs / 1_000_000f).coerceIn(0.1f, 3f),
            // 剪映 转场时长: drag streams a native hot-path update (跟手, 不播); release
            // folds one undo + plays the window once. No-op while 无 is selected.
            onValueChange = {
                durationUs = (it * 1_000_000f).toLong()
                if (currentName != null) onIntent(EditorIntent.SetTransitionDurationLive(durationUs))
            },
            valueRange = 0.1f..3f,
            onValueChangeFinished = {
                if (currentName != null) onIntent(EditorIntent.SetTransitionDurationCommit(durationUs))
            },
        )
        Button(
            onClick = { currentName?.let { onIntent(EditorIntent.ApplyTransitionToAll(it, durationUs)) } },
            enabled = currentName != null,
        ) { Text("应用到全部") }
    }
}

@Composable
private fun TransitionOption(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) StudioColors.Accent.copy(alpha = 0.22f) else StudioColors.SurfaceVariant)
            .border(
                width = if (selected) 1.5.dp else 0.dp,
                color = if (selected) StudioColors.Accent else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) StudioColors.Accent else StudioColors.OnSurface,
            fontSize = 12.sp,
        )
    }
}

/**
 * 特效目录 (剪映 画面特效, avf ADR-0046 / demo ADR-0009). A source-less Effect
 * Segment is placed on the Effect Lane from here — NOT a per-clip property.
 *  - [replacing] == false (root 特效 tool): tapping a tile DROPS a 3s segment at
 *    the playhead, selects it, and closes this catalogue.
 *  - [replacing] == true (selected segment → 替换): tapping a tile swaps the
 *    selected segment's effect in place (强度 resets to the new effect's default).
 */
@Composable
private fun EffectCatalogPanel(
    state: StudioUiState,
    onIntent: (EditorIntent) -> Unit,
    replacing: Boolean,
) {
    PanelContainer {
        val currentName = if (replacing) state.selectedEffect?.effectName else null
        EffectCatalog.all.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { def ->
                    TransitionOption(
                        label = def.label,
                        selected = def.name == currentName,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (replacing) {
                            onIntent(EditorIntent.SetEffectSelected(def.name))
                        } else {
                            onIntent(EditorIntent.AddEffectAtPlayhead(def.name))
                        }
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(8.dp))
        }
        if (!replacing) {
            Spacer(Modifier.height(4.dp))
            Text(
                "点一个特效，会在播放头处添加一个 3 秒特效段",
                color = StudioColors.OnSurfaceMuted, fontSize = 13.sp,
            )
        }
    }
}

/**
 * 特效调节 (剪映 特效→调节). Shown for a SELECTED Effect Segment: a 强度 slider
 * (live via the engine's hot setter, one undo folded on release, avf ADR-0046)
 * plus 删除/复制 — mirroring the 剪辑 panel's per-clip ops. Effects with no
 * adjustable primary param (反色) show just the ops.
 */
@Composable
private fun EffectAdjustPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    val selected = state.selectedEffect ?: return
    PanelContainer {
        val primary = EffectCatalog.def(selected.effectName)?.primary
        if (primary != null) {
            var intensity by remember(state.selectedEffectId, selected.effectName) {
                mutableStateOf(selected.intensity)
            }
            Text(
                "强度 ${(intensity * 100).toInt()}%",
                color = StudioColors.OnSurface, fontSize = 14.sp,
            )
            androidx.compose.material3.Slider(
                value = intensity.coerceIn(0f, 1f),
                onValueChange = {
                    intensity = it
                    onIntent(EditorIntent.SetEffectIntensityLive(it))
                },
                valueRange = 0f..1f,
                onValueChangeFinished = {
                    onIntent(EditorIntent.SetEffectIntensityCommit(intensity))
                },
            )
        } else {
            Text(
                "「${EffectCatalog.label(selected.effectName)}」没有可调强度",
                color = StudioColors.OnSurfaceMuted, fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        // Clip-parity ops (分割/复制/删除), reusing PanelAction exactly like the
        // 剪辑 (EditPanel) tool — demo ADR-0009 "clip 式块基本操作要高复用".
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            PanelAction(Icons.Filled.ContentCut, "分割") { onIntent(EditorIntent.SplitSelectedEffect) }
            PanelAction(Icons.Filled.ContentCopy, "复制") { onIntent(EditorIntent.DuplicateSelectedEffect) }
            PanelAction(Icons.Filled.Delete, "删除") { onIntent(EditorIntent.DeleteSelectedEffect) }
        }
    }
}

/**
 * 比例 (画布比例, CONTEXT "Canvas Ratio"). A grid of the 剪映 ratio presets; tapping
 * one reshapes the Project Resolution (longer edge = 1280, even dims) via a HOT
 * canvas swap — clips keep their normalized Layout and the preview re-letterboxes
 * within the same pane, so the timeline below never reflows. 原始 derives from the
 * main track's first clip's source aspect (falls back to the current size when its
 * dims aren't known yet). The active chip is the preset matching the current dims.
 */
@Composable
private fun RatioPanel(state: StudioUiState, onIntent: (EditorIntent) -> Unit) {
    PanelContainer {
        val curW = state.project.projectWidth
        val curH = state.project.projectHeight
        val original = CanvasRatio.originalSize(state.project)
        CanvasRatio.presets.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { ratio ->
                    val selected = if (ratio == CanvasRatio.ORIGINAL) {
                        original != null && original == (curW to curH)
                    } else {
                        CanvasRatio.sizeOf(ratio) == (curW to curH)
                    }
                    TransitionOption(
                        label = ratio.label,
                        selected = selected,
                        modifier = Modifier.weight(1f),
                    ) {
                        val (w, h) = CanvasRatio.resolve(ratio, state.project, curW, curH)
                        onIntent(EditorIntent.SetCanvasRatio(w, h))
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(8.dp))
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
    active: Boolean = false,
    onClick: () -> Unit,
) {
    // [active] marks an ON toggle (e.g. 倒放 already applied) — tint Accent, matching
    // how the bottom bar / ◆ keyframe button signal an engaged state.
    val tint = when {
        !enabled -> iconTint(false)
        active -> StudioColors.Accent
        else -> StudioColors.OnSurface
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickableTool(enabled, onClick),
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = tint, fontSize = 12.sp)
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
