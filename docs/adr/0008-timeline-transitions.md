# ADR-0008: 时间线转场（主轨边界转场接入）

Status: Proposed
Date: 2026-07-03

对接 avf ADR-0029（边界转场：跨边界、无 ripple、冻结帧填充）/ ADR-0030（转场着色器
底座）。引擎侧转场能力早已 landed；本决策把它接进 Studio 的编辑模型 / reconcile /
时间线 UI（剪映「转场」）。

## Context

引擎侧一切就绪：`Editor::add_transition(track_id, after_clip_index, TransitionInstance,
duration)` + `available_transitions()`（`AVF/include/avf/api/editor.h`），合法性校验在
`AVF/src/core/timeline_validate.cc::validate_timeline_transitions`。内建目录 11 个
（`android_gl_video_sink.cc::builtin_transitions`）：`dissolve / fade / wipe-{right,
left,up,down} / crosswarp / directional-warp / wind / ripple / crosshatch`。

JNI/Kotlin 也已暴露：`NativeEditor.addTransition(trackId, afterClipIndex, name,
durationMs)` 与静态 `NativeEditor.availableTransitions()`。注意 JNI 只收
`name + durationMs`——**不带 params**，故转场参数（如 wind 的 `u_size`）v1 天然出界，
一律用定义默认值。

Studio 侧此前「转场」只是 placeholder，编辑模型 / reconcile 都没有转场概念。

## Decision

**v1 只作用于主视频轨相邻 clip 边界。** 主轨 gapless、恒相邻，天然满足 native 的
「两 clip 必须 abut」约束；overlay/画中画轨自由摆放、不一定相邻，留待后续。

**转场按出场 clip id 定位边界。** 模型层新增值类型
`ClipTransition(afterClipId, name, durationUs)`，挂在 `EditTrack.transitions`。用出场
clip 的 id（而非位置索引）定位边界，跨 trim/reorder 稳定；引擎在 add 时把 id 解析成
native 的 `after_clip_index`。

**时长合法性由纯 core 保证，reconcile 永不失败。** `TransitionMath.reconcile(clips,
transitions)` 镜像 `validate_timeline_transitions`：丢弃出场/入场 clip 缺失或非相邻的
转场；对存活项 clamp——`D ≤ 2·min(len A, len B)`，再左→右保证「共享 clip 的两个半窗
之和 ≤ 该 clip 时长」（贪心缩右侧），低于 `MIN_US` 则塌成硬切。host 可测（对标
`ClipTrimMath`），platform 层只做薄适配。

**编辑指令与结构收敛。** `ProjectEdit.AddTransition / RemoveTransition` 走既有
`commit()`（undo + 暖 reconcile）。所有改动时序/结构的 `apply{Trim,Split,Delete,Move,
SetSpeed,Freeze}` 统一在 `repackedVideo` 里对新 clip 集重算 transitions（丢孤儿 + 重
clamp）。

**交互（剪映式）。** 时间线主轨每个内部边界中点画一枚转场按钮（有转场=实心蝶结，
空=淡「+」，选中=蓝环）；点按 → `SelectBoundary` 打开「转场」面板（native 全量目录 +
中文名 + 「无」移除 + 时长滑杆 + 应用到全部），选中即热应用。

## Consequences

- `TimelineEngine.addAll` 每轨加完 clips 后按 `track.transitions` 重放 `addTransition`
  （µs→ms）；`clearClips()` 已连转场一起清，暖 reconcile 每次重放。
- **引擎 1 处修正（`editor.cc`）。** 暖 reconcile 的 decoder-reuse **in-place 快路径**只
  re-parameterise clip，**从不 `set_transitions`**；而转场增删不动 clip 集，会命中 in-place
  → 新转场永不出现、删除永不生效（首版就是这个 bug：日志里只有
  `reconcile: in-place reused decoders`，全程无 `set_transitions`）。修法：`setup_compositor`
  快照 `live_transitions_`，`reconcile()` 用 `transitions_unchanged()` 比对 desired，有差异
  就跳过 in-place、落到 **warm rebuild**（重建 Compositor 应用新转场，保留 preview
  graph/EGL/surface，无黑屏闪烁）。转场校验在 `build_timeline_inputs` 已先行，非法直接回退。
- `StudioUiState` 增 `selectedBoundaryId`（与 `selectedClipId` 互斥）+ 派生
  `selectedBoundaryTransition`。
- host 单测覆盖 clamp / 孤儿丢弃 / 结构收敛（`TransitionMathTest` + `ProjectEditTest`）。

## 转场时长热路径（剪映 跟手，latency-and-hot-update 规则）

时长滑杆按「实时拖动铁律」做成 **live(无 undo 热推) + commit(一个 undo)**，对标
`SetTextStyleLive/Commit` + `setClipTransform`：

- **合成器逐帧读 `transitions`**（`compositor.cc::synthesise_plan`）算混合进度，改时长
  不动 clip、不动边界冻结帧，故可就地热更新。新增 `Compositor::set_transition_duration`
  （worker 线程改 `transitions[i].duration`）+ `Editor::set_transition_duration`（host 更新
  authored + `live_transitions_` 快照，入队 `tl_pending_tx_dur`，worker 在 loop 顶 drain 后
  套到合成器 + 重合成）——**零 reconcile、零 rebuild、零 re-prewarm**。
- JNI `nativeSetTransitionDuration` → `NativeEditor.setTransitionDuration` →
  `TimelineEngine.setTransitionDuration`。
- ViewModel `SetTransitionDurationLive`（拖动：`setProject` 无 undo + 推热 setter，拿不到
  则 `scheduleLiveReconcile` 兜底）/ `SetTransitionDurationCommit`（松手：折叠一个 undo
  base→final + `previewTransition` 播一遍，对齐剪映"拖完松手才播"）。
- `live_transitions_` 同步更新后与 authored 一致，故后续无关 reconcile 仍走 in-place 快
  路径、不误触 warm rebuild。

## v1 限制（记录在案）

- **拆分/定格丢弃该 clip 右边界的转场。** 被拆 clip 的左半保留原 id，转场若保留会误落到
  新的内部切口；v1 选择直接丢弃而非改键（用户在目标边界重新添加），见
  `applySplit` / `applyFreeze` 的 `prunedTx`。
- **转场参数不可调**（JNI 只传 name+duration）；均用定义默认值。
- **仅主视频轨**；画中画/overlay 边界转场后续再做。
