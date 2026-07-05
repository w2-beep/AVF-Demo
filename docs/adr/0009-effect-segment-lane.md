# 特效段：独立 Effect Lane，不复用 EditClip，热参数 setter 驱动强度

## Context

剪映的“特效”是一个独立的、类似片段的时间线块（在主轨下方的特效轨上，可拖可裁），
作用于整帧画面，而不是选中片段的属性。demo 之前把 `EFFECT` 挂在 `videoClipTools`
（片段级）上并留成占位面板，这与剪映的模型冲突。引擎侧的 Effect Segment（稳定 id、
u_time、global 叠加、热参数 setter）由 avf ADR-0046 承载；本 ADR 只记宿主侧的建模取舍。

## Decision

- **独立 `EffectSegment` 模型**，不复用 `EditClip`，也不塞进 `EditProject.tracks`：特效段是
  `EditProject.effectSegments: List<EffectSegment>`，一个段 `{id, effectName, startUs, durationUs,
  intensity, laneIndex}`，没有 source/trim/speed/keyframe。复用 overlay 轨的拖动/裁剪**交互**，但用
  自己的扁平列表模型——因为 `EditClip` 是带 source 的，塞特效会带一堆死字段（正是 avf ADR-0010
  拒绝的“source 可选的 clip”）。轨道（Effect Lane）只是渲染/布局概念，由 `laneIndex` 表达。
- **入口是根级工具**：把 `EFFECT` 从 `videoClipTools` 移除，保留在 `root`。未选中时点
  “特效”→ 目录网格（仿 `TransitionPanel`）→ 在播放头落一个默认 **3s** 的 global 特效段，
  **落段即选中并关闭目录**（`activeTool = null`），和新加一个 Clip 后的行为一致。
- **选中特效段 = 选中一个 Clip 的交互镜像**（这是本 ADR 的核心 UX 取舍，纠正早期“选中即
  弹目录+滑块合一面板”的错误）：
  - **时间线**：特效段画出**白色选择框 + 两个 trim 手柄**（复用 Clip 的选择框/手柄 Compose
    叠层，但用特效自己的裁剪数学：无 source，仅 clamp `start ≥ 0` 与最小时长）。裁剪跟手用
    纯 Compose 本地位移，松手提交**一个** `TrimSelectedEffect`（离散暖 reconcile）。
  - **底部栏**：选中特效段时 `BottomToolbar` 切到 `effectClipTools`（**调节** / **替换**），
    与“选中 Clip 切到 `videoClipTools`”同构；不再把目录网格塞进选中态。
  - **调节面板**：**强度滑块** + 删除。强度走 avf 热 setter（拖动实时无 undo、松手折一个
    undo base→final，仿 `SetTextStyleLive/Commit`，遵守 `latency-and-hot-update`）；无可调参数
    的特效（反色）只显示删除。**替换面板**：目录网格，点一个 = `SetEffectSelected` 就地换特效。
  - 选中特效段与选中 Clip / Transition Boundary **互斥**。
- **多轨叠加（剪映 特效轨，2026-07 扩展，取代早期“单一 global 特效轨”）**：特效段带
  `laneIndex`（0 = 最上面那条特效轨），同一时间重叠的特效落在**不同轨**上并同时生效。
  - **落段自动叠轨**：新增特效时 reducer 落在播放头处**最低的“空闲”轨**（该时间段不与已有段
    重叠的那条），全占了就新建一条，上限 `MAX_EFFECT_LANES = 5`——新特效永不盖住播放头处已有的。
  - **长按跨轨移动**：选中段在时间线上纵向拖动即改 `laneIndex`（复用 clip 的 live+commit 手势），
    一次拖动最多新建一条轨；拖空的轨会被 **repack** 收拢（剪映删空轨）。
  - **叠加顺序 = 轨顺序**：引擎 shader 链按 `laneIndex` **降序**发段——**最上面的轨（0）最后应用、盖在
    最上层**（`TimelineEngine` emit `sortedByDescending { laneIndex }`；同轨内保持插入序）。因为
    blur→灰度 与 灰度→blur 结果不同，顺序有意义，拖轨即改叠加顺序。作用域仍固定 global。

## Consequences

- 特效段是 `EditProject.effectSegments` 扁平列表（**不**进 `tracks`），`laneIndex` 决定它落在哪条
  特效轨；`reconcile` 通过 `addEffectSpan(id, …)` 按 id 增删/reparam 特效段（不 Rebuild）。
- 特效段的落段/拖动/裁剪是纯宿主数学（起点、时长、边界 clamp），放进 host 可测的
  `ProjectEdit`，用 JVM 单测覆盖（对标 `TransitionMathTest`/`ProjectEditTest`）。
- 强度是唯一走**纯热路径**（`set_effect_span_param`，零 reconcile）的字段；换特效/删除/拖裁是
  离散动作，各折一个 undo + 一次 reconcile。
- **拖裁松手不闪（避免主轨缩略图闪一下）**：特效段的增/删/移/裁「不改 clip 集合」，所以 avf
  `Editor::reconcile` 里**不**再用 `effect_spans_unchanged()` 去否决 in-place 快路径；改为在
  in-place 路径里 `Compositor::set_effect_spans(...)` 就地重推特效段（保活 Compositor）。这样就
  **不会**新建 Compositor 从而重置 Filmstrip（那正是缩略图闪的根因），行为对齐 clip 裁剪。见
  avf ADR-0046 + `avf/.cursor/rules/latency-and-hot-update`。
- **拖裁跟手（填充与白框一起动）**：`Timeline` 绘制选中特效段的紫色块时读 live 位移量
  （`fxTrimLeftPx`/`fxTrimRightPx`）算 left/width，与白框同一份几何——填充实时跟手，不再「框动
  内容不动、松手才跳」。
- **落段即显示（帧对齐激活）**：特效段在播放头落段后必须**当前帧就出效果**，不能「往前移一点
  播放头才有」。根因是引擎 `synthesise_render_plan` 的 span 激活用裸 `start`，而提交后的暂停落点会
  把播放头 floor 到合成帧网格，落在 span 起点之前 → 该帧 span 不激活。修法：span 激活对 `start`
  做与 clip 相同的**帧对齐 floor**（avf `active_span_index`/`active_span_indices` 传入 `frame_dur_ns`，
  对标 `active_clip_index` 的 ADR-0016 帧量化），单测 `FrameSnapActivatesGlobalSpanDroppedMidFrame`。

## 待办：clip 式块的「基本操作」要补齐且高复用（本 ADR 记录，后续实现）

**原则**：时间线上所有「类 clip 的块」（特效段、文字块、以及未来的贴纸等）都应具备与视频 clip
**同一套基本操作**——**复制 / 分割 / 删除 / 长按跨轨移动 / 拖裁**——且**尽最大程度复用**已有逻辑，
不要为每种块各写一套。

- 复用点（现有）：拖动/裁剪**交互**层（`Timeline` 的选择框 + 手柄 + 手势）、`ProjectEdit` 的纯宿主
  数学、`commit`/undo/reconcile 管线、就地热更新与帧对齐激活。
- 特效段现状：已有 **选中框+手柄 / 拖裁 / 删除 / 换特效 / 强度 / 复制 / 分割 / 拖动移动**。
  - **复制**（`ProjectEdit.DuplicateEffect`）：紧贴原段之后落一份同特效/强度/时长的副本（特效允许重叠，
    必落）；复制后选中副本（对齐剪映）。
  - **分割**（`ProjectEdit.SplitEffect`，播放头处）：切点必须严格在段内且两半都 ≥ `EFFECT_MIN_US`，
    否则 no-op 不入 undo（复用 clip 分割的最小长度守卫）。分割保持列表位置=叠加 z 序。
  - **拖动移动**（`EditorIntent.MoveSelectedEffect`）：选中态在段体上拖动整段沿轨移动；`Timeline`
    用 `fxMovePx` 折进 live `left`，让选择框/手柄/紫色填充一起跟手，松手折一个 undo（复用 clip 的
    live+commit 手势范式）。手柄区在段体 Box 之后合成 → 抓边裁剪、抓中间移动。
  - **长按跨轨移动**（已实现，见上「多轨叠加」）：`MoveSelectedEffect(toStartUs, toLane)` 一次提交
    起点+轨道；`Timeline` 用 `fxMovePx`(X)/`fxMoveY`(Y) 折进 live left/top，选择框/手柄/填充横竖都跟手，
    松手按最近轨 round 出 `toLane`。reducer `MoveEffect` clamp 轨道并 repack 空轨。
- 复制/分割/移动均走 `commit → reconcile` 的**就地路径**（已拆掉 `effect_spans_unchanged` 门禁），
  不触发暖 rebuild，主轨缩略图不闪。
- 落地方式：把「块通用操作」做成与块类型无关的接口（选中态 → 通用 op 集：copy/split/delete/move），
  各块只提供自己的数学与渲染适配，op 分发共享。

## 铁律：所有「类 clip 的块」长按行为必须统一（震动 → 移动）

**要求**：时间线上任何类 clip 的块（视频 clip / 画中画 / 文字 / **特效段** / 未来贴纸）长按后行为**必须一致**：
1. **长按到 timeout → 触发一次 `HapticFeedbackType.LongPress` 震动**（剪映那种「pop」抓起手感）；
2. 随后整块跟手，可**沿轨 + 跨轨**移动；松手折一个 undo。
3. **早于 timeout 的拖动 = scrub**（不移动块），使块不阻塞刮擦——与主 Canvas 手势仲裁器一致。

- 视频/画中画/文字走的是 `Timeline` 唯一的 Canvas 手势仲裁器（`awaitEachGesture` + `longPressTimeoutMillis`
  + `haptic.performHapticFeedback(LongPress)` → 进入 move）。
- **特效段**（2026-07 修）：段体拖动从 `detectDragGestures`（立即拖、无震动）改为
  `detectDragGesturesAfterLongPress`，`onDragStart` 里打一次 `LongPress` 震动 → 长按才移动；快拖不消费、
  落到 Canvas 当 scrub。这样特效段的长按手感与其它 clip 统一。
- **后续应做**（高复用目标）：特效段/文字段的整块移动最终应**并入同一个 Canvas 手势仲裁器**（而不是各挂一个
  overlay 的 `detectDragGesturesAfterLongPress`），让 hit-test → 长按 → 震动 → 跨轨 → auto-scroll 全走一份代码。
