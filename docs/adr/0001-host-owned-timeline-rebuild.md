# ADR-0001: Host owns the Timeline; the native Editor is a per-commit renderer

Status: Accepted
Date: 2026-06-26

## Context

The new 剪映-style editing screen (`StudioActivity`) needs the standard mobile
editing interactions: split, delete, move, trim, speed, text, undo/redo on a
visual timeline.

The native `avf::Editor` API (see `avf/include/avf/api/editor.h`,
`avf/src/api/editor.cc`) is **add-only**:

- there is no `remove_clip` / `move_clip` / `trim_clip` / `split_clip`;
- `prepare()` is one-shot and idempotent (`if (prepared_tl) return ok();`);
- there is no public `stop()` to return to the unprepared state — the only way
  back is to destroy the `Editor` and build a new one.

The existing form-based demo already worked around this for Freeze and Text: it
keeps the clip list in Kotlin, mutates it, then tears the editor down and
rebuilds from scratch (`EditorActivity.onFreeze`).

## Decision

The **host (Kotlin) owns the Timeline** as an immutable `EditProject` value and
treats it as the single source of truth. The native `Editor` is demoted to a
**renderer that is rebuilt from the EditProject on each committed edit**:

```
release old Editor -> new Editor -> re-add all tracks/clips -> prepare() -> seek(playhead)
```

Every edit is a pure transform `reduce(project, intent) -> project` (MVI). The
UI renders from the EditProject; the native rebuild happens only on commit
(gesture release / discrete action), debounced, with the current preview frame
retained during the rebuild.

**v1 makes no changes to the avf native/core.** The rebuild reuses the existing
add-only API only. If UI smoothness turns out to require core changes (e.g. an
incremental re-prepare or a decoder-reuse pool to avoid reopening every decoder
on each commit), that is to be raised and discussed before any core change — it
is explicitly out of scope here.

## Consequences

- Pros: clip delete/move/trim/split become trivial host-side model edits with no
  new native API; the whole edit logic is pure Kotlin and host-testable; undo/redo
  is a free snapshot stack of the immutable EditProject.
- Cons: each committed edit pays a full rebuild — recreating the EGL context and
  reopening every clip's decoder, even unchanged clips. This is the main
  smoothness cost and is mitigated only on the UI side in v1 (commit-on-release,
  debounce, retained frame, spinner only past ~300 ms).
- If the rebuild latency proves unacceptable on multi-clip timelines, the
  follow-up is a native-side optimization (separate decision/ADR), not a UI
  workaround.
