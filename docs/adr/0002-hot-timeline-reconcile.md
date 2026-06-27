# ADR-0002: Hot Timeline Reconcile (live in-place editor updates)

Status: Accepted
Date: 2026-06-27

Supersedes the "main smoothness cost" consequence of ADR-0001.

## Context

ADR-0001 made the host (Kotlin) own the immutable `EditProject` and demoted the
native `avf::Editor` to a renderer **rebuilt from scratch on every committed
edit** (release Editor → new Editor → re-add all clips → `prepare()` →
`seek(playhead)`). That shipped, but each committed edit pays a full **Rebuild**:
recreating the EGL context + preview graph, reopening *every* clip's decoder
(even unchanged ones), restarting the timeline/audio workers — measured at
~300–500 ms, hidden behind a retained frame + debounce + a spinner past ~300 ms.
ADR-0001 itself flagged that if this latency proved unacceptable the follow-up
would be a native-side optimisation in a separate decision. This is that
decision.

Goal: 剪映-style editing where split / delete / move / trim / add land
**instantly with no black flash**, on a long-lived Editor — "时间线热创建".

Relevant facts from the current code:

- `NativeEditor` is **add-only**; `prepare()` is one-shot; clip mutation only
  ever happened via Rebuild (`TimelineEngine.rebuild`).
- The core already has a precedent for mutating a *prepared* Editor in place:
  `set_project_resolution` / `set_default_font` both check `prepared_tl &&
  tl_comp` and push straight into the live Compositor. The clip set itself was
  the only thing that couldn't change live.
- `Compositor::set_clips` is documented "call before `open()`"; after
  `start_pumps()` the per-track pumps own the decode threads. All pull methods
  (`sample_composite` / `seek` / `set_playhead` / `step_grid`) block and run on
  the single `timeline_loop` worker.
- The SIGSEGV fixed earlier (decoder `feed_one_input` racing `AMediaCodec_flush`)
  came from a non-owner thread touching the codec while the worker sampled. Any
  live clip-set mutation must not reopen that wound.
- The host `EditClip` already carries a stable `id`, but `TimelineEngine`
  never plumbed it to native — native clips are anonymous and positional.

## Decision

Add a **Timeline Reconcile**: the host hands the native Editor the *whole
desired Timeline* and the Editor updates its live clip set **in place**, reusing
every unchanged clip's open source. Rebuild stays as the cold **fallback**.

1. **Declarative whole-timeline API, not fine-grained ops.** A new
   `Editor::reconcile(desired clips, tracks, transitions, effect spans)` (and a
   `TimelineEngine.reconcile(project, playhead)` wrapper) replaces the
   imperative alternative (`removeClip/moveClip/trimClip/...`). The host's pure
   reducer (`ProjectEdit.apply`) stays the single source of truth; the Editor
   never re-implements edit semantics, it only diffs current vs desired. (B2)

2. **Clip Identity = the host clip id**, plumbed down to `ClipDescriptor` →
   `TrackClip`. A clip's source (VideoTrackSource/AudioTrackSource + decoder) is
   **reused iff** `id` is unchanged AND `source_uri` is unchanged AND the Reverse
   rendition resolution is unchanged. Every other field (trim, `timeline_start`,
   Speed, gain, opacity, Clip Effects, Layout/dst, Keyframes) is a cheap
   re-parameterisation of the kept source — no reopen. **Split**: the left half
   keeps the original id (source reused, `source_out` narrowed); the right half
   is a new id on the same `source_uri` (one new decoder). v1 does NOT share one
   source decoder across two clips of the same file. (C1)

3. **Reconcile runs on the timeline worker, between frames.** A
   `tl_reconcile_pending` + desired-set payload is posted under `tl_mu`, handled
   in the same `timeline_loop` event loop as `seek`/`step`. All pump
   create/destroy/re-param happens on the one thread that owns the pumps —
   structurally eliminating the concurrency class that caused the earlier
   SIGSEGV, rather than guarding it with finer locks. (D1)

4. **Atomic + degrade, never teardown.** The host runs the existing pure
   `validate_timeline_clips`/transitions on the full desired set on the calling
   thread *before* posting; an invalid commit returns failure synchronously and
   the current graph is untouched. During apply, the only fallible step is
   opening a *new* clip's decoder; an open failure degrades that one clip to
   black + `onError`, the rest of the edit still lands.

5. **Audio: re-anchor re-stage in v1 (seamless audio is a later optimisation).**
   A reconcile reuses the existing `audio_dirty` re-anchor path: the audio
   worker re-stages from the current playhead (a light internal seek, ~tens of
   ms). Video is flash-free; audio takes one brief re-stage. **Recorded
   requirement: audio must eventually be seamless too** — that needs per-clip
   reuse in the Mixer and is explicitly deferred.

6. **Structural edits apply paused (E1).** A structural edit while playing
   auto-pauses, then reconciles and re-presents the edited frame at the current
   playhead — matching 剪映's "pause → refine → play". Live-apply while playing is
   reserved for future *parametric* continuous gestures (e.g. keyframe drags),
   out of scope here.

7. **Playhead stays put (F1).** After a reconcile the playhead holds the same
   absolute timeline-time, clamped to `[0, new duration]`, and re-presents the
   exact frame there — so ripple-delete/split/move all behave like 剪映's fixed
   centre playhead. **Empty timeline (G1)**: the last clip deleted leaves the
   Editor alive presenting black (not a teardown), so adding a clip back is hot.

8. **Reconcile fires once per committed edit (H3).** Discrete actions
   (split/delete/add/duplicate/setSpeed/undo/redo) reconcile on the action;
   continuous gestures (trim-edge, move) reconcile only on release. Mid-drag
   liveness is *not* a reconcile: trimming a normal clip's edge previews the
   edge frame via an interactive **Seek/Scrub** of the (unchanged) source;
   trimming a still clip just shows its constant picture. The host's debounce
   becomes a coalescer only.

## Consequences

- Pros: split/delete/move/trim land flash-free on a long-lived Editor; EGL +
  unchanged decoders + workers survive across edits; the host reducer stays the
  only place edit semantics live; the worker-owned apply removes a whole
  concurrency hazard class instead of locking around it.
- Cons: the core gains real complexity (a clip-set diff + per-clip
  reuse/open/close + a live Compositor/Mixer clip-set swap) vs ADR-0001's
  "rebuild everything". The Compositor must support a post-`start_pumps` clip-set
  update and an empty (all-black) timeline.
- Audio is flash-free-pending: v1 re-stages audio on every reconcile; seamless
  audio is a tracked follow-up (per-clip Mixer reuse).
- Rebuild is retained as the fallback: any reconcile failure, or a change a
  reconcile can't yet absorb (project resolution/fps, Reverse materialize, clip
  types not yet migrated), falls back to the proven full Rebuild. New vs old can
  be cross-checked in tests ("reconciled frame == rebuilt frame").

## Rollout (tracer-bullet vertical slices)

1. **Walking skeleton — parametric trim, single track.** Plumb the Clip
   Identity chain + the reconcile request (D1) + an in-place Compositor clip-set
   swap that only *reuses* (no open/close) + re-present at playhead. High-value
   on its own (trim stops flashing).
2. Structural **add** (open one new source).
3. Structural **delete** + ripple (close one source).
4. **Split** (reuse left + open right + ripple) — falls out of 1–3.
5. Multi-track / Text / transitions reconcile.
6. **Empty timeline** (G1, present black).

Full Rebuild fallback stays wired throughout; each slice regresses against
"reconcile result == rebuild result".

## Implementation status

Two reconcile strategies are implemented behind the single `Editor::reconcile()`
entry point; it tries the cheapest applicable one and degrades to the next:

- **Option A — warm rebuild (landed).** Drops the Compositor + Mixer + workers
  but KEEPS the preview graph (sinks / EGL / surface / pipeline) and rebuilds
  over it (`stop_workers_keep_graph` + `start_timeline`). No surface re-handshake
  or GL-context churn, but decoders are reopened. This is the universal fallback
  for any edit (always correct).

- **Option B — in-place decoder reuse (landed, slice 1: pure re-parameterisation).**
  When the desired timeline is a *pure re-parameterisation* of the live set —
  same tracks, same Clip Identities per track (possibly reordered), only
  trim / `timeline_start` / Speed / opacity / Layout / effects / text changed,
  with **no** clip added, removed, or source-replaced — the live pumps are
  re-parameterised in place and **no decoder is reopened**. The gate is the pure
  core function `reconcile_plan_is_pure_reparam(compute_reconcile_plan(...))`,
  evaluated per track (host-tested).

  The chain (all on the right thread, no new locks in the hot path):
  `Editor::reconcile` (diff `live_clips_` vs desired) →
  `stop_workers_keep_compositor` (quiesce the consumer + audio worker, keep the
  Compositor + its decode pumps alive) → `Compositor::reconcile` (validate every
  track is pure-reparam, then post per-pump) → `VideoTrackPump::reconcile` (a
  synchronous command on the pump thread, like `seek`/`prewarm`) →
  `VideoTrack::reconcile` (rebuild the clip set + `PlacedClipMap`s, re-adopt the
  live active source **by Clip Identity**, drop the prefetched/warm sources,
  refresh the Scrub Cache). Audio re-stages via `start_workers` (re-anchored;
  seamless per-clip Mixer reuse remains the tracked follow-up). Any failure or
  ineligibility falls back to Option A.

  Out of scope for slice 1 (force Option A): add / delete / split (open or close
  a source), source/Reverse replace, track add/remove or restack, project
  resolution/fps changes. Transitions/Effect-Track spans are not refreshed by the
  in-place path (per-clip effects on `TrackClip` ARE).
