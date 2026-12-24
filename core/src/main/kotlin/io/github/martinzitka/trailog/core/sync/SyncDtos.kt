package io.github.martinzitka.trailog.core.sync

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import java.util.UUID

/*
 * The sync wire protocol (ADR 0032). Every body the phone and the server exchange is one of these
 * classes, encoded with [SyncJson]. Units are SI and field names carry no unit suffix (CLAUDE.md).
 * Instants are ISO-8601 strings in UTC.
 *
 * Enumerations travel as strings (activity type, sensor type, visibility), not as Kotlin enums,
 * so that a client meeting a value a newer build introduced can still decode the rest of a page.
 * [SyncValidation] and the mappers in SyncMapping.kt turn them into the domain enums and say which
 * field was wrong.
 */

/**
 * One location fix on the wire. Carries every field of
 * [io.github.martinzitka.trailog.core.model.RawPoint], exactly as recorded. Absent nullable fields
 * are omitted from the JSON rather than written as `null` ([SyncJson] has `explicitNulls = false`).
 */
@Serializable
data class RawPointDto(
    val time: Instant,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double? = null,
    val accuracy: Double? = null,
    val speed: Double? = null,
    val bearing: Double? = null,
    val pressure: Double? = null,
    val segmentIndex: Int = 0,
    val verticalAccuracy: Double? = null,
    val speedAccuracy: Double? = null,
    val bearingAccuracy: Double? = null,
)

/** One sensor reading on the wire. [type] is a [io.github.martinzitka.trailog.core.model.SensorType] name. */
@Serializable
data class SensorSampleDto(
    val time: Instant,
    val type: String,
    val value: Double,
)

/**
 * The mutable part of an activity: the only fields that may change after recording. Last write
 * wins on [updatedAt], which is the editing device's clock at the moment of the edit. On a tie the
 * value already stored on the server is kept.
 *
 * @property type an [io.github.martinzitka.trailog.core.model.ActivityType] name.
 * @property visibility a [Visibility] wire name; only `"private"` exists so far.
 */
@Serializable
data class ActivityMetadataDto(
    val name: String,
    val notes: String = "",
    val type: String,
    val visibility: String = Visibility.PRIVATE.wireName,
    val updatedAt: Instant,
)

/**
 * The body of `PUT /api/v1/activities/{id}`: a whole finished activity. The id is in the path.
 * [points] and [samples] are written once and never replaced; the server derives the content hash
 * from them itself.
 */
@Serializable
data class ActivityUploadDto(
    val metadata: ActivityMetadataDto,
    val points: List<RawPointDto> = emptyList(),
    val samples: List<SensorSampleDto> = emptyList(),
)

/**
 * What the server holds for an activity, without its points: the response to `PUT` and `PATCH`.
 *
 * @property seq the change sequence number this state was written at; see [SyncChangesDto].
 * @property contentHash the [ContentHash] of the stored points and samples.
 * @property startTime first fix, or null for an activity with no points.
 * @property endTime last fix, or null for an activity with no points.
 */
@Serializable
data class ActivityStateDto(
    @Serializable(with = UuidSerializer::class) val id: UUID,
    val seq: Long,
    val contentHash: String,
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val metadata: ActivityMetadataDto,
)

/** The response to `GET /api/v1/activities/{id}`: everything the server holds for an activity. */
@Serializable
data class ActivityDownloadDto(
    @Serializable(with = UuidSerializer::class) val id: UUID,
    val seq: Long,
    val contentHash: String,
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val metadata: ActivityMetadataDto,
    val points: List<RawPointDto> = emptyList(),
    val samples: List<SensorSampleDto> = emptyList(),
)

/**
 * One entry of the changes feed. Either a live activity's header — [metadata], [contentHash],
 * [startTime], [endTime] set and [deleted] false — or a tombstone, with [deleted] true and
 * [deletedAt] set and nothing else.
 */
@Serializable
data class SyncChangeDto(
    @Serializable(with = UuidSerializer::class) val id: UUID,
    val seq: Long,
    val deleted: Boolean = false,
    val deletedAt: Instant? = null,
    val metadata: ActivityMetadataDto? = null,
    val contentHash: String? = null,
    val startTime: Instant? = null,
    val endTime: Instant? = null,
)

/**
 * The response to `GET /api/v1/sync/changes`: the caller's changes after the cursor, in [SyncChangeDto.seq]
 * order.
 *
 * @property nextCursor pass as `since` to get the following page. Opaque to the client: store it,
 *   never compute with it. Equal to the request's cursor when there is nothing new.
 * @property hasMore true when another page is already waiting.
 */
@Serializable
data class SyncChangesDto(
    val entries: List<SyncChangeDto>,
    val nextCursor: String,
    val hasMore: Boolean,
)

/**
 * The body of every sync error response. [error] is a stable machine code. [field], when present,
 * names the request field that failed validation — a path such as `points[12].latitude` — and never
 * quotes its value: an error body can end up in a log or a bug report, and values are coordinates.
 */
@Serializable
data class SyncErrorDto(
    val error: String,
    val field: String? = null,
)

/** Who may see an activity. Only the owner, until sharing exists (M5.3). */
enum class Visibility(val wireName: String) {
    PRIVATE("private"),
    ;

    companion object {
        /** The visibility named [wireName] on the wire, or null if this build does not know it. */
        fun byWireNameOrNull(wireName: String): Visibility? = entries.firstOrNull { it.wireName == wireName }
    }
}
