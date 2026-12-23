package io.github.martinzitka.trailog.core.stats

import io.github.martinzitka.trailog.core.geo.Geo
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * Recognises a pause hidden inside a segment, so the straight line across it is not counted as
 * distance.
 *
 * A source that writes a whole workout as one `<trkseg>` — Sports Tracker does — leaves every stop
 * inside a single segment, and summing hops then bills the line from where the user stopped to
 * where they set off again as distance travelled. Over a history of 1,406 workouts that line
 * accounted for most of the distance error on bike rides and a good part of it on walks.
 *
 * Not every gap in the fixes is a pause. A rider who loses signal in a tunnel kept moving, and the
 * straight line across the gap is the closest thing to the truth that exists (ADR 0009). The two
 * look identical in a file except for one thing: **how fast the straight line is**. So a hop is a
 * pause only when both hold:
 * - it spans more than [MIN_PAUSE], so ordinary irregularity in the fix cadence never counts; and
 * - the straight line implies a speed below the activity type's
 *   [ActivityType.movingSpeedThreshold] — by Trailog's own definition, the user was not moving.
 *
 * A pause contributes **no distance and nothing else changes**. The segment is not broken:
 * someone standing still is at the same place and altitude before and after, so elevation smoothing
 * and the chart line carry straight across, and moving time already excluded the hop because it is
 * slow. Breaking the segment instead was measured and rejected: it restarts elevation smoothing at
 * every stop and moved walks' elevation gain by a median of 9% for no physical reason. ADR 0026
 * records the evidence.
 *
 * Raw points are untouched (CLAUDE.md). This is a rule about which hops count, applied wherever
 * distance is summed — [Statistics], [TrackProfile] and [TrackIndex] all go through [hopDistance].
 */
object Pauses {

    /**
     * The shortest gap between fixes that can count as a pause. Chosen from a sweep of 10, 20, 30
     * and 60 s over the whole imported history; see ADR 0026.
     */
    val MIN_PAUSE: Duration = 20.seconds

    /** Whether the hop from [a] to [b] is a pause rather than movement or a stretch of lost signal. */
    fun isPause(
        a: RawPoint,
        b: RawPoint,
        type: ActivityType,
        minPause: Duration = MIN_PAUSE,
    ): Boolean {
        val gap = b.time - a.time
        if (gap <= minPause) return false
        return line(a, b) / gap.toDouble(DurationUnit.SECONDS) < type.movingSpeedThreshold
    }

    /**
     * The distance, in metres, that the hop from [a] to [b] contributes to an activity of [type]:
     * the great-circle distance between them, or zero if the hop is a pause.
     */
    fun hopDistance(
        a: RawPoint,
        b: RawPoint,
        type: ActivityType,
        minPause: Duration = MIN_PAUSE,
    ): Double = if (isPause(a, b, type, minPause)) 0.0 else line(a, b)

    private fun line(a: RawPoint, b: RawPoint): Double =
        Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude)
}
