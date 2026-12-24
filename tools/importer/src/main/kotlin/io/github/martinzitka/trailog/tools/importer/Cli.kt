package io.github.martinzitka.trailog.tools.importer

import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.stats.Pauses
import java.io.File
import java.io.OutputStream
import kotlin.math.abs

/**
 * The Sports Tracker migration's second half: turns the scraper's output into a Trailog-canonical
 * archive the app can import.
 *
 * ```
 * build  --export <dir> --out <zip>   write the archive
 * report --export <dir>               same work, no output file — what *would* be written
 * ```
 *
 * `report` exists because the type mapping is hand-written and a run can be thousands of workouts
 * long. It
 * answers "did every id resolve, and how many rides lost their track" before anything is produced,
 * which is far cheaper than reading a zip afterwards.
 *
 * Nothing here reaches the network. The scraper already did that (M2.1); this reads local files and
 * writes one local file. No coordinate is ever printed — the report deals in counts.
 */
fun main(args: Array<String>) {
    val command = args.firstOrNull()
    try {
        when (command) {
            "build" -> build(args)
            "report" -> report(args)
            "stats" -> stats(args)
            "--help", "-h", null -> println(USAGE)
            else -> {
                System.err.println("unknown command: $command")
                println(USAGE)
                kotlin.system.exitProcess(2)
            }
        }
    } catch (e: IllegalArgumentException) {
        // Thrown by the mapping reader for a typo in a hand-written file, among others. The
        // message names the file and line; a stack trace would only bury it.
        System.err.println("error: ${e.message}")
        kotlin.system.exitProcess(1)
    }
}

private fun build(args: Array<String>) {
    val exportDir = File(args.flagOrFail("--export"))
    val out = File(args.flagOrFail("--out"))
    val source = ExportSource.open(exportDir)

    println("Reading ${source.describe()}")
    out.parentFile?.mkdirs()

    var lastTick = 0
    val report = out.outputStream().use { sink ->
        ImportArchive.write(sink, source.workouts()) { done ->
            if (done - lastTick >= 100) {
                lastTick = done
                println("  $done…")
            }
        }
    }

    println()
    println("Wrote ${report.written} activities to ${out.path} (${out.length() / 1024} KiB)")
    printReport(report)
}

private fun report(args: Array<String>) {
    val source = ExportSource.open(File(args.flagOrFail("--export")))
    println("Reading ${source.describe()}")
    // Same pipeline, discarded output: a dry run that disagreed with the real one would be worse
    // than no dry run at all.
    val report = ImportArchive.write(OutputStream.nullOutputStream(), source.workouts())
    println()
    println("Would write ${report.written} activities")
    printReport(report)
}

private fun printReport(report: ArchiveReport) {
    println("  track points     ${report.totalPoints}")
    println("  sensor samples   ${report.totalSamples} across ${report.withSamples} activities")
    println("  no usable track  ${report.trackless} (summary kept in the activity's notes)")
    println("  type overrides   ${report.overridden}")
    println()
    println("  By activity type:")
    for ((type, count) in report.byType.entries.sortedByDescending { it.value }) {
        println("    %-22s %d".format(type, count))
    }
    if (report.unmappedActivityIds.isNotEmpty()) {
        println()
        println("  UNMAPPED Sports Tracker ids — these became OTHER:")
        for ((id, count) in report.unmappedActivityIds.entries.sortedByDescending { it.value }) {
            println("    id %-8s %d workout(s)".format(id, count))
        }
        println("  Add them to activity-types.tsv and re-run before importing. Importing skips")
        println("  activities the app already holds, so it will not retype them: fix those on")
        println("  the activity's detail screen, or delete them in the app and import again.")
    }
}

/**
 * Compare Trailog's recomputed statistics against the source app's own figures.
 *
 * `--types` defaults to the three the developer records cleanly and compares most often. It is a
 * flag rather than a constant because the reference is only as good as the source recording: a walk
 * left running through the drive home is not evidence about Trailog's distance, and averaging it in
 * would hide a real regression behind someone's forgotten stop button.
 */
private fun stats(args: Array<String>) {
    val exportDir = File(args.flagOrFail("--export"))
    val types = (args.flag("--types") ?: "CYCLING,MOUNTAIN_BIKING,RUNNING")
        .split(",")
        .map { it.trim().uppercase() }
        .filter { it.isNotEmpty() }
        .map { name ->
            ActivityType.entries.firstOrNull { it.name == name }
                ?: throw IllegalArgumentException("unknown activity type: $name")
        }
        .toSet()

    println("Comparing ${types.joinToString(", ") { it.name }} against the source's own figures")
    println()
    val windows = listOf(3, 5, 7, 9, 11, 15)
    val gapThresholds = listOf(10, 20, 30, 60, 120, 300)
    val cadenceMultiples = listOf(3, 5, 10, 20, 40)
    val pauseThresholds = listOf(10, 20, 30, 60)
    val rows = Diagnostics.compare(exportDir, types, windows, gapThresholds, cadenceMultiples, pauseThresholds)
    if (rows.isEmpty()) {
        println("No comparable workouts — nothing with both a track and a source distance.")
        return
    }

    printMaxSpeedDelta(rows)
    printAccuracy(rows)
    printFilterEffect(rows)
    printOutlierAnatomy(rows)
    printSmoothingSweep(rows, windows)
    printGapSweep(rows, gapThresholds)
    printAdaptiveSweep(rows, cadenceMultiples)
    printGapCharacter(rows)
    printPauseEffect(rows, pauseThresholds)
    printWorst(rows)
}

/**
 * What [io.github.martinzitka.trailog.core.stats.Pauses] does to distance: before (every hop
 * counted) against the threshold actually in use, plus the other thresholds that were considered.
 * CLAUDE.md requires a change to a statistic to be reported as a before/after delta.
 */
private fun printPauseEffect(rows: List<Diagnostics.Comparison>, thresholds: List<Int>) {
    println("PAUSE RULE — no distance for a hop > N s slower than the type's moving threshold")
    println("  (in use: N = ${Pauses.MIN_PAUSE.inWholeSeconds} s; moving time and elevation are unchanged by construction)")
    println("  %-18s %-7s %9s %9s %10s %11s %11s".format(
        "type", "gap >", "median|e|", "p90|e|", "within 1%", "clean kept", "long/short",
    ))
    for (type in rows.map { it.type }.distinct()) {
        val group = rows.filter { it.type == type }
        val before = group.map { it.unpausedDistanceError }
        val clean = group.filter { abs(it.unpausedDistanceError) <= 1.0 }
        println("  %-18s %-7s %8.2f%% %8.2f%% %5d/%-4d %11s %5d/%-5d".format(
            type.name, "before",
            before.map { abs(it) }.percentile(50.0), before.map { abs(it) }.percentile(90.0),
            before.withinPercent(1.0), group.size, "-",
            before.count { it > 1.0 }, before.count { it < -1.0 },
        ))
        for (seconds in thresholds) {
            val errors = group.mapNotNull { it.pauseErrors[seconds] }
            val keptClean = clean.count { abs(it.pauseErrors[seconds] ?: 99.0) <= 1.0 }
            println("  %-18s %-7s %8.2f%% %8.2f%% %5d/%-4d %5d/%-5d %5d/%-5d".format(
                "", "${seconds}s",
                errors.map { abs(it) }.percentile(50.0), errors.map { abs(it) }.percentile(90.0),
                errors.withinPercent(1.0), errors.size, keptClean, clean.size,
                errors.count { it > 1.0 }, errors.count { it < -1.0 },
            ))
        }
    }
    val total = rows.sumOf { it.unpausedDistance }
    val removed = total - rows.sumOf { it.rawDistance }
    println("  distance no longer counted across all ${rows.size} tracks: %.1f km of %.0f km (%.2f%%)".format(
        removed / 1000.0, total / 1000.0, if (total > 0) removed / total * 100 else 0.0,
    ))
    println()
}

/**
 * Before/after for the max-speed change: what refusing implausible hops actually did to stored
 * figures. CLAUDE.md requires a statistics change to be reported as deltas over real tracks.
 */
private fun printMaxSpeedDelta(rows: List<Diagnostics.Comparison>) {
    val changed = rows.filter { it.unguardedMaxSpeed != it.rawMaxSpeed }
    println("MAX SPEED — before and after refusing physically impossible hops")
    println("  tracks whose max speed changed at all:   ${changed.size} of ${rows.size}")
    println("  tracks left with an impossible figure:   ${rows.count { it.rawMaxSpeed > it.type.maxPlausibleSpeed }}")
    if (changed.isNotEmpty()) {
        val worst = changed.maxBy { it.unguardedMaxSpeed }
        println("  worst case: %.1f m/s (%.0f km/h) -> %.1f m/s (%.0f km/h)  [%s]".format(
            worst.unguardedMaxSpeed, worst.unguardedMaxSpeed * 3.6,
            worst.rawMaxSpeed, worst.rawMaxSpeed * 3.6, worst.type.name,
        ))
        println("  median change among those:  %.1f m/s -> %.1f m/s".format(
            changed.map { it.unguardedMaxSpeed }.percentile(50.0),
            changed.map { it.rawMaxSpeed }.percentile(50.0),
        ))
    }
    println("  distance, moving time and elevation are untouched by this change.")
    println()
}

private fun printAccuracy(rows: List<Diagnostics.Comparison>) {
    println("DISTANCE — recomputed vs source, %% error (tolerance 1%%, CLAUDE.md)".format())
    println("  %-22s %5s %8s %8s %8s %9s".format("type", "n", "median", "p90", "worst", "within 1%"))
    for (type in rows.map { it.type }.distinct()) {
        val group = rows.filter { it.type == type }
        val errors = group.map { it.rawDistanceError }
        println(
            "  %-22s %5d %+7.2f%% %+7.2f%% %+7.1f%% %5d/%-4d".format(
                type.name, group.size,
                errors.map { abs(it) }.percentile(50.0),
                errors.map { abs(it) }.percentile(90.0),
                errors.maxByOrNull { abs(it) } ?: 0.0,
                errors.withinPercent(1.0), group.size,
            ),
        )
    }
    val all = rows.map { it.rawDistanceError }
    println("  %-22s %5d %+7.2f%% %+7.2f%% %+7.1f%% %5d/%-4d".format(
        "ALL", rows.size,
        all.map { abs(it) }.percentile(50.0), all.map { abs(it) }.percentile(90.0),
        all.maxByOrNull { abs(it) } ?: 0.0, all.withinPercent(1.0), rows.size,
    ))

    println()
    println("MOVING TIME — recomputed vs source, % error (tolerance 2%)")
    println("  %-22s %5s %8s %8s %9s".format("type", "n", "median", "p90", "within 2%"))
    for (type in rows.map { it.type }.distinct()) {
        val group = rows.filter { it.type == type }.filter { it.sourceMoving > 0 }
        if (group.isEmpty()) continue
        val errors = group.map { it.rawMovingError }
        println(
            "  %-22s %5d %+7.2f%% %+7.2f%% %5d/%-4d".format(
                type.name, group.size,
                errors.map { abs(it) }.percentile(50.0), errors.map { abs(it) }.percentile(90.0),
                errors.withinPercent(2.0), group.size,
            ),
        )
    }
    println()
}

/**
 * What [io.github.martinzitka.trailog.core.filter.Filters.default] *would* do. Nothing in the app
 * calls it today, so every figure above is computed over raw points — including for recorded
 * activities. These columns are the evidence for whether wiring it in would help or hurt.
 */
private fun printFilterEffect(rows: List<Diagnostics.Comparison>) {
    println("IF THE DEFAULT FILTER CHAIN WERE APPLIED")
    println("  %-22s %9s %9s %8s %9s".format("type", "median|e|", "→ filtered", "dropped", "within 1%"))
    for (type in rows.map { it.type }.distinct()) {
        val group = rows.filter { it.type == type }
        println(
            "  %-22s %8.2f%% %8.2f%% %7d %5d/%-4d".format(
                type.name,
                group.map { abs(it.rawDistanceError) }.percentile(50.0),
                group.map { abs(it.filteredDistanceError) }.percentile(50.0),
                group.sumOf { it.pointsDropped },
                group.map { it.filteredDistanceError }.withinPercent(1.0),
                group.size,
            ),
        )
    }
    val madeWorse = rows.count { abs(it.filteredDistanceError) > abs(it.rawDistanceError) + 0.01 }
    val madeBetter = rows.count { abs(it.filteredDistanceError) < abs(it.rawDistanceError) - 0.01 }
    println("  filtering improves $madeBetter, worsens $madeWorse, leaves ${rows.size - madeBetter - madeWorse} unchanged")
    println()

    val implausible = rows.filter { it.rawMaxSpeed > it.type.maxPlausibleSpeed }
    val stillImplausible = rows.filter { it.maxSpeedAfterSplit > it.type.maxPlausibleSpeed }
    println("  tracks whose RAW max speed exceeds the type's plausible ceiling: ${implausible.size}")
    println("  ...still implausible after a 20 s gap split, no speed filter:    ${stillImplausible.size}")
    if (implausible.isNotEmpty()) {
        val worst = implausible.maxBy { it.rawMaxSpeed }
        println("    worst: %s %.1f m/s (%.0f km/h), ceiling %.1f m/s".format(
            worst.type.name, worst.rawMaxSpeed, worst.rawMaxSpeed * 3.6, worst.type.maxPlausibleSpeed,
        ))
    }
    println()
}

/**
 * What splitting the track at unmarked recording gaps would buy.
 *
 * Sports Tracker writes one `<trkseg>` for an entire ride, so every pause — a signal blackout, a
 * lunch stop, a tunnel — is invisible to segment-aware statistics, and the straight line across it
 * is billed as distance travelled. No speed filter can catch it: 3 km over 300 s is 10 m/s, which
 * is an entirely plausible bike speed.
 */
private fun printGapSweep(rows: List<Diagnostics.Comparison>, thresholds: List<Int>) {
    println("GAP-SPLIT SWEEP — new segment wherever the fixes pause longer than N seconds")
    println("  %-10s %10s %10s %12s %12s".format("gap >", "median|e|", "p90|e|", "within 1%", "of which clean"))
    val clean = rows.filter { abs(it.rawDistanceError) <= 1.0 }
    println("  %-10s %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
        "never",
        rows.map { abs(it.rawDistanceError) }.percentile(50.0),
        rows.map { abs(it.rawDistanceError) }.percentile(90.0),
        rows.map { it.rawDistanceError }.withinPercent(1.0), rows.size, clean.size, clean.size,
    ))
    for (seconds in thresholds) {
        val errors = rows.mapNotNull { it.gapSplitErrors[seconds] }
        val stillClean = clean.count { abs(it.gapSplitErrors[seconds] ?: 0.0) <= 1.0 }
        println("  %-10s %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
            "${seconds}s",
            errors.map { abs(it) }.percentile(50.0), errors.map { abs(it) }.percentile(90.0),
            errors.withinPercent(1.0), errors.size, stillClean, clean.size,
        ))
    }
    println()

    val unexplained = rows.filter { row ->
        abs(row.rawDistanceError) > 1.0 &&
            row.rawMaxSpeed <= row.type.maxPlausibleSpeed &&
            !row.truncated && row.points >= 10
    }
    println("  Of the ${unexplained.size} otherwise-unexplained outliers:")
    println("    median longest gap:                %.0f s".format(
        unexplained.map { it.maxGap }.percentile(50.0),
    ))
    println("    median share of distance in hops >30 s: %.1f%%".format(
        unexplained.map { if (it.rawDistance > 0) it.distanceInLongHops / it.rawDistance * 100 else 0.0 }
            .percentile(50.0),
    ))
    for (seconds in thresholds) {
        val fixed = unexplained.count { abs(it.gapSplitErrors[seconds] ?: 99.0) <= 1.0 }
        println("    brought inside 1%% by a %3ds split:  %d/%d".format(seconds, fixed, unexplained.size))
    }
    println("  For comparison, the same figures across ALL tracks:")
    println("    median longest gap:                %.0f s".format(rows.map { it.maxGap }.percentile(50.0)))
    println()
}

/**
 * What the bridged gaps actually *are* — the question that decides whether splitting them is
 * honest or merely flattering.
 *
 * Matching another app's figures is not accuracy. A gap where the rider stood still and one where
 * they kept riding through a tunnel look identical in the file and deserve opposite treatment, so
 * the decision has to rest on what the gaps are, not on whose total they reproduce.
 */
private fun printGapCharacter(rows: List<Diagnostics.Comparison>) {
    val gaps = rows.flatMap { it.bridgedGaps }
    if (gaps.isEmpty()) return
    println("CHARACTER OF THE BRIDGED GAPS (>20 s) — ${gaps.size} of them across ${rows.size} tracks")

    val stationary = gaps.filter { it.third < 0.25 }
    val kept = gaps.filter { it.third >= 0.25 && it.third <= 1.25 }
    val faster = gaps.filter { it.third > 1.25 }
    val total = gaps.sumOf { it.second }

    fun line(label: String, group: List<Triple<Double, Double, Double>>) {
        println("  %-34s %6d gaps  %8.1f km bridged  %5.1f%% of it".format(
            label, group.size, group.sumOf { it.second } / 1000.0,
            if (total > 0) group.sumOf { it.second } / total * 100 else 0.0,
        ))
    }
    line("barely moved (<0.25x own pace)", stationary)
    line("kept going at own pace (0.25-1.25x)", kept)
    line("moved FASTER than own pace (>1.25x)", faster)
    println()
    val rideTotal = rows.sumOf { it.sourceDistance }
    println("  total straight-line distance bridged across all gaps: %.0f km".format(total / 1000.0))
    println("  ...against %.0f km of riding in these %d tracks — %.2f%% of the whole".format(
        rideTotal / 1000.0, rows.size, if (rideTotal > 0) total / rideTotal * 100 else 0.0,
    ))
    println("  median gap duration: %.0f s      p90: %.0f s".format(
        gaps.map { it.first }.percentile(50.0), gaps.map { it.first }.percentile(90.0),
    ))
    println("  Splitting DISCARDS the middle group — distance probably really travelled.")
    println("  Splitting is unambiguously right for the third: that is not riding.")
    println()
}

/**
 * The same split, but with the threshold scaled to each track's own sampling cadence.
 *
 * This is the rule worth adopting if it wins: it needs no per-source configuration and it survives
 * a recorder whose cadence changes, which a decade of exported history certainly contains.
 */
private fun printAdaptiveSweep(rows: List<Diagnostics.Comparison>, multiples: List<Int>) {
    println("ADAPTIVE GAP SPLIT — new segment when a pause exceeds N x the track's own cadence")
    println("  (floored at 15 s, so a 1 Hz track is not chopped at every traffic light)")
    println("  %-10s %10s %10s %12s %12s".format("N x", "median|e|", "p90|e|", "within 1%", "of which clean"))
    val clean = rows.filter { abs(it.rawDistanceError) <= 1.0 }
    for (multiple in multiples) {
        val errors = rows.mapNotNull { it.adaptiveSplitErrors[multiple] }
        val stillClean = clean.count { abs(it.adaptiveSplitErrors[multiple] ?: 0.0) <= 1.0 }
        println("  %-10d %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
            multiple,
            errors.map { abs(it) }.percentile(50.0), errors.map { abs(it) }.percentile(90.0),
            errors.withinPercent(1.0), errors.size, stillClean, clean.size,
        ))
    }
    println()
    println("BOTH REMEDIES TOGETHER — spike rejection, then a gap split")
    println("  %-10s %10s %10s %12s %12s".format("gap >", "median|e|", "p90|e|", "within 1%", "of which clean"))
    val cleanRows = rows.filter { abs(it.rawDistanceError) <= 1.0 }
    for (seconds in listOf(10, 20, 30, 60)) {
        val errors = rows.mapNotNull { it.combinedErrors[seconds] }
        val stillClean = cleanRows.count { abs(it.combinedErrors[seconds] ?: 0.0) <= 1.0 }
        println("  %-10s %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
            "${seconds}s",
            errors.map { abs(it) }.percentile(50.0), errors.map { abs(it) }.percentile(90.0),
            errors.withinPercent(1.0), errors.size, stillClean, cleanRows.size,
        ))
    }
    println()
    println("  median source cadence: %.1f s   (p90 %.1f s)".format(
        rows.map { it.medianCadence }.percentile(50.0), rows.map { it.medianCadence }.percentile(90.0),
    ))
    println()
}

/**
 * What position smoothing would buy, per window width.
 *
 * `Filters.smoothed`'s window is provisional and has never been tuned, because until this import
 * existed the fixture set held no genuinely noisy track. It does now, so the window can be chosen
 * from evidence instead of taste. Watch both columns: a window wide enough to fix the noisy tracks
 * can start cutting corners on the clean ones, and the clean ones are the majority.
 */
private fun printSmoothingSweep(rows: List<Diagnostics.Comparison>, windows: List<Int>) {
    println("POSITION SMOOTHING SWEEP — default chain + PositionSmoother(window)")
    println("  %-10s %10s %10s %12s %12s".format("window", "median|e|", "p90|e|", "within 1%", "of which clean"))
    val clean = rows.filter { abs(it.rawDistanceError) <= 1.0 }
    println("  %-10s %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
        "none(raw)",
        rows.map { abs(it.rawDistanceError) }.percentile(50.0),
        rows.map { abs(it.rawDistanceError) }.percentile(90.0),
        rows.map { it.rawDistanceError }.withinPercent(1.0), rows.size,
        clean.size, clean.size,
    ))
    for (window in windows) {
        val errors = rows.mapNotNull { it.smoothedErrors[window] }
        val stillClean = clean.count { abs(it.smoothedErrors[window] ?: 0.0) <= 1.0 }
        println("  %-10d %9.2f%% %9.2f%% %7d/%-4d %7d/%-4d".format(
            window,
            errors.map { abs(it) }.percentile(50.0),
            errors.map { abs(it) }.percentile(90.0),
            errors.withinPercent(1.0), errors.size,
            stillClean, clean.size,
        ))
    }
    println()
}

/**
 * Why the outliers are outliers — the only question that matters before changing an algorithm.
 *
 * A track Trailog disagrees with is not automatically Trailog being wrong. The source's own figures
 * are sometimes wrong, and an export is sometimes incomplete. Separating those from genuine
 * over-measurement is what stops a tuning session from chasing someone else's bug.
 */
private fun printOutlierAnatomy(rows: List<Diagnostics.Comparison>) {
    val outliers = rows.filter { abs(it.rawDistanceError) > 1.0 }
    println("OUTLIER ANATOMY — the ${outliers.size} tracks outside the 1% tolerance")

    val truncated = outliers.filter { it.truncated }
    val degenerate = outliers.filter { it.points < 10 }
    val spikes = outliers.filter { it.rawMaxSpeed > it.type.maxPlausibleSpeed && it !in truncated }
    val wander = outliers.filter {
        it.stationaryDistanceShare > 0.15 && it !in truncated && it !in spikes
    }
    val unexplained = outliers.filter {
        it !in truncated && it !in degenerate && it !in spikes && it !in wander
    }

    println("  %-46s %4d".format("GPX covers <90% of source elapsed (partial export)", truncated.size))
    println("  %-46s %4d".format("fewer than 10 points in the whole track", degenerate.size))
    println("  %-46s %4d".format("implausible speed spike (filterable today)", spikes.size))
    println("  %-46s %4d".format(">15% of distance accrued while stationary", wander.size))
    println("  %-46s %4d".format("none of the above — needs a human", unexplained.size))
    println()

    val overshoot = outliers.count { it.rawDistanceError > 0 }
    println("  direction: $overshoot measure LONG, ${outliers.size - overshoot} measure SHORT")
    println("  median stationary-distance share, all tracks:  %.1f%%".format(
        rows.map { it.stationaryDistanceShare * 100 }.percentile(50.0),
    ))
    println("  median stationary-distance share, outliers:    %.1f%%".format(
        outliers.map { it.stationaryDistanceShare * 100 }.percentile(50.0),
    ))
    println()
}

/** The tracks worth looking at by hand. Keys are opaque ids, not titles — nothing personal. */
private fun printWorst(rows: List<Diagnostics.Comparison>) {
    // What is left once BOTH known remedies are applied: spike rejection and a gap split.
    val residual = rows.filter { row ->
        val split = row.gapSplitErrors[20] ?: row.rawDistanceError
        abs(split) > 1.0 && abs(row.filteredDistanceError) > 1.0
    }
    println("STILL WRONG after spike rejection AND a 20 s gap split: ${residual.size} of ${rows.size}")
    println("  %-14s %-16s %6s %9s %9s %9s %7s %5s".format(
        "key", "type", "pts", "raw err", "filt err", "split err", "maxSpd", "cover",
    ))
    for (row in residual.sortedByDescending { abs(it.rawDistanceError) }.take(15)) {
        val coverage = if (row.sourceElapsed > 0) row.trackSpan / row.sourceElapsed * 100 else 0.0
        println(
            "  %-14s %-16s %6d %+8.2f%% %+8.2f%% %+8.2f%% %6.1f %4.0f%%".format(
                row.key.take(14), row.type.name, row.points,
                row.rawDistanceError, row.filteredDistanceError,
                row.gapSplitErrors[20] ?: Double.NaN, row.rawMaxSpeed, coverage,
            ),
        )
    }
    println()
    val short = residual.count { it.rawDistanceError < 0 }
    println("  of those, $short measure SHORT (suspect the export, not the algorithm)")
    println("  and ${residual.count { it.truncated }} have a GPX covering <90% of source elapsed time")
}

private fun Array<String>.flag(name: String): String? {
    val index = indexOf(name)
    return if (index >= 0 && index + 1 < size) this[index + 1] else null
}

private fun Array<String>.flagOrFail(name: String): String {
    val index = indexOf(name)
    require(index >= 0 && index + 1 < size) { "missing $name\n\n$USAGE" }
    return this[index + 1]
}

private val USAGE = """
    Trailog import tool — Sports Tracker export -> Trailog archive

      build  --export <dir> --out <archive.zip>
      report --export <dir>
      stats  --export <dir> [--types CYCLING,MOUNTAIN_BIKING,RUNNING]

    <dir> is the scraper's output directory, holding:
      gpx/<workoutKey>.gpx    the exported tracks
      workouts.json           the workout list (the only record for track-less workouts)
      activity-types.tsv      this account's activityId -> Trailog type mapping
      type-overrides.tsv      per-workout corrections (optional)

    The archive is a zip of GPX, the same shape the app's own export writes, so importing it
    and restoring a backup are the same operation. Activity ids are derived from the Sports
    Tracker key, so importing a rebuilt archive skips activities the app already holds rather
    than duplicating them. It never updates them: correct an already-imported activity in the
    app, or delete it there and import again.
""".trimIndent()
