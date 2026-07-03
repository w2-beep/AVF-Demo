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
