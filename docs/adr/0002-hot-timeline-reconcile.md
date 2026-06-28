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

5. **Audio: seamless per-clip reuse (was: v1 re-stage).** UPDATE: implemented.
   `Mixer::reconcile` + `AudioTrack::reconcile` mirror the video chain — each
   AudioTrack re-adopts its active `AudioTrackSource` by Clip Identity and keeps
   it open across the swap (no `avformat_open_input` → no audible gap); only an
   added clip opens an audio decoder, lazily. The Mixer is kept alive across the
   worker restart (`stop_workers_keep_compositor` no longer drops it; only
   `stop_workers_keep_graph` does). The post-reconcile committed seek re-anchors
   each track via `Mixer::get_block_at` (a cheap demux seek on the kept source).
   The old `audio_dirty` re-stage remains the path for the warm-rebuild fallback.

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
- Audio is seamless: the Mixer reconciles by Clip Identity in lock-step with the
  Compositor, keeping audio decoders open (no re-stage on the in-place path).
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

- **Option B — in-place decoder reuse (landed: reparam + add + delete, video & audio).**
  When the desired timeline keeps every existing clip's source (trim / move /
  Speed / opacity / Layout / effects / text / reorder), and/or **adds** a clip
  (duplicate / split) and/or **removes** a clip (delete), the live pumps are
  re-parameterised in place and **no existing decoder is reopened**; only an
  added clip opens one (lazily). The gate is two pure core functions, evaluated
  per track (host-tested): `reconcile_plan_keeps_all_current` (additive: keep
  all, opens allowed) OR `reconcile_plan_is_reparam_or_delete` (no opens, closes
  allowed). An edit that BOTH opens and closes (source/Reverse replace, or
  delete+add in one commit) satisfies neither → Option A.

  The chain (all on the right thread, no new locks in the hot path):
  `Editor::reconcile` (diff `live_clips_` vs desired) →
  `stop_workers_keep_compositor` (quiesce the consumer + audio worker, **keep**
  the Compositor + Mixer + their decoders alive) → `Compositor::reconcile` +
  `Mixer::reconcile` (validate every track, then post per-track) →
  `VideoTrackPump::reconcile` / `AudioTrack::reconcile` (rebuild the clip set +
  `PlacedClipMap`s, re-adopt the live active source **by Clip Identity**, drop
  prefetched/warm sources) → `start_workers` restarts both workers over the kept
  graph. The post-reconcile committed seek re-anchors video (pump) and audio
  (`Mixer::get_block_at`, a cheap demux seek on the kept source).

  Critical lifecycle fix: `timeline_loop` no longer unconditionally closes
  `tl_comp` on exit — a `tl_keep_comp` flag keeps the Compositor + pumps alive
  across the worker restart, and the relaunched worker skips `open`/`start_pumps`
  when `pumps_active()`. Before this, quiescing the consumer closed the very
  decoders the in-place path meant to keep, so Option B always fell back.

  Falls back to Option A: deleting the on-screen (active) clip (active source
  vanishes), source/Reverse replace, delete+add in one commit, track add/remove
  or restack, project resolution/fps. Transitions/Effect-Track spans are not
  refreshed by the in-place path (per-clip effects on `TrackClip` ARE).
