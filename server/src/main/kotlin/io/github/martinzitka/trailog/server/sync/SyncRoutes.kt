package io.github.martinzitka.trailog.server.sync

import io.github.martinzitka.trailog.core.sync.ActivityDownloadDto
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.ActivityUploadDto
import io.github.martinzitka.trailog.core.sync.SyncChangeDto
import io.github.martinzitka.trailog.core.sync.SyncChangesDto
import io.github.martinzitka.trailog.core.sync.SyncErrorDto
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.core.sync.SyncValidation
import io.github.martinzitka.trailog.core.sync.SyncValidationException
import io.github.martinzitka.trailog.core.sync.parseUuidOrNull
import io.github.martinzitka.trailog.core.sync.toDto
import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.activities.ActivityState
import io.github.martinzitka.trailog.server.activities.Lookup
import io.github.martinzitka.trailog.server.activities.PutResult
import io.github.martinzitka.trailog.server.auth.ACCESS
import io.github.martinzitka.trailog.server.auth.user
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.datetime.toKotlinInstant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.time.Clock
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** Request-size limits of the sync routes (ADR 0032). */
object SyncHttpLimits {
    /**
     * Largest `PUT /activities/{id}` body, after decompression: 64 MiB. A fix is about 300 bytes
     * of JSON with every field present, so this holds some 200,000 fixes — over two days at 1 Hz,
     * against a longest plausible single activity of about one day. It caps the memory one request
     * can claim (the body is parsed whole) while never refusing a real recording.
     */
    const val MAX_UPLOAD_BYTES: Long = 64L * 1024 * 1024

    /** Largest metadata (`PATCH`) body: room for 10,000 characters of notes, each escaped. */
    const val MAX_METADATA_BYTES: Long = 1024 * 1024

    /** Default and largest page of the changes feed. */
    const val MAX_CHANGES_PAGE: Int = 500
}

/**
 * The sync API (ADR 0032), all under `/api/v1`, all behind the access token, all scoped to the
 * caller: an activity of another user is indistinguishable from one that does not exist.
 *
 * Bodies use [SyncJson], not the auth routes' strict JSON, so either side may add fields. Every
 * error is a [SyncErrorDto] naming at most a field, never quoting a value; nothing here logs a
 * body, and a decoding error's message — which can quote the input — is dropped unread.
 */
fun Route.syncRoutes(activities: ActivityRepository, clock: Clock) {
    authenticate(ACCESS) {
        route("/api/v1") {
            route("/activities/{id}") {
                put { handle { upload(activities) } }
                get { handle { download(activities) } }
                patch { handle { editMetadata(activities) } }
                delete { handle { remove(activities, clock) } }
            }
            get("/sync/changes") { handle { changes(activities) } }
        }
    }
}

private suspend fun RoutingContext.upload(activities: ActivityRepository) {
    val id = pathId()
    val dto = call.receiveSync<ActivityUploadDto>(SyncHttpLimits.MAX_UPLOAD_BYTES)
    val sync = validated { SyncValidation.upload(id, dto) }
    when (val result = withContext(Dispatchers.IO) { activities.put(call.user().userId, sync) }) {
        is PutResult.Created -> call.respondSync(HttpStatusCode.Created, result.state.toDto())
        is PutResult.Existing -> call.respondSync(HttpStatusCode.OK, result.state.toDto())
        PutResult.Conflict -> throw SyncHttpException(HttpStatusCode.Conflict, "content_conflict")
        PutResult.Gone -> throw SyncHttpException(HttpStatusCode.Gone, "gone")
    }
}

private suspend fun RoutingContext.download(activities: ActivityRepository) {
    val id = pathId()
    val stored = found(withContext(Dispatchers.IO) { activities.download(call.user().userId, id) })
    val s = stored.state
    call.respondSync(
        HttpStatusCode.OK,
        ActivityDownloadDto(
            id = s.id,
            seq = s.seq,
            contentHash = s.contentHash,
            startTime = s.startTime,
            endTime = s.endTime,
            metadata = s.metadata.toDto(),
            points = stored.activity.points.map { it.toDto() },
            samples = stored.activity.samples.map { it.toDto() },
        ),
    )
}

private suspend fun RoutingContext.editMetadata(activities: ActivityRepository) {
    val id = pathId()
    val dto = call.receiveSync<ActivityMetadataDto>(SyncHttpLimits.MAX_METADATA_BYTES)
    val metadata = validated { SyncValidation.metadata(dto) }
    val state = found(withContext(Dispatchers.IO) { activities.patch(call.user().userId, id, metadata) })
    call.respondSync(HttpStatusCode.OK, state.toDto())
}

private suspend fun RoutingContext.remove(activities: ActivityRepository, clock: Clock) {
    val id = pathId()
    val deletedAt = call.request.queryParameters["deletedAt"]?.let { text ->
        val parsed = runCatching { Instant.parse(text) }.getOrNull()
            ?: throw SyncHttpException(HttpStatusCode.BadRequest, "invalid_field", "deletedAt")
        validated { SyncValidation.time(parsed, "deletedAt") }
    } ?: clock.instant().toKotlinInstant()
    withContext(Dispatchers.IO) { activities.delete(call.user().userId, id, deletedAt) }
    call.respond(HttpStatusCode.NoContent)
}

private suspend fun RoutingContext.changes(activities: ActivityRepository) {
    val params = call.request.queryParameters
    val after = params["since"]?.let { SyncCursor.decode(it) ?: throw SyncHttpException(HttpStatusCode.BadRequest, "invalid_cursor", "since") } ?: 0L
    val limit = params["limit"]?.let { text ->
        text.toIntOrNull()?.takeIf { it > 0 && text.length <= 9 }
            ?: throw SyncHttpException(HttpStatusCode.BadRequest, "invalid_field", "limit")
    }?.coerceAtMost(SyncHttpLimits.MAX_CHANGES_PAGE) ?: SyncHttpLimits.MAX_CHANGES_PAGE

    // One extra row says whether another page is waiting, without a second query.
    val rows = withContext(Dispatchers.IO) { activities.changes(call.user().userId, after, limit + 1) }
    val page = rows.take(limit)
    call.respondSync(
        HttpStatusCode.OK,
        SyncChangesDto(
            entries = page.map { change ->
                val s = change.state
                if (s == null) {
                    SyncChangeDto(id = change.id, seq = change.seq, deleted = true, deletedAt = change.deletedAt)
                } else {
                    SyncChangeDto(
                        id = change.id,
                        seq = change.seq,
                        metadata = s.metadata.toDto(),
                        contentHash = s.contentHash,
                        startTime = s.startTime,
                        endTime = s.endTime,
                    )
                }
            },
            nextCursor = SyncCursor.encode(page.lastOrNull()?.seq ?: after),
            hasMore = rows.size > limit,
        ),
    )
}

/**
 * The changes-feed cursor: the last sequence number the client has seen, written in decimal.
 * Opaque by contract — clients store it and send it back, nothing more — so its form may change.
 */
internal object SyncCursor {
    private val FORM = Regex("^(0|[1-9][0-9]{0,18})$")

    fun encode(seq: Long): String = seq.toString()

    fun decode(text: String): Long? = text.takeIf { FORM.matches(it) }?.toLongOrNull()
}

// --- Plumbing ---------------------------------------------------------------------------------

/** An error response, thrown from a handler and rendered by [handle]. */
private class SyncHttpException(
    val status: HttpStatusCode,
    val code: String,
    val field: String? = null,
) : RuntimeException(code, null, false, false)

/** A body that is larger than its route allows. An [IOException] so it unwinds any reader. */
private class PayloadTooLargeException : IOException("payload too large")

private suspend fun RoutingContext.handle(block: suspend RoutingContext.() -> Unit) {
    try {
        block()
    } catch (e: SyncHttpException) {
        call.respondSync(e.status, SyncErrorDto(e.code, e.field))
    }
}

private fun RoutingContext.pathId(): UUID =
    call.parameters["id"]?.let(::parseUuidOrNull)
        ?: throw SyncHttpException(HttpStatusCode.BadRequest, "invalid_field", "id")

private inline fun <T> validated(block: () -> T): T =
    try {
        block()
    } catch (e: SyncValidationException) {
        throw SyncHttpException(HttpStatusCode.BadRequest, "invalid_field", e.field)
    }

private fun <T> found(lookup: Lookup<T>): T = when (lookup) {
    is Lookup.Found -> lookup.value
    Lookup.Missing -> throw SyncHttpException(HttpStatusCode.NotFound, "not_found")
    Lookup.Gone -> throw SyncHttpException(HttpStatusCode.Gone, "gone")
}

private fun ActivityState.toDto() = ActivityStateDto(
    id = id,
    seq = seq,
    contentHash = contentHash,
    startTime = startTime,
    endTime = endTime,
    metadata = metadata.toDto(),
)

private suspend inline fun <reified T> ApplicationCall.respondSync(status: HttpStatusCode, body: T) =
    respondText(SyncJson.encodeToString(body), ContentType.Application.Json, status)

/**
 * The request body decoded as [T], at most [limit] bytes both as sent and after decompression.
 * `Content-Encoding: gzip` is accepted; any other encoding is a 415. A body that does not decode
 * is a 400 whose message is discarded, because a decoder's message quotes the input around the
 * failure — coordinates, as likely as not.
 */
private suspend inline fun <reified T> ApplicationCall.receiveSync(limit: Long): T {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > limit) throw SyncHttpException(HttpStatusCode.PayloadTooLarge, "payload_too_large")
    val gzip = when (request.headers[HttpHeaders.ContentEncoding]?.trim()?.lowercase()) {
        null, "", "identity" -> false
        "gzip", "x-gzip" -> true
        else -> throw SyncHttpException(HttpStatusCode.UnsupportedMediaType, "unsupported_encoding")
    }
    val raw = receiveStream()
    val bytes = withContext(Dispatchers.IO) {
        try {
            val sent = BoundedInputStream(raw, limit)
            (if (gzip) BoundedInputStream(GZIPInputStream(sent), limit) else sent).use { it.readBytes() }
        } catch (e: PayloadTooLargeException) {
            throw SyncHttpException(HttpStatusCode.PayloadTooLarge, "payload_too_large")
        } catch (e: ZipException) {
            throw SyncHttpException(HttpStatusCode.BadRequest, "malformed_body")
        } catch (e: EOFException) {
            throw SyncHttpException(HttpStatusCode.BadRequest, "malformed_body")
        }
    }
    return try {
        SyncJson.decodeFromString<T>(bytes.decodeToString())
    } catch (e: SerializationException) {
        throw SyncHttpException(HttpStatusCode.BadRequest, "malformed_body")
    } catch (e: IllegalArgumentException) {
        throw SyncHttpException(HttpStatusCode.BadRequest, "malformed_body")
    }
}

/** Reads through [input], failing with [PayloadTooLargeException] past [limit] bytes. */
private class BoundedInputStream(private val input: InputStream, private val limit: Long) : InputStream() {
    private var count = 0L

    override fun read(): Int {
        val b = input.read()
        if (b >= 0) advance(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = input.read(b, off, len)
        if (n > 0) advance(n.toLong())
        return n
    }

    private fun advance(n: Long) {
        count += n
        if (count > limit) throw PayloadTooLargeException()
    }

    override fun close() = input.close()
}
