package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import io.github.martinzitka.trailog.core.sync.ActivityMetadata
import io.github.martinzitka.trailog.core.sync.SyncActivity
import io.github.martinzitka.trailog.core.sync.Visibility
import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.activities.PutResult
import kotlinx.datetime.Instant
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.Duration.Companion.seconds

/** Metres per degree of latitude, near enough for building test tracks. */
const val METRES_PER_DEGREE: Double = 111_195.0

val T0: Instant = Instant.parse("2026-06-14T07:30:00.123Z")

/**
 * A straight 1 Hz run of [count] clean fixes starting at ([latitude], [longitude]) and moving at
 * [speed] along [bearing] (degrees from north). Altitude climbs gently; accuracy is good, so the
 * default filter keeps everything.
 */
fun straightRun(
    latitude: Double,
    longitude: Double,
    count: Int,
    start: Instant = T0,
    speed: Double = 5.0,
    bearing: Double = 45.0,
    segmentIndex: Int = 0,
): List<RawPoint> {
    val rad = Math.toRadians(bearing)
    val dLat = speed * cos(rad) / METRES_PER_DEGREE
    val dLon = speed * sin(rad) / (METRES_PER_DEGREE * cos(Math.toRadians(latitude)))
    return List(count) { i ->
        RawPoint(
            latitude = latitude + i * dLat,
            longitude = longitude + i * dLon,
            altitude = 250.0 + i * 0.1,
            accuracy = 4.0,
            time = start + i.seconds,
            speed = speed,
            bearing = bearing,
            pressure = 98_000.0 - i,
            segmentIndex = segmentIndex,
            verticalAccuracy = 6.0,
            speedAccuracy = 0.3,
            bearingAccuracy = 5.0,
        )
    }
}

fun heartRate(count: Int, start: Instant = T0): List<SensorSample> =
    List(count) { i -> SensorSample(start + i.seconds, SensorType.HEART_RATE, 120.0 + i % 7) }

fun activity(
    points: List<RawPoint>,
    samples: List<SensorSample> = emptyList(),
    type: ActivityType = ActivityType.CYCLING,
    name: String = "Morning ride",
    id: UUID = UUID.randomUUID(),
): Activity = Activity(id = id, type = type, name = name, points = points, samples = samples)

/** [this] as sync moves it, with metadata taken from the activity and stamped [updatedAt]. */
fun Activity.toSync(updatedAt: Instant = T0, notes: String = ""): SyncActivity =
    SyncActivity(this, ActivityMetadata(name, notes, type, Visibility.PRIVATE, updatedAt))

/** Uploads [activity] for [userId] through [ActivityRepository.put]. */
fun ActivityRepository.store(userId: UUID, activity: Activity, updatedAt: Instant): PutResult =
    put(userId, activity.toSync(updatedAt))
