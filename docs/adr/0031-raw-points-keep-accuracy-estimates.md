# 31. Raw points keep the OS's accuracy estimates for altitude, speed and bearing

Date: 2026-12-24

## Status

Accepted

## Context

A raw point has carried one accuracy figure since M1.3: the horizontal accuracy radius. Android
reports three more per fix, from API 26 (the app's minimum): `verticalAccuracyMeters`,
`speedAccuracyMetersPerSecond` and `bearingAccuracyDegrees`. Until now they were dropped on
arrival.

The vertical one matters. In a device test, a stationary phone without a barometer recorded about
70 m of elevation gain and no loss, because the GPS altitude converged for minutes after a cold
fix. The horizontal accuracy did not show it. The vertical estimate is the signal an elevation
filter needs to discount those fixes. The speed estimate serves the same purpose for moving-time
detection, which drifts on a stationary phone too.

Raw points are immutable (CLAUDE.md), so a value not stored at recording time is lost for good.
M3.3 is about to fix the raw-point sync format and the server's copy of it. Adding fields after
that means a second migration on both sides and a sync format change.

## Decision

- `RawPoint` in `:core` gains `verticalAccuracy` (metres), `speedAccuracy` (metres per second)
  and `bearingAccuracy` (degrees). All are nullable and null when the OS did not report one.
- The app stores them in three nullable `raw_points` columns (Room version 5, migration 4 → 5).
  The server stores them in three nullable `raw_points` columns (Flyway `V4`).
- GPX writes them as Trailog extensions, `verticalAccuracy`, `speedAccuracy` and
  `bearingAccuracy`, in the existing `urn:trailog:gpx:v1` namespace (ADR 0005). This is additive:
  older readers ignore elements they do not know, so the namespace version stays.
- Nothing uses them yet. No statistic changes, and no cached statistic is invalidated.

## Consequences

- Fixes recorded before this change read all three as null, which is true. Filters that use them
  must treat null as "unknown", as `AccuracyFilter` already does for horizontal accuracy.
- Imported tracks from other apps have them null. GPX and FIT have no standard field for them.
- An elevation or moving-time filter that uses the estimates is a statistics algorithm change,
  with its own before/after report over the fixtures. It is not part of this decision.
