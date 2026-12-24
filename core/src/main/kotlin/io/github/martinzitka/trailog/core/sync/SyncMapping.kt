package io.github.martinzitka.trailog.core.sync

import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import kotlinx.datetime.Instant
import java.util.UUID

/**
 * An activity's mutable metadata as a domain value. [io.github.martinzitka.trailog.core.model.Activity]
 * carries only name and type; notes and visibility live here, because nothing but sync and the
 * detail screen needs them.
 *
 * @property updatedAt the last-write-wins clock: when this version of the metadata was written, on
 *   the device that wrote it.
 */
data class ActivityMetadata(
    val name: String,
    val notes: String,
    val type: ActivityType,
    val visibility: Visibility,
    val updatedAt: Instant,
)

/** A whole activity as sync moves it: raw data plus the metadata [Activity] has no room for. */
data class SyncActivity(
    val activity: Activity,
    val metadata: ActivityMetadata,
)

/** Limits every sync body is checked against, on both ends. Lengths count Unicode code points. */
object SyncLimits {
    const val MAX_NAME_LENGTH: Int = 256
    const val MAX_NOTES_LENGTH: Int = 10_000

    /** Earliest instant accepted anywhere in a body. Older than any GPS fix by decades. */
    val MIN_TIME: Instant = Instant.parse("1900-01-01T00:00:00Z")

    /** Latest instant accepted anywhere in a body: the last microsecond ISO-8601 years can write. */
    val MAX_TIME: Instant = Instant.parse("9999-12-31T23:59:59.999999Z")
}

/**
 * A body field that failed validation. The message names the field and never the value: values
 * are coordinates, and an exception message can end up in a log.
 */
class SyncValidationException(val field: String) : IllegalArgumentException("invalid field: $field")

// --- Domain to wire. Always succeeds. ---------------------------------------------------------

fun RawPoint.toDto(): RawPointDto = RawPointDto(
    time = time,
    latitude = latitude,
    longitude = longitude,
    altitude = altitude,
    accuracy = accuracy,
    speed = speed,
    bearing = bearing,
    pressure = pressure,
    segmentIndex = segmentIndex,
    verticalAccuracy = verticalAccuracy,
    speedAccuracy = speedAccuracy,
    bearingAccuracy = bearingAccuracy,
)

fun SensorSample.toDto(): SensorSampleDto = SensorSampleDto(time = time, type = type.name, value = value)

fun ActivityMetadata.toDto(): ActivityMetadataDto = ActivityMetadataDto(
    name = name,
    notes = notes,
    type = type.name,
    visibility = visibility.wireName,
    updatedAt = updatedAt,
)

/** The `PUT` body for [SyncActivity]. Name and type come from [SyncActivity.metadata]. */
fun SyncActivity.toUploadDto(): ActivityUploadDto = ActivityUploadDto(
    metadata = metadata.toDto(),
    points = activity.points.map { it.toDto() },
    samples = activity.samples.map { it.toDto() },
)

// --- Wire to domain. Validates, and names the field that failed. ------------------------------

/**
 * Turns wire bodies into domain values, checking every field on the way. Shared by the server,
 * which must refuse bad input at the boundary, and the phone, which must not store a download it
 * cannot represent. Each function throws [SyncValidationException] naming the first bad field.
 *
 * Checked: coordinates in range, every number finite, segment indexes not negative, every instant
 * within [SyncLimits.MIN_TIME]..[SyncLimits.MAX_TIME], enumerations known to this build, name and
 * notes within their lengths. Raw values are otherwise taken exactly as given: nothing is
 * filtered, sorted or de-duplicated (CLAUDE.md).
 */
object SyncValidation {

    /** The activity [id] described by [dto], validated. */
    fun upload(id: UUID, dto: ActivityUploadDto): SyncActivity =
        activity(id, dto.metadata, dto.points, dto.samples)

    /** The activity in a download, validated. */
    fun download(dto: ActivityDownloadDto): SyncActivity =
        activity(dto.id, dto.metadata, dto.points, dto.samples)

    /** Validated metadata. [field] prefixes the names in any error, e.g. `metadata.name`. */
    fun metadata(dto: ActivityMetadataDto, field: String = "metadata"): ActivityMetadata {
        if (dto.name.codePointCount(0, dto.name.length) > SyncLimits.MAX_NAME_LENGTH) invalid("$field.name")
        if (dto.notes.codePointCount(0, dto.notes.length) > SyncLimits.MAX_NOTES_LENGTH) invalid("$field.notes")
        val type = ActivityType.entries.firstOrNull { it.name == dto.type } ?: invalid("$field.type")
        val visibility = Visibility.byWireNameOrNull(dto.visibility) ?: invalid("$field.visibility")
        return ActivityMetadata(
            name = dto.name,
            notes = dto.notes,
            type = type,
            visibility = visibility,
            updatedAt = time(dto.updatedAt, "$field.updatedAt"),
        )
    }

    /** [value] if it lies within [SyncLimits.MIN_TIME]..[SyncLimits.MAX_TIME]. */
    fun time(value: Instant, field: String): Instant {
        if (value < SyncLimits.MIN_TIME || value > SyncLimits.MAX_TIME) invalid(field)
        return value
    }

    private fun activity(
        id: UUID,
        metadataDto: ActivityMetadataDto,
        pointDtos: List<RawPointDto>,
        sampleDtos: List<SensorSampleDto>,
    ): SyncActivity {
        val metadata = metadata(metadataDto)
        val points = pointDtos.mapIndexed { i, p -> point(p, "points[$i]") }
        val samples = sampleDtos.mapIndexed { i, s -> sample(s, "samples[$i]") }
        return SyncActivity(
            activity = Activity(id = id, type = metadata.type, name = metadata.name, points = points, samples = samples),
            metadata = metadata,
        )
    }

    private fun point(p: RawPointDto, field: String): RawPoint {
        if (!p.latitude.isFinite() || p.latitude !in -90.0..90.0) invalid("$field.latitude")
        if (!p.longitude.isFinite() || p.longitude !in -180.0..180.0) invalid("$field.longitude")
        if (p.segmentIndex < 0) invalid("$field.segmentIndex")
        finite(p.altitude, "$field.altitude")
        finite(p.accuracy, "$field.accuracy")
        finite(p.speed, "$field.speed")
        finite(p.bearing, "$field.bearing")
        finite(p.pressure, "$field.pressure")
        finite(p.verticalAccuracy, "$field.verticalAccuracy")
        finite(p.speedAccuracy, "$field.speedAccuracy")
        finite(p.bearingAccuracy, "$field.bearingAccuracy")
        return RawPoint(
            latitude = p.latitude,
            longitude = p.longitude,
            altitude = p.altitude,
            accuracy = p.accuracy,
            time = time(p.time, "$field.time"),
            speed = p.speed,
            bearing = p.bearing,
            pressure = p.pressure,
            segmentIndex = p.segmentIndex,
            verticalAccuracy = p.verticalAccuracy,
            speedAccuracy = p.speedAccuracy,
            bearingAccuracy = p.bearingAccuracy,
        )
    }

    private fun sample(s: SensorSampleDto, field: String): SensorSample {
        val type = SensorType.byNameOrNull(s.type) ?: invalid("$field.type")
        if (!s.value.isFinite()) invalid("$field.value")
        return SensorSample(time = time(s.time, "$field.time"), type = type, value = s.value)
    }

    private fun finite(value: Double?, field: String) {
        if (value != null && !value.isFinite()) invalid(field)
    }

    private fun invalid(field: String): Nothing = throw SyncValidationException(field)
}
