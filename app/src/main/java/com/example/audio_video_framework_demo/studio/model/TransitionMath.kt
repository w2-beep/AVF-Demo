package com.example.audio_video_framework_demo.studio.model

/**
 * Pure boundary-Transition legality for one track (剪映 转场, avf ADR-0029/0030) —
 * the ONE place that keeps a track's [ClipTransition] list valid against its clip
 * set, so a warm reconcile can never trip native's `validate_timeline_transitions`
 * (AVF/src/core/timeline_validate.cc) and fail prepare(). Host-testable value logic
 * (feature-workflow §2): no Android / engine types, just clip durations and Longs;
 * the engine layer is a thin adapter that resolves ids to `after_clip_index`.
 *
 * A Transition sits on the boundary between an OUTGOING clip and the clip right
 * after it (by timeline order). Its window D straddles the boundary D/2 each side
 * and does NOT ripple. Native's rules, mirrored here so we clamp instead of fail:
 *  - the two clips must ABUT (main track is gapless → always true),
 *  - D > 0,
 *  - D ≤ 2·min(len(A), len(B)) (each half fits inside each clip),
 *  - a clip shared by two Transitions must outlast both halves it lends
 *    (tail of the left window + head of the right window ≤ its duration).
 */
object TransitionMath {
    /** 剪映 default transition window. */
    const val DEFAULT_US = 500_000L

    /** Smallest window we keep (below this a Transition is just a hard cut). */
    const val MIN_US = 100_000L

    /**
     * Drop Transitions whose boundary no longer exists (outgoing clip gone, or no
     * abutting next clip) and clamp the survivors' durations so the whole set is
     * legal by native's rules. Deterministic: clips are taken in timeline order and
     * boundaries clamped left→right, each window shrunk to fit the tail budget left
     * on its outgoing clip and the head budget on its incoming clip — so adjacent
     * windows can never overrun a shared clip.
     */
    fun reconcile(clips: List<EditClip>, transitions: List<ClipTransition>): List<ClipTransition> {
        if (transitions.isEmpty()) return emptyList()
        val ordered = clips.sortedBy { it.timelineStartUs }
        val indexOf = HashMap<String, Int>(ordered.size)
        ordered.forEachIndexed { i, c -> indexOf[c.id] = i }

        // At most one Transition per boundary (native rule 5); keep the first seen.
        val perBoundary = LinkedHashMap<Int, ClipTransition>()
        for (t in transitions) {
            val a = indexOf[t.afterClipId] ?: continue          // outgoing clip gone
            if (a + 1 >= ordered.size) continue                  // no incoming clip
            val lenA = ordered[a].timelineDurationUs
            val lenB = ordered[a + 1].timelineDurationUs
            // Non-abutting boundary (gaps only happen off the gapless main track).
            if (ordered[a].timelineEndUs != ordered[a + 1].timelineStartUs) continue
            if (lenA <= 0 || lenB <= 0) continue
            if (a !in perBoundary) perBoundary[a] = t
        }

        // remaining[i] = how much of clip i is still free to lend to a window half.
        val remaining = LongArray(ordered.size) { ordered[it].timelineDurationUs }
        val out = ArrayList<ClipTransition>(perBoundary.size)
        for ((a, t) in perBoundary.toSortedMap()) {
            val b = a + 1
            // Largest half that fits each clip's remaining budget (clip a lends its
            // tail, clip b its head). remaining starts at each clip's full duration,
            // so this also enforces native's D ≤ 2·min(len A, len B).
            val maxHalf = minOf(remaining[a], remaining[b])
            val rawD = minOf(t.durationUs, maxHalf * 2).coerceAtLeast(0L)
            if (rawD < MIN_US) continue                            // 折叠为硬切
            val d = TimelineGrid.quantizeDurationUs(rawD)
            if (d < TimelineGrid.quantizeDurationUs(MIN_US)) continue
            val lent = (d + 1) / 2                                // 保守的一半
            remaining[a] -= lent
            remaining[b] -= lent
            out.add(t.copy(durationUs = d))
        }
        return out
    }
}
