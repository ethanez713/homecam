package com.homecam.core.media

import com.homecam.proto.Clip

/**
 * Recorded footage laid along a time axis: which clip covers an instant, where the gaps
 * are, and where the events worth jumping to begin. An event is a span the camera placed
 * from a clip's metadata track; a labelled clip it has no span for counts as one event
 * over its whole length.
 */
class Timeline(clips: List<Clip>, spans: List<EventSpan> = emptyList()) {

    val clips: List<Clip> = clips.sortedBy { it.startedAtMs }
    val events: List<EventSpan> = run {
        val placed = spans.map { it.clipId }.toSet()
        val whole = this.clips.filter { it.labelsCount > 0 && it.id !in placed }
            .map { EventSpan(it.id, it.getLabels(0), it.startedAtMs, it.startedAtMs + it.durationMs) }
        (spans + whole).sortedBy { it.startMs }
    }

    val isEmpty: Boolean get() = clips.isEmpty()
    val startMs: Long get() = clips.firstOrNull()?.startedAtMs ?: 0L
    val endMs: Long get() = clips.maxOfOrNull { it.endMs } ?: 0L

    fun clamp(timeMs: Long): Long = timeMs.coerceIn(startMs, endMs)

    /** The clip recorded at [timeMs], the later-starting one when two lenses overlap, or null in a gap. */
    fun clipAt(timeMs: Long): Clip? = clips.lastOrNull { it.startedAtMs <= timeMs && timeMs < it.endMs }

    /**
     * Where opening [clip] should start: its first detection, or its beginning when nothing
     * was detected in it. A span that began in an earlier clip is not this clip's detection.
     */
    fun openingPointOf(clip: Clip): Long =
        events.firstOrNull { it.clipId == clip.id && it.startMs >= clip.startedAtMs && it.startMs < clip.endMs }?.startMs
            ?: clip.startedAtMs

    /** The first clip beginning at or after [timeMs]: where playback resumes after a gap. */
    fun firstClipFrom(timeMs: Long): Clip? = clips.firstOrNull { it.startedAtMs >= timeMs }

    /**
     * The clip that carries straight on from [clip], if recording did: back-to-back
     * segments play through as one recording, and a pause in recording stops playback.
     * A clip that names its lens continues on that lens. The other lens of a simultaneous
     * recording is a different angle, not the next segment.
     */
    fun continuationOf(clip: Clip, maxGapMs: Long = ClipRuns.DEFAULT_MAX_GAP_MS): Clip? =
        clips.firstOrNull { candidate ->
            candidate.id != clip.id &&
                candidate.startedAtMs >= clip.endMs - OVERLAP_SLACK_MS &&
                candidate.startedAtMs - clip.endMs <= maxGapMs &&
                (clip.lensId.isEmpty() || candidate.lensId.isEmpty() || candidate.lensId == clip.lensId)
        }

    fun nextEvent(afterMs: Long): EventSpan? = events.firstOrNull { it.startMs > afterMs }

    /**
     * Stepping back from the middle of an event goes to its own start first, as "previous
     * track" does in a music player; from its first moments, to the event before.
     */
    fun previousEvent(beforeMs: Long): EventSpan? = events.lastOrNull { it.startMs < beforeMs - RESTART_WINDOW_MS }

    private val Clip.endMs: Long get() = startedAtMs + durationMs

    companion object {
        const val RESTART_WINDOW_MS = 3_000L
        private const val OVERLAP_SLACK_MS = 500L
    }
}

/** Which marks a ruler draws at a given zoom, so they stay a readable distance apart. */
data class TickSteps(val minorMs: Long, val majorMs: Long, val labelMs: Long) {
    companion object {
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE

        private val ladder = listOf(
            TickSteps(10_000L, MINUTE, MINUTE),
            TickSteps(MINUTE, 5 * MINUTE, 5 * MINUTE),
            TickSteps(MINUTE, 5 * MINUTE, 15 * MINUTE),
            TickSteps(5 * MINUTE, 30 * MINUTE, HOUR),
            TickSteps(15 * MINUTE, HOUR, 3 * HOUR),
            TickSteps(HOUR, 6 * HOUR, 12 * HOUR),
            TickSteps(3 * HOUR, 24 * HOUR, 24 * HOUR),
        )

        /** The finest step whose minor marks are at least [minGapDp] apart and labels [minLabelDp]. */
        fun forScale(msPerDp: Float, minGapDp: Float = 7f, minLabelDp: Float = 64f): TickSteps =
            ladder.firstOrNull { it.minorMs / msPerDp >= minGapDp && it.labelMs / msPerDp >= minLabelDp } ?: ladder.last()
    }
}
