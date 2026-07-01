# ADR-0007: 时间线胶片条（Filmstrip）—— GPU 层 + Compose 覆盖层

Status: Proposed
Date: 2026-07-01

延续 ADR-0001（host 拥有的时间线渲染）与 avf ADR-0044（引擎侧 Filmstrip GPU
渲染器 + Texture Cache Core）。本决策定的是 **host 侧**如何承接引擎画出来的胶片条，
以及为此对 `Timeline.kt` 的改造。

## Context

现在 Timeline 是纯 Compose `Canvas`：`drawClipBlock` 按 `frameW=40f` 铺占位胶片格，
真图走 `ThumbnailProvider`，默认 `PlaceholderThumbnails` 永远返回 null → 画纯色占位。
`pxPerSecond ∈ 20..320`（`SetZoom` coerceIn），格数 = `duration*pxPerUs / frameW`，
所以 zoom 一变格数就变——天然「一拉伸就要出新图」。

对齐剪映（实测：拉伸绘制很快、GPU 端到端）后，缩略图主路径变成**引擎里的 GPU 纹理**
（avf ADR-0044 的 Filmstrip Cache），由引擎画进一块 **Filmstrip Surface**。Compose
`Canvas` 无法直接绘制外部 GL 纹理，所以 host 必须提供这块 Surface，并把「可视时间范围
+ zoom + 每 clip 的 dst 矩形」喂给引擎。

采样节奏与 zoom **解耦**（Thumbnail Ladder，见 `CONTEXT.md`）：zoom 只选梯级，拉伸
复用已有纹理、只补空档，永不整条重生——这条策略跑在引擎侧，host 只负责把可视布局报上去。

## Decision

**Timeline 改成「Filmstrip GPU 层 + Compose 覆盖层」：**

1. **Filmstrip 层**：用 **`AndroidEmbeddedExternalSurface`**（Compose BOM 2024.09.03 ≈
   Compose 1.7 已含）拿一块 Surface，`set_filmstrip_surface` 交给引擎；引擎按 avf ADR-0044
   把胶片条纹理铺进去。host **不写 GL**。选 Embedded 版（应用内合成、TextureView 级）而非
   `AndroidExternalSurface`（底层 SurfaceView、独立窗口、z 序穿透）：前者能随 Compose 布局
   定位/裁剪、覆盖层自然画在其上，最贴双层结构；代价是合成开销略高，但胶片条非 60fps 视频，可忽略。
2. **Compose 覆盖层**：尺子、trim 把手、播放头、选中框、关键帧菱形、变速角标等**仍用
   Compose 画在上层**（复用现有 `drawRuler`/`drawSelection`/`drawKeyframeDiamond` 等）。
   胶片格分隔线、占位色块这些「假胶片」删掉。
3. **布局上报（push + 声明式 + 按需）**：pan/zoom/滚动变化时推一份快照
   `setFilmstripLayout(pxPerSec, clips)`，`clips` 为可视 clip 的 `{clipId, x, w, y, h}`
   （Filmstrip Surface 像素）。现有坐标换算（`usToX`、`pxPerUs`、每 clip 的
   `leftX/widthPx/top/height`）直接就是这些矩形；`pxPerUs*1e6 = pxPerSec` 供引擎选梯级。
   host **不算 source-time**（引擎有 `set_clip_layout` 自己反推可视 source 区间），引擎
   **不懂滚动数学**。不跨「轨」概念——clip 自带 `y/h`，主轨/画中画天然都支持；文字 clip
   不放进列表即可（它没有 Filmstrip）。绘制**按需**：拖动/缩放当帧先用已缓存纹理立即铺，
   稠密填充 debounce 落定再补。
4. **Surface 生命周期**：跟随现有 rebind 模式——Surface 销毁传 null（引擎停画）、重建传新
   句柄（`rebind_filmstrip_surface`），对齐 avf ADR-0042/0044，避免黑屏与重载。
5. **接缝保留**：`ThumbnailProvider`/`ThumbnailSource` 接口保留，**CPU 位图路径降级为
   兜底**（低端机 / 引擎抽帧失败时用 Compose 画 CPU 缩略图），GPU 为主路径。

## Considered options

- **纯 Compose Canvas + CPU 位图（MediaMetadataRetriever/MediaCodec）**：最自包含，
  且「拉伸快」本身也能做到（复用缓存 + HWUI 的 GPU 合成）。否决为主路径：GPU 解码的
  吞吐/内存上限才是「对齐剪映」的目的，且会把引擎已有的解码/下采样/纹理缓存**重造一遍**。
  保留为接缝后的兜底实现。
- **Compose 里塞 GL（host 自采样引擎纹理，共享 EGL）**：跨语言 GL 共享，脆弱；不如让
  引擎独占 GL、只递一块 Surface。
- **整个时间线都改成 GL 自绘**：把尺子/把手/交互也搬进 GL，工作量和回归面过大；覆盖层
  用 Compose 收益更高。

## Consequences

- `Timeline.kt` 的绘制骨架要改：由「一个 Canvas 画全部」变为「Surface 层 + Canvas 覆盖层」
  的双层结构；命中测试 / 手势（drag=seek、pinch=zoom、跨轨滚动）逻辑不变，只是不再自己画胶片。
- 新增 host↔engine 布局上报通路（`NativeEditor`/`TimelineEngine` 加 `setFilmstripSurface` +
  上报可视布局的调用）。
- 异步到达不再需要 host 触发重绘：引擎持续绘制 Filmstrip Surface，新纹理自然出现——比 CPU
  方案省掉「Thumbnail 落地 → bump 状态 → 重组」那套。
- 图片 clip = 单图平铺；定格 clip = 母视频某帧、与母视频共享缓存键（avf ADR-0044），host 侧
  无需特殊处理，照常报矩形即可。
