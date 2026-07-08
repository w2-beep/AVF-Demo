# Studio (AVF-Demo)

The host editor built on the AVF engine: the Compose timeline/canvas UI and the
project model it drives. This glossary covers language specific to the host; the
engine's own terms (Proxy Frame, Scrub Cache, Clip, Layout, …) live in
`AVF/CONTEXT.md` and are not repeated here.

## Language

### Timeline

**Filmstrip**:
The row of small frame images drawn along a video / image / freeze clip's body in
the Timeline, giving the clip a visual identity at a glance.
_Avoid_: thumbnail strip (say Filmstrip for the row, Thumbnail for one image).

**Thumbnail**:
One small still image of a clip at a given source-time, tiled to form a Filmstrip.
Primarily a GPU texture in the engine's Filmstrip Cache (the engine draws the
Filmstrip into the Filmstrip Surface); a host-side CPU bitmap is only a fallback.
Distinct from the engine's Proxy Frame (a preview-canvas Seek fallback) — never
the same object.
_Avoid_: Proxy Frame (engine-only), 缩略图 (fine in prose; use Thumbnail in code).

**Thumbnail Ladder**:
The fixed, zoom-independent set of source-time sampling cadences at which
Thumbnails are generated and cached. Zoom selects a rung rather than dictating
the cadence, so stretching the Filmstrip reuses cached Thumbnails and only fills
gaps at the newly needed rung — it never regenerates the whole strip.
_Avoid_: sampling rate (ambiguous with playback), per-zoom density.

**Filmstrip Surface**:
The Android window the host hands the engine to draw a Timeline's Filmstrip layer
into (a second window beside the Preview Surface). The host owns the window and
supplies the visible time range, zoom, and per-clip rects; the engine does the
GL. Ruler, trim handles, playhead and selection stay Compose, layered on top.
_Avoid_: thumbnail view, GL timeline (the host draws no GL itself).

**Transition Boundary**:
A tappable point on the main Video track between two adjacent Clips where a
Transition (剪映 转场) can be added / swapped / removed (ADR-0008). Rendered as a
small chip centred on the boundary; identified by the OUTGOING Clip's id (so it
survives trims / reorders). Selecting one is mutually exclusive with selecting a
Clip. The Transition itself (dissolve, wipe, …) is the engine's concept — its
authoring / timing model lives in `AVF/CONTEXT.md` + avf ADR-0029/0030; the host
only owns the boundary, the picked name, and the window length.
_Avoid_: "transition track" (a Transition is not a track — it lives ON a boundary).

**特效段 (Effect Segment)**:
The host model of the engine's Effect Segment (`AVF/CONTEXT.md`): a source-less
timeline block carrying one picked effect over a `[start, duration)` range with a
stable id, on an Effect Lane given by its `laneIndex`. Added at the playhead
(default 3s) from the root 特效 tool — NOT a Clip property (unlike the retired
per-clip placement). Selectable (mutually exclusive with a Clip / Transition
Boundary), draggable, trimmable, deletable, copy/split-able. Segments overlapping
in TIME stack on different lanes (auto-laned on add) and can be dragged across
lanes (长按跨轨); lane order is the engine stacking z-order (top lane on top). Its
强度 slider drives the engine's hot `set_effect_span_param` (live, no undo; one
undo folded on release), per `AVF/.cursor/rules/latency-and-hot-update`. See
ADR-0009 + avf ADR-0046.
_Avoid_: effect clip / 特效片段 (it is not a Clip — say 特效段 / Effect Segment),
滤镜 (a colour Clip Effect, not this).

**Effect Lane (特效轨)**:
A row of Effect Segments below the overlay region (below the main Video track and
the 贴纸/文字/画中画 band). NOT a `TrackKind` track and NOT in `EditProject.tracks`:
effects live in the flat `effectSegments` list, each tagged with a `laneIndex`
(0 = topmost effect row) — the lane is a pure render/layout + z-order concept.
Multiple lanes (cap `MAX_EFFECT_LANES = 5`) let time-overlapping effects stack on
separate rows; segments never overlap within one lane (auto-lane placement +
repack guarantee it). Reuses the overlay-lane drag interaction but its own flat
model — deliberately NOT an `EditClip` (an Effect Segment has no source, trim, or
Speed; overloading a Clip would carry dead fields, avf ADR-0010's rejected
"source-optional clip").
_Avoid_: overlay lane (that carries picture Clips — 特效轨 carries effects), 特效
track over-the-mix (audio has no such thing).

### Canvas

**Canvas Ratio (画布比例)**:
The host-facing presentation of the engine's Project Resolution (`AVF/CONTEXT.md`)
as an aspect-ratio choice — the 剪映 比例 tab. Picking a ratio (原始 / 9:16 / 16:9 /
1:1 / 4:3 / 3:4 / 2.35:1) resolves to a concrete `projectWidth × projectHeight`
via one rule: the **longer edge is fixed at 1280**, both dims rounded to even (H.264),
so the default 9:16 project stays exactly `720×1280`. It is NOT a new stored field —
the ratio is fully captured by `EditProject.projectWidth/projectHeight`; the active
chip is derived by matching those against each preset's computed dims. Changing it
只 reshapes the canvas: every Clip keeps its **normalized** `Layout` / transform /
Keyframes, and the Compositor re-composites into the new shape — an identity clip
(`scale = 1`) re-`Aspect-Fit`s for free, a manually-placed one keeps its relative
placement (对齐剪映). Applied HOT via the engine's live `setProjectResolution` on the
reconcile/rebuild path (only the Compositor FBO rebuilds; decoders / EGL / surface /
playhead survive — no flash), NOT a full editor teardown.
_Avoid_: 原始 as a persistent mode (it is a one-shot compute of the main video
track's first clip's source aspect at pick time, not a live-tracking state), canvas
size / project size (say Canvas Ratio for the UI choice, Project Resolution for the
engine canvas), resolution (ambiguous — that is the encoder/export concern).
