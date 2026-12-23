package io.github.martinzitka.trailog.tools.importer

import io.github.martinzitka.trailog.core.filter.Filters
import io.github.martinzitka.trailog.core.geo.Geo
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.Segment
import io.github.martinzitka.trailog.core.stats.Pauses
import io.github.martinzitka.trailog.core.stats.Statistics
import java.io.File
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * Measures Trailog's recomputed statistics against the source app's own published figures, over a
 * whole exported history.
 *
 * This answers M2.2's acceptance criterion — "imported activities' statistics match the source
 * app's published figures within the tolerances in CLAUDE.md" — with a number rather than an
 * impression, and it is the only way to run the **real** `:core` statistics over thousands of
 * tracks. A reimplementation in a scratch script is not the same measurement: it misses that
 * [Segment.segmentsOf] sorts and de-duplicates points sharing a timestamp, which alone moves some
 * tracks by tens of percent.
 *
 * It also reports what the **filter chain would change if it were applied**, because
 * [Filters.default] currently has no caller in the app — statistics are computed over raw points
 * for recorded and imported activities alike. Tuning those thresholds needs evidence from genuinely
 * noisy tracks, and this is where that evidence comes from.
 *
 * **Types are selectable on purpose.** A source figure is only a reference if the source workout
 * was recorded cleanly; a track where the user forgot to stop recording and drove home is not a
 * bug in Trailog's distance and must not be averaged in as though it were. Restricting a run to the
 * types known to be clean keeps the comparison honest.
 *
 * No coordinate and no workout title is ever printed — the report deals in counts, ratios and
 * opaque workout keys (CLAUDE.md).
 */
object Diagnostics {

    /** One workout's recomputed figures beside the source's, all in SI. */
    data class Comparison(
        val key: String,
        val type: ActivityType,
        val points: Int,
        val segments: Int,
        val sourceDistance: Double,
        val rawDistance: Double,
        val filteredDistance: Double,
        val sourceMoving: Double,
        val rawMoving: Double,
        val filteredMoving: Double,
        val rawMaxSpeed: Double,
        val filteredMaxSpeed: Double,
        val pointsDropped: Int,
        /** Seconds from the track's first fix to its last — what the GPX actually covers. */
        val trackSpan: Double,
        /** Seconds the source says the workout lasted, start to stop. */
        val sourceElapsed: Double,
        /**
         * Share of raw distance contributed by hops slower than the type's moving threshold —
         * i.e. accumulated while the user was, by Trailog's own definition, standing still. This is
         * the signature of GPS wander at a stop, which no max-speed filter can catch because each
         * individual hop is perfectly plausible.
         */
        val stationaryDistanceShare: Double,
        /**
         * Distance error, in percent, if the default chain *plus* position smoothing were applied,
         * keyed by smoothing window. [Filters.smoothed]'s window has never been tuned because the
         * fixture set had no genuinely noisy track; this is the sweep that can tune it.
         */
        val smoothedErrors: Map<Int, Double>,
        /** The longest interval between consecutive fixes, in seconds. */
        val maxGap: Double,
        /**
         * Distance error, in percent, if the track were split into a new segment wherever the fixes
         * pause for longer than the key's seconds — i.e. if the producer had marked its gaps.
         *
         * Sports Tracker writes the whole ride as a single `<trkseg>`, so a signal blackout is a
         * gap *inside* a segment and Trailog's segment-awareness never sees it. The straight line
         * drawn across it is exactly the failure CLAUDE.md names, arriving through the producer
         * rather than through the recorder.
         */
        val gapSplitErrors: Map<Int, Double>,
        /** Distance, in metres, contributed by hops longer than 30 s — the suspect hops. */
        val distanceInLongHops: Double,
        /** The track's own median interval between fixes. Sources vary from 1 s to 10 s. */
        val medianCadence: Double,
        /**
         * Distance error with **both** remedies applied: reject implausible spikes, then split at
         * unmarked recording gaps. They fix disjoint sets of tracks, so this is the only figure
         * that justifies a change to the statistics path.
         */
        val combinedErrors: Map<Int, Double>,
        /**
         * Max speed after splitting at 20 s gaps, with no speed filtering at all. If an implausible
         * max speed is really a gap being bridged, this alone removes it — and the speed filter is
         * treating a symptom.
         */
        val maxSpeedAfterSplit: Double,
        /**
         * Every bridged gap over 20 s, as (seconds, straight-line metres, ratio of that line to
         * what the rider would have covered at their own normal pace over the same time).
         *
         * The ratio is what separates the two kinds of gap, and they deserve opposite treatment:
         * a ratio near 0 means the rider barely moved, so the bridge is short and splitting costs
         * almost nothing; a ratio near 1 means they kept going at their usual pace and merely lost
         * signal, so splitting **discards distance genuinely travelled**. Anything far above 1 is
         * travel by other means - the car ride home - which no statistic should count as a ride.
         */
        val bridgedGaps: List<Triple<Double, Double, Double>>,
        /**
         * Max speed as it was computed *before* implausible hops were refused — kept so the change
         * to a statistics algorithm can be reported as a before/after delta rather than silently
         * altering historical numbers (CLAUDE.md).
         */
        val unguardedMaxSpeed: Double,
        /**
         * Distance error if the split threshold is **relative to this track's own cadence** —
         * a new segment wherever the fixes pause for more than key x the median interval.
         *
         * A fixed threshold cannot be right for both a 1 Hz track and a 10 s-cadence one: 10 s is a
         * blackout in the first and business as usual in the second. Scaling by the track's own
         * rhythm is the rule that can hold across a decade of changing recorders.
         */
        val adaptiveSplitErrors: Map<Int, Double>,
        /**
         * Distance error under [Pauses]' rule — no distance for a hop longer than N seconds whose
         * straight line is slower than the type's moving threshold — keyed by N. Moving time and
         * elevation are unaffected by construction, so only distance is swept.
         */
        val pauseErrors: Map<Int, Double>,
        /** Distance in metres before the pause rule: every hop counted. The before/after baseline. */
        val unpausedDistance: Double,
    ) {
        /** The GPX covers materially less time than the source says the workout lasted. */
        val truncated: Boolean
            get() = sourceElapsed > 0 && trackSpan < sourceElapsed * 0.9
        val rawDistanceError: Double get() = error(rawDistance, sourceDistance)
        /** The distance error before [Pauses] existed — the "before" of the before/after report. */
        val unpausedDistanceError: Double get() = error(unpausedDistance, sourceDistance)
        val filteredDistanceError: Double get() = error(filteredDistance, sourceDistance)
        val rawMovingError: Double get() = error(rawMoving, sourceMoving)
        val filteredMovingError: Double get() = error(filteredMoving, sourceMoving)

        private fun error(ours: Double, theirs: Double): Double =
            if (theirs > 0.0) (ours - theirs) / theirs * 100.0 else Double.NaN
    }

    /**
     * Compare every catalogued workout of one of [types] that has a usable track and a source
     * distance to compare against.
     *
     * Track-less workouts are skipped rather than counted as a 100% error: they have no geometry by
     * definition, their summary lives in the activity's notes, and scoring them would drown the
     * signal from the tracks that do exist.
     */
    fun compare(
        exportDir: File,
        types: Set<ActivityType>,
        smoothingWindows: List<Int> = emptyList(),
        gapThresholds: List<Int> = emptyList(),
        cadenceMultiples: List<Int> = emptyList(),
        pauseThresholds: List<Int> = emptyList(),
    ): List<Comparison> {
        val catalogue = WorkoutCatalog.read(File(exportDir, "workouts.json"))
        val source = ExportSource.open(exportDir)

        return source.workouts().mapNotNull { workout ->
            if (workout.type !in types || workout.trackless) return@mapNotNull null
            val summary = catalogue[workout.key] ?: return@mapNotNull null
            val sourceDistance = summary.distance ?: return@mapNotNull null

            val segments = Segment.segmentsOf(workout.track.points)
            if (segments.isEmpty()) return@mapNotNull null
            val filtered = Filters.default(workout.type).apply(segments)

            val raw = Statistics.compute(segments, workout.type)
            val clean = Statistics.compute(filtered, workout.type)

            val times = segments.flatMap { it.points }.map { it.time }
            val span = if (times.size < 2) {
                0.0
            } else {
                (times.max() - times.min()).toDouble(DurationUnit.SECONDS)
            }
            var stationary = 0.0
            for (segment in segments) {
                for ((a, b) in segment.points.zipWithNext()) {
                    val seconds = (b.time - a.time).toDouble(DurationUnit.SECONDS)
                    if (seconds <= 0.0) continue
                    val hop = Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude)
                    if (hop / seconds < workout.type.movingSpeedThreshold) stationary += hop
                }
            }

            val gaps = segments.flatMap { seg ->
                seg.points.zipWithNext { a, b -> (b.time - a.time).toDouble(DurationUnit.SECONDS) }
            }
            val cadence = gaps.filter { it > 0 }.percentile(50.0).takeIf { !it.isNaN() } ?: 1.0

            // The rider's own normal pace, taken from the ordinary hops only, so a gap cannot
            // define the baseline it is being judged against.
            val normalSpeeds = segments.flatMap { seg ->
                seg.points.zipWithNext().mapNotNull { (a, b) ->
                    val dt = (b.time - a.time).toDouble(DurationUnit.SECONDS)
                    if (dt <= 0 || dt > 20.0) {
                        null
                    } else {
                        Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude) / dt
                    }
                }
            }.filter { it > workout.type.movingSpeedThreshold }
            val normalSpeed = normalSpeeds.percentile(50.0).takeIf { !it.isNaN() && it > 0 } ?: 1.0
            val bridged = segments.flatMap { seg ->
                seg.points.zipWithNext().mapNotNull { (a, b) ->
                    val dt = (b.time - a.time).toDouble(DurationUnit.SECONDS)
                    if (dt <= 20.0) return@mapNotNull null
                    val line = Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude)
                    Triple(dt, line, line / (dt * normalSpeed))
                }
            }
            var longHopDistance = 0.0
            for (segment in segments) {
                for ((a, b) in segment.points.zipWithNext()) {
                    if ((b.time - a.time).toDouble(DurationUnit.SECONDS) > 30.0) {
                        longHopDistance += Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude)
                    }
                }
            }

            Comparison(
                key = workout.key,
                type = workout.type,
                points = segments.sumOf { it.points.size },
                segments = segments.size,
                sourceDistance = sourceDistance,
                rawDistance = raw.distance,
                filteredDistance = clean.distance,
                sourceMoving = summary.movingTime?.toDouble(DurationUnit.SECONDS) ?: 0.0,
                rawMoving = raw.movingTime.toDouble(DurationUnit.SECONDS),
                filteredMoving = clean.movingTime.toDouble(DurationUnit.SECONDS),
                rawMaxSpeed = raw.maxSpeed,
                filteredMaxSpeed = clean.maxSpeed,
                pointsDropped = segments.sumOf { it.points.size } - filtered.sumOf { it.points.size },
                trackSpan = span,
                sourceElapsed = summary.elapsedTime?.toDouble(DurationUnit.SECONDS) ?: 0.0,
                stationaryDistanceShare = if (raw.distance > 0) stationary / raw.distance else 0.0,
                maxGap = gaps.maxOrNull() ?: 0.0,
                medianCadence = cadence,
                unguardedMaxSpeed = segments.maxOf { seg ->
                    seg.points.zipWithNext().maxOfOrNull { (a, b) ->
                        val dt = (b.time - a.time).toDouble(DurationUnit.SECONDS)
                        if (dt <= 0) 0.0 else Geo.haversine(a.latitude, a.longitude, b.latitude, b.longitude) / dt
                    } ?: 0.0
                },
                maxSpeedAfterSplit = Statistics.maxSpeed(splitOnGaps(segments, 20.0), workout.type),
                bridgedGaps = bridged,
                combinedErrors = gapThresholds.associateWith { seconds ->
                    val despiked = Filters.default(workout.type).apply(segments)
                    val distance = Statistics.distance(splitOnGaps(despiked, seconds.toDouble()), workout.type, Duration.INFINITE)
                    (distance - sourceDistance) / sourceDistance * 100.0
                },
                adaptiveSplitErrors = cadenceMultiples.associateWith { multiple ->
                    // Floored so a 1 Hz track is not chopped at every 6 s traffic light.
                    val threshold = maxOf(cadence * multiple, 15.0)
                    val distance = Statistics.distance(splitOnGaps(segments, threshold), workout.type, Duration.INFINITE)
                    (distance - sourceDistance) / sourceDistance * 100.0
                },
                distanceInLongHops = longHopDistance,
                pauseErrors = pauseThresholds.associateWith { seconds ->
                    val distance = Statistics.distance(segments, workout.type, seconds.seconds)
                    (distance - sourceDistance) / sourceDistance * 100.0
                },
                unpausedDistance = Statistics.distance(segments, workout.type, Duration.INFINITE),
                gapSplitErrors = gapThresholds.associateWith { seconds ->
                    val resegmented = splitOnGaps(segments, seconds.toDouble())
                    val distance = Statistics.distance(resegmented, workout.type, Duration.INFINITE)
                    (distance - sourceDistance) / sourceDistance * 100.0
                },
                smoothedErrors = smoothingWindows.associateWith { window ->
                    val smoothed = Filters.smoothed(workout.type, window = window).apply(segments)
                    val distance = Statistics.distance(smoothed, workout.type, Duration.INFINITE)
                    (distance - sourceDistance) / sourceDistance * 100.0
                },
            )
        }.toList()
    }
}

/**
 * Re-segments a track wherever the fixes pause for longer than [seconds], renumbering as it goes.
 *
 * This is what the producer should have written. It only *selects* how points are grouped and never
 * moves or discards one, so it stays on the right side of "raw points are immutable and sacred" —
 * the grouping is a derived view, exactly like every other statistic.
 */
internal fun splitOnGaps(segments: List<Segment>, seconds: Double): List<Segment> {
    val out = mutableListOf<Segment>()
    var next = 0
    for (segment in segments) {
        var current = mutableListOf(segment.points.first())
        for ((a, b) in segment.points.zipWithNext()) {
            if ((b.time - a.time).toDouble(DurationUnit.SECONDS) > seconds) {
                out.add(Segment(index = next++, points = current))
                current = mutableListOf(b)
            } else {
                current.add(b)
            }
        }
        out.add(Segment(index = next++, points = current))
    }
    return out.filter { it.points.size > 1 }
}

/**
 * Percentiles over a sample, by nearest rank. Small helper rather than a dependency: the sample is
 * a few hundred doubles and this is a report, not a statistics package.
 */
internal fun List<Double>.percentile(p: Double): Double {
    if (isEmpty()) return Double.NaN
    val sorted = sorted()
    val rank = ((p / 100.0) * sorted.size).toInt().coerceIn(0, sorted.size - 1)
    return sorted[rank]
}

/** Share of the sample whose absolute value is within [tolerance] percent. */
internal fun List<Double>.withinPercent(tolerance: Double): Int = count { abs(it) <= tolerance }
