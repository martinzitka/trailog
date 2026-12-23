# 26. A pause inside a segment adds no distance

Date: 2026-12-23

## Status

Accepted. Amends [ADR 0009](0009-in-service-gps-gaps-bridged-not-split.md): a gap inside a segment
is still bridged, unless it is a pause.

## Context

M2.2 requires imported statistics to match Sports Tracker's within CLAUDE.md's tolerances. Over
the whole history, 1,406 workouts with a track across five activity types, only 1,040 were within
1% on distance: 39 of 203 walks and 17 of 48 hikes. Almost all the misses measured **long**.

Sports Tracker writes each workout as a single `<trkseg>`. Every stop is a gap inside one segment,
and summing hops counts the straight line from where the user stopped to where they set off again.
`importer stats` found 22,150 such gaps longer than 20 s. 93% of them had a straight line under a
quarter of the user's normal pace: the user was standing still.

ADR 0009 decided that a gap inside a segment is bridged, because a rider who loses signal in a
tunnel kept moving, and the straight line is the closest thing to the truth. That is still right
for a tunnel. A stop and a tunnel look identical in a file except for one thing: how fast the
straight line across the gap is.

Two shapes were measured:

1. **Break the segment at a slow gap.** This fixes distance, but it restarts elevation smoothing
   at every stop. Walks' elevation gain moved by a median of 9% (p90 26%) and MTB rides' by 2%
   (p90 9%), for no physical reason: someone standing still is at the same altitude before and
   after.
2. **Leave the segment whole, and give a slow gap no distance.** Distance improves exactly as in
   (1). Elevation, moving time and the charts are unchanged.

## Decision

**A hop between consecutive fixes in the same segment contributes no distance when it is a pause.**
A hop is a pause when both of these hold:

- it spans more than `Pauses.MIN_PAUSE`, 20 s; and
- its straight line implies a speed below the activity type's `movingSpeedThreshold`.

Every other hop counts its full length. A gap the user kept moving through is bridged, as ADR 0009
says.

`Pauses.hopDistance` is the single definition of how far a hop goes. `Statistics` (distance and
splits), `TrackProfile` (the chart x-axis) and `TrackIndex` (linking the charts to the map) all use
it, so a total, a split and a chart cannot disagree. The segment is not broken. Raw points and
their stored segment index are untouched; this is a rule about which hops count, so it is a
recomputable view like every other statistic.

**Why 20 s.** `MIN_PAUSE` must sit well above any source's normal interval between fixes. Below
that, an ordinary hop of a slow walker or a steep climb could qualify, and real distance would be
lost. The sparsest recorder in the history writes a fix every 10 s, so 20 s is twice that. A 10 s
threshold scored slightly better against Sports Tracker: 20 more MTB rides within 1%. It was
rejected because it sits exactly on that cadence and already pushed one previously-correct ride
out of tolerance.

**Why the moving threshold, not a multiple of it.** A line slower than the moving threshold is
standing still by Trailog's own definition, which is the definition moving time already uses. At
2× and 3× the threshold, the rule started to remove distance from walks that Sports Tracker had
counted and that were within 1% before.

**Stored statistics are rebuilt.** `Statistics.ALGORITHM_VERSION` is now 2. Each `activity_stats`
row records the version that computed it, added by migration 3 → 4 with a default of 1. On startup
the app rebuilds every row older than the current version. Before this, nothing ever called
`recomputeAll`, so an improvement to the statistics would never have reached activities already
recorded.

## Evidence

Distance within 1% of Sports Tracker, before and after (`importer stats`, 1,406 workouts):

| Type | Before | After | Previously within 1%, still within |
|---|---|---|---|
| Running | 330/340 | 334/340 | 330/330 |
| Cycling | 172/183 | 176/183 | 172/172 |
| Mountain biking | 482/632 | 577/632 | 482/482 |
| Walking | 39/203 | 83/203 | 30/39 |
| Hiking | 17/48 | 11/48 | 8/17 |
| All | 1,040/1,406 | 1,181/1,406 | |

- 156 km of 36,807 km is no longer counted (0.42%).
- Moving time and elevation are unchanged by construction.
- The reference fixtures move by 0 m (`ride_reference.gpx`, recorded by Trailog) and −10 m
  (`sportstracker_reference.gpx`, −0.03%).

## Consequences

- Bike and run distances meet the 1% tolerance on 92–98% of the history. No bike or run that met
  it before has stopped meeting it.
- **Walks and hikes still mostly miss the tolerance, and this rule is not the fix for them.** After
  it, 102 walks still measure more than 1% long. That residue is something else, most likely GPS
  jitter accumulating at walking pace. Hikes get closer on average (median error 4.1% to 2.0%) but
  fewer land within 1%: some now measure short. That suggests Sports Tracker counts some slow
  stretches this rule leaves out. Matching another app's figure is not the same as being right,
  and the rule rests on what the gaps are, not on whose total it reproduces. Walking accuracy is a
  separate investigation.
- A future change to any statistic bumps `ALGORITHM_VERSION` and reports before/after deltas. The
  rebuild then happens on its own.
