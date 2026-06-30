# ADR-0006: 画中画（Overlay 叠加媒体轨）

Status: Proposed
Date: 2026-06-30

延续 ADR-0005（增量轨集 Reconcile）与 avf ADR-0008（多轨合成，声明序=z）/
ADR-0040（图片 clip）。本决策把"叠加层"从只有**文字**扩展到**视频/图片**（剪映「画中画」）。

## Context

当前所有导入的视频/图片都经 `ProjectEdit.Import` 追加进**主视频轨**并紧排
（`applyImport` / `packGapless`）。host 模型只有 `TrackKind { Video, Text }`：主视频轨
（`track-0`）gapless，文字轨自由摆放、按重叠自动叠轨、可跨轨拖、上限 `MAX_TEXT_LANES=5`。
所有"叠加层"行为都**绑死在 `TrackKind.Text`**。

剪映「画中画」= 主轨**之上**的叠加视频/图片：可在画布上缩放/定位/旋转，在时间线上跨**叠加
轨**自由摆放、可叠多层。引擎侧能力其实已齐备：

- `editor.cc:60` —「声明顺序 = z 序（底→顶）」，未声明 id 在 `prepare()` 时自动作为 Video
  轨追加到顶层；`add_clip` 对任意 `track_id` 的视频/图片 clip 都是一等支持。
- 增量 reconcile 的加轨判定（`reconcile_plan_keeps_all_current`）是**通用 per-track** 逻辑，
  不限文字轨——增量加一条画中画视频轨同样走暖路径（ADR-0005）。

所以画中画在**引擎侧零改动**：就是"再声明一条视频角色轨，放视频/图片 clip"，z 序由 host
控制声明顺序即可。改动集中在 host（Kotlin）：模型 / reducer / engine 排序 / UI / 常量。

一个待修的潜在 bug：`applyMoveToTrack` 给任何**非文字** clip 新建 lane 时 kind 取
`TrackKind.Video`，那样会被 `repackedVideo` 紧排——对叠加媒体是错的。

## Decision

1. **新增 `TrackKind.Overlay`。** 把"叠加轨"行为（自由摆放、按重叠叠轨、跨轨拖拽、lane 上限）
   从只认 `Text` **泛化到 `{Text, Overlay}`**；只有主视频轨（`track-0`）保持 gapless。

2. **z 序 = 声明顺序：主视频 → Overlay 媒体 → 文字。** `TimelineEngine.addAll` 的排序 key
   改为 主视频(0) < Overlay(1) < Text(2)。`MoveToTrack` 新建 lane 的 kind 由 clip 类型推断
   （媒体 → `Overlay`，文字 → `Text`），修掉上面的紧排 bug。

3. **入口与通道（对齐剪映）。** 底部新增一级工具「画中画」→ 面板「新增画中画」→ 复用现有系统
   素材选择器（视频+图片）→ 新增 `EditorIntent.ImportOverlay` + 纯 reducer op
   `ProjectEdit.AddOverlay(clip)`：落点 = **当前播放头**，与已有 Overlay 轨时间重叠则叠到新
   Overlay 轨（镜像 `applyAddText`），与主轨 `Import`（追加紧排）分开。

4. **默认布局：居中缩 50%。** `dst` 保持全画布 `(0,0,1,1)` 让源 aspect-fit，再用 Layout
   transform `scale=0.5, translate=0, rotation=0` 居中缩小（ADR-0034 model matrix，与画布
   直接操作 ADR-0003 同路径）；新建后**自动选中**以便立即在画布上调整。

5. **时间线呈现：缩略图媒体条。** 画中画轨画成带缩略图的媒体条（复用 `ThumbnailProvider`，
   类似主轨但略矮），与文字轨同处主轨下方的**可滚动叠加区**，共享垂直滚动与跨轨拖拽。时间线
   **总高固定**，画布不被压缩（守住既有 UX 约束）。

6. **上限与分类。** `MAX_OVERLAY_LANES = 3`，对齐视频画中画的解码器预算（主轨 + 3 画中画 ≈ 4
   视频轨 ≈ 12 个 MediaCodec，ADR-0008 的 ~3×轨）。Overlay 与 Text **各自独立计数、互不混拖**
   （媒体 clip 只在 Overlay 轨间换轨，文字只在 Text 轨间）。**图片画中画走 Image Pass、不占
   解码器**，不受此预算限制。

7. **音频：默认混入。** 画中画视频音频默认随 clip `gain` 与主轨一起混（Mixer 混所有音频轨）；
   MVP 不做独立静音/音量 UI（后续可加）。图片画中画无音频。

8. **编辑能力：复用现有选中 clip 全集。** 画布拖/缩/转（ADR-0003）、不透明度、关键帧、分割、
   复制、删除、变速、裁剪全部复用。蒙版 / 混合模式留作后续，不在本次范围。

9. **空 Overlay 轨清理。** `applyDelete` / `applyMoveToTrack` 现仅清理移空的 **Text** 轨，
   需扩展为清理移空的 `{Text, Overlay}` 轨；主视频轨永存。

10. **扩展 ADR-0005 §6 的跨轨拖拽范围。** 跨轨长按拖拽此前仅对文字/静态 clip 开放；现对
    **Overlay 媒体 clip** 一并开放。视频画中画跨轨时按 ADR-0005 §2 重开"被移动的那一个"解码器，
    其余轨不动。

## Considered Options

- **轨道模型**：(A) 新增 `TrackKind.Overlay`【选定】；(B) 复用 `Video` kind、用 id 区分主轨
  （需把 reducer 从 kind 改为 id 判定，重载 Video 语义）；(C) 直接放到 Text 轨（媒体/文字混为
  一谈）。选 A：与现有 Text 叠加路径对称、语义清晰、reducer 泛化代价小。
- **Overlay 上限**：3【选定】/ 5 / 6。选 3：在"对齐剪映多层"与"设备硬件解码器预算"间取平衡；
  图片画中画不占预算，纯图叠加不受 3 的影响是后续可放宽点。

## Consequences

- 解码器预算受控（≤ ~4 视频轨）；纯图片画中画不受 3 的限制（未来可对"无视频轨"放宽上限）。
- `applyMoveToTrack` 新建 lane 的 kind bug 被修正（媒体落 Overlay 而非被紧排的 Video）。
- 叠加区可见轨变少（媒体条比文字行高），靠既有垂直滚动消化；时间线总高仍固定，画布不变。
- 移动**当前在屏的活动**视频画中画 clip 跨轨（活动 source 消失）仍按 ADR-0002 兜底回退整图
  重建；无缝跨 pump 转移仍是已记录的后续优化点（ADR-0005 §2）。
- 引擎/JNI 零改动：复用 `addClip` / `addImageClip` 的 `trackId`、`scale/translate/rotation`
  与 reconcile 增量加轨。
