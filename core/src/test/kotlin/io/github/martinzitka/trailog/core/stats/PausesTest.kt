package io.github.martinzitka.trailog.core.stats

import io.github.martinzitka.trailog.core.geo.Geo
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.Segment
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A pause inside a segment adds no distance; a gap the user kept moving through still does; and
 * every place that sums distance agrees on which is which.
 */
class PausesTest {

    /** ~7.17 m east per step at 50° N. */
    private val step = 0.0001

    private fun pt(sec: Long, lonSteps: Double, altitude: Double? = null) = RawPoint(
        latitude = 50.0,
        longitude = 14.0 + lonSteps * step,
        altitude = altitude,
        accuracy = 5.0,
        time = Instant.fromEpochSeconds(sec),
    )

    private fun metres(fromSteps: Double, toSteps: Double) =
        Geo.haversine(50.0, 14.0 + fromSteps * step, 50.0, 14.0 + toSteps * step)

    /**
     * Ten seconds of riding east, a stop of [stop] seconds during which the position drifts by
     * [drift] steps, then ten more seconds of riding — all in **one** segment, as Sports Tracker
     * writes it.
     */
    private fun rideWithStop(stop: Long, drift: Double): List<RawPoint> {
        val before = (0L..10L).map { pt(it, it.toDouble()) }
        val resume = 10.0 + drift
        val after = (0L..10L).map { pt(10 + stop + it, resume + it) }
        return before + after
    }

    // ---- the rule ----

    @Test
    fun `a long slow gap is a pause`() {
        // 60 s to cover ~14 m is 0.24 m/s, under cycling's 0.8 m/s moving threshold.
        assertTrue(Pauses.isPause(pt(0, 0.0), pt(60, 2.0), ActivityType.CYCLING))
    }

    @Test
    fun `a long gap crossed at riding speed is lost signal, not a pause`() {
        // 60 s to cover ~430 m is 7.2 m/s: the rider went through a tunnel (ADR 0009).
        assertFalse(Pauses.isPause(pt(0, 0.0), pt(60, 60.0), ActivityType.CYCLING))
    }

    @Test
    fun `a gap no longer than the minimum is never a pause, however slow`() {
        val minimum = Pauses.MIN_PAUSE.inWholeSeconds
        assertFalse(Pauses.isPause(pt(0, 0.0), pt(minimum, 0.0), ActivityType.CYCLING))
        assertTrue(Pauses.isPause(pt(0, 0.0), pt(minimum + 1, 0.0), ActivityType.CYCLING))
    }

    @Test
    fun `whether a gap is slow depends on the activity`() {
        // 60 s over ~29 m is 0.48 m/s: standing still for a cyclist, walking pace for a walker.
        val a = pt(0, 0.0)
        val b = pt(60, 4.0)
        assertTrue(Pauses.isPause(a, b, ActivityType.CYCLING))
        assertFalse(Pauses.isPause(a, b, ActivityType.WALKING))
    }

    @Test
    fun `a pause contributes no distance and anything else its full length`() {
        assertEquals(0.0, Pauses.hopDistance(pt(0, 0.0), pt(60, 2.0), ActivityType.CYCLING))
        assertEquals(metres(0.0, 60.0), Pauses.hopDistance(pt(0, 0.0), pt(60, 60.0), ActivityType.CYCLING), 1e-9)
        assertEquals(metres(0.0, 1.0), Pauses.hopDistance(pt(0, 0.0), pt(1, 1.0), ActivityType.CYCLING), 1e-9)
    }

    @Test
    fun `a clock that does not advance is not a pause`() {
        assertFalse(Pauses.isPause(pt(5, 0.0), pt(5, 3.0), ActivityType.CYCLING))
        assertFalse(Pauses.isPause(pt(5, 0.0), pt(4, 3.0), ActivityType.CYCLING))
    }

    // ---- what it does to an activity ----

    @Test
    fun `distance leaves out the line across a stop inside one segment`() {
        val segments = Segment.segmentsOf(rideWithStop(stop = 120, drift = 2.0))
        assertEquals(1, segments.size, "the stop is inside one segment, as Sports Tracker writes it")

        val expected = metres(0.0, 10.0) + metres(12.0, 22.0)
        assertEquals(expected, Statistics.distance(segments, ActivityType.CYCLING), 1e-6)
    }

    @Test
    fun `distance keeps the line across a gap ridden through`() {
        // 30 s without fixes while covering ~215 m: kept, as ADR 0009 requires.
        val segments = Segment.segmentsOf(rideWithStop(stop = 30, drift = 30.0))
        val expected = metres(0.0, 10.0) + metres(10.0, 40.0) + metres(40.0, 50.0)
        assertEquals(expected, Statistics.distance(segments, ActivityType.CYCLING), 1e-6)
    }

    @Test
    fun `a pause changes distance and nothing else`() {
        val points = rideWithStop(stop = 120, drift = 2.0).mapIndexed { i, p ->
            // Climb steadily so elevation has something to measure on both sides of the stop.
            p.copy(altitude = 300.0 + i * 2.0)
        }
        val segments = Segment.segmentsOf(points)
        val stats = Statistics.compute(segments, ActivityType.CYCLING)
        val withoutRule = Statistics.distance(segments, ActivityType.CYCLING, minPause = kotlin.time.Duration.INFINITE)

        assertTrue(stats.distance < withoutRule, "the stop's line is no longer counted")
        assertEquals(1, stats.segmentCount, "the segment is not broken")
        assertEquals(Elevation.change(segments).gain, stats.elevationGain, 1e-9)
        assertEquals(Statistics.elapsedTime(segments), stats.elapsedTime)
        // The stop was never moving time: 20 one-second hops of riding, nothing for the stop.
        assertEquals(20.seconds, stats.movingTime)
    }

    @Test
    fun `average speed is not inflated by a pause`() {
        val segments = Segment.segmentsOf(rideWithStop(stop = 120, drift = 2.0))
        val stats = Statistics.compute(segments, ActivityType.CYCLING)
        assertEquals(stats.distance / 20.0, stats.averageSpeed, 1e-9)
    }

    @Test
    fun `splits, the chart axis and the map index all agree with total distance`() {
        val points = rideWithStop(stop = 120, drift = 2.0).mapIndexed { i, p -> p.copy(altitude = 300.0 + i) }
        val segments = Segment.segmentsOf(points)
        val total = Statistics.distance(segments, ActivityType.CYCLING)

        assertEquals(total, Statistics.splits(segments, ActivityType.CYCLING, 50.0).sumOf { it.distance }, 1e-6)
        assertEquals(total, TrackIndex.of(segments, ActivityType.CYCLING).totalDistance, 1e-6)
        assertEquals(total, TrackProfile.elevation(segments, ActivityType.CYCLING).maxDistance, 1e-6)
        assertEquals(total, TrackProfile.speed(segments, ActivityType.CYCLING).maxDistance, 1e-6)
    }

    @Test
    fun `a pause and a segment boundary are both left out, and only once each`() {
        // A real boundary (a pause/resume, a recovery) and a hidden stop in the same activity.
        val first = rideWithStop(stop = 120, drift = 2.0)
        val second = (0L..10L).map { pt(1_000 + it, 100.0 + it).copy(segmentIndex = 1) }
        val segments = Segment.segmentsOf(first + second)

        val expected = metres(0.0, 10.0) + metres(12.0, 22.0) + metres(100.0, 110.0)
        assertEquals(expected, Statistics.distance(segments, ActivityType.CYCLING), 1e-6)
    }
}
