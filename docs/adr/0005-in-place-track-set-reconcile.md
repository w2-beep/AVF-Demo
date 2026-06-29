# ADR-0005: 增量轨集 Reconcile（加轨 / 跨轨移动 / 移空删轨 走 in-place）

Status: Accepted
Date: 2026-06-29

延续 ADR-0002（热时间线 Reconcile）。ADR-0002 把 **track add/remove/restack** 明确划给
Option A（warm rebuild）作为当前限制；本决策把它们纳入 Option B（in-place 解码器复用）。

## Context

剪映里文字/贴纸等**叠加 clip** 可长按拖到任意 lane、新建 lane、时间任意重叠，是高频
操作。当前一旦**轨道数变化**（新建文字轨、把某轨移空），三道闸门
（`Editor::inplace_eligible`、`Compositor::reconcile`、`Mixer::reconcile` 各自的
`track count changed`）就让 reconcile 回退到 Option A——**整图重建**：`start_timeline`
里 `start_workers` 阻塞等 `tl_comp->open()` 把**现成的视频轨也重新 avformat 打开 + 解首帧**。

实测：在已有一条 1080p 视频轨的工程里加一条**空文字轨**，`reconcileMs=237`，其中：

- 文字轨本身 `fill sweep done in 0ms`（无解码器，免费）；
- `font_parse=0.0ms`（已预热）、单字 `layout+msdf≈11ms`；
- 237ms 的大头是**被连累重开的视频轨**（avformat + 解码器 + seek 解首帧 + pump 预热）。

而对比：往**已存在**轨道里加/移 clip 今天就已走 in-place（`Compositor::reconcile` 是
**按轨道独立** diff 的：源轨看到 delete、目标轨看到 additive open，各自都是合法形状）。
所以唯一逼出全重建的，就是"轨道数变了"这一粗闸门。

关键认知：clip 的解码器活在**它所属轨道的 pump**（每轨一个解码线程）。跨轨移动在数据
模型上只是改 `track_id`，但运行时意味着解码器要在 pump 间转移。

## Decision

把 Option B 的资格门从"轨集必须完全相同"放宽为"**逐轨独立合法 + 加轨纯 additive +
删轨必须已空**"，让加轨 / 跨轨移动 / 移空删轨都走 in-place：

1. **闸门改逐轨判定（不再要求轨数相等）。** 对 `current ∪ desired` 的每条轨：保留的
   轨仍要满足 additive-only 或 reparam/delete-only（沿用
   `reconcile_plan_keeps_all_current` / `reconcile_plan_is_reparam_or_delete`）；
   **新增轨**天然 additive-only；**消失轨**必须在 desired 中为空（被移空/删空）。

2. **解码器成本按 clip 类型分层。** 文字/图片/Freeze 等**无解码器的 still clip** 跨轨/
   加轨 = 纯重挂（移动 `TrackClip` + 重建 `PlacedClipMap`），**0 次重开**、≈0ms。
   **视频/音频** clip 跨到新轨/已有轨，最多**重开被移动的那一个**解码器（源轨当它消失而
   close、目标轨当它新增而 open），**其余轨道一概不动**。**跨 pump 无缝转移**（连那一次
   重开都省掉、按 Clip Identity 把打开的 source 从 A pump 交给 B pump）留作后续优化。

3. **Compositor / Mixer 支持轨增删。** 把"建一条 PerTrack（VideoTrack/AudioTrack +
   set_clips + 共享 EGL + open + 起 pump）"抽成 helper，`open()` 与 `reconcile()` 共用；
   reconcile 里对 desired 新出现的 track_id 建+开新轨、对 desired 中已空的现存轨关+删。
   Mixer 同步镜像，保持 ADR-0002 的 `reconciled frame == rebuilt frame` 不变量。

4. **移空的非主轨即删，主视频轨永存。** 跨轨/删除把某条**非主轨**移空 → in-place 删除该轨
   （lane 消失，与 host `applyDelete` 行为一致）。主视频轨永不删（G1 黑场基底）。整条
   时间线变空仍走既有 G1 / Option A，不从增量路径走到 0 轨。

5. **线程模型不变。** 所有 pump/puller 的建/删/转移仍只在 timeline worker 线程发生
   （ADR-0002 D1），不重新引入被结构性消除的 SIGSEGV 并发类。

6. **host 侧 `MoveToTrack` + 长按拖拽。** 新增纯 reducer op
   `MoveToTrack(clipId, targetTrackId, toTimelineUs)`：从原轨摘除 → 目标轨存在则加入、
   不存在则按 clip 类型新建 `EditTrack` 追加（沿用现有 z 序）→ 原轨移空且非主轨则删。
   **新建 lane 由手势层先 mint 具体 `text-N` id 再发 op**，reducer 只认具体 id。
   **v1 长按拖拽仅对文字/叠加(still) clip 开放**（纵向选 lane、横向定时间、拖到最下方=
   新 lane）；主视频轨保持 gapless、不作叠加 clip 落点；视频不做跨轨拖拽（引擎能力 ≥ UI
   暴露）。**同一 lane 时间重叠 → 拒绝弹回**（单轨一时刻只渲染一个 clip）。

## Considered Options

- **A 全做无缝（含视频跨 pump 转移）**：连视频跨轨那一次重开都省掉，最完整，但要新做跨
  pump 的 source 交接，复杂且风险高，当前场景用不到。
- **B 只做文字/静态，视频跨轨仍全重建**：最小，但与"对齐剪映任意 clip 任意轨"不一致，且
  把视频跨轨的代价从"重开一个"放大回"重建全部"。
- **C 本决策**：放宽闸门 + 复用 per-track diff；still 0 重开、媒体重开一个；无缝转移留后续。
  代价/收益最平衡。

## Consequences

- 加一条文字轨从 ~237ms 降到个位数 ms（不再连累视频轨重开），支撑剪映式多 lane 自由放置。
- Option B 复杂度上升：reconcile 要支持轨集增删、Compositor/Mixer 要能在 reconcile 里
  建/删轨。以 `reconciled == rebuilt` 回归守住正确性。
- 视频跨轨仍有"重开被移动那一个解码器"的成本（结构性编辑暂停态应用，re-present 可接受）；
  无缝转移是已记录的后续优化点。
- 移动当前在屏的活动媒体 clip 跨轨（活动 source 消失）仍按 ADR-0002 兜底回退 Option A。
