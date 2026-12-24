package io.github.martinzitka.trailog.sync

import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.sync.ActivityDownloadDto
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.ActivityUploadDto
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.core.sync.SyncChangeDto
import io.github.martinzitka.trailog.core.sync.SyncChangesDto
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.core.sync.SyncValidation
import io.github.martinzitka.trailog.core.sync.parseUuidOrNull
import io.github.martinzitka.trailog.core.sync.toDto
import io.github.martinzitka.trailog.remote.FakeServer
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.datetime.Instant
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/**
 * The sync API of ADR 0032 in memory, on top of [FakeServer]'s auth: write-once raw data by content
 * hash, last-write-wins metadata with ties kept, purging tombstones, and a seq-ordered changes
 * feed. Mirrors `server/.../sync/SyncRoutes.kt` closely enough for the client to be tested against.
 *
 * Knobs change one behaviour each, so a test names exactly the server it needs.
 */
class FakeSyncServer(val base: FakeServer = FakeServer()) {

    class Stored(
        val id: UUID,
        var seq: Long,
        val hash: String,
        var metadata: ActivityMetadataDto,
        val points: List<RawPoint>,
        val samples: List<SensorSample>,
    )

    class Tomb(val deletedAt: Instant, val seq: Long)

    private var seq = 0L
    val activities = linkedMapOf<UUID, Stored>()
    val tombstones = linkedMapOf<UUID, Tomb>()

    /** Largest page of the changes feed. */
    @Volatile var pageSize = 500

    /** Answers every upload with this content hash instead of the real one. */
    @Volatile var hashOverride: String? = null

    /** The Nth changes request (1-based) and every later one fail at the transport level. */
    @Volatile var changesOfflineFrom: Int? = null

    /** Uploads of this id fail at the transport level. */
    @Volatile var uploadOfflineFor: UUID? = null

    val changesCalls = AtomicInteger(0)

    /** Every `since` the changes feed was asked for, in order; null when it was absent. */
    val sinces: MutableList<String?> = java.util.Collections.synchronizedList(mutableListOf())

    init {
        base.routes = { request -> route(request) }
    }

    // ---- server-side actions, as another device would cause them ------------------------------

    @Synchronized
    fun seed(id: UUID, metadata: ActivityMetadataDto, points: List<RawPoint>, samples: List<SensorSample> = emptyList()) {
        activities[id] = Stored(id, ++seq, ContentHash.of(points, samples), metadata, points, samples)
    }

    @Synchronized
    fun editMetadata(id: UUID, metadata: ActivityMetadataDto) {
        val stored = activities.getValue(id)
        stored.metadata = metadata
        stored.seq = ++seq
    }

    @Synchronized
    fun deleteFromAnotherDevice(id: UUID, at: Instant = Instant.fromEpochMilliseconds(9_000_000)) {
        activities.remove(id)
        if (id !in tombstones) tombstones[id] = Tomb(at, ++seq)
    }

    // ---- routes --------------------------------------------------------------------------------

    private suspend fun MockRequestHandleScope.route(request: HttpRequestData): HttpResponseData? {
        val path = request.url.encodedPath
        if (path == "/api/v1/sync/changes" && request.method == HttpMethod.Get) return changes(request)
        val prefix = "/api/v1/activities/"
        if (!path.startsWith(prefix)) return null
        val id = parseUuidOrNull(path.removePrefix(prefix)) ?: return error(400, "invalid_field")
        return when (request.method) {
            HttpMethod.Put -> put(id, request)
            HttpMethod.Get -> get(id)
            HttpMethod.Patch -> patch(id, request)
            HttpMethod.Delete -> delete(id, request)
            else -> null
        }
    }

    private fun MockRequestHandleScope.put(id: UUID, request: HttpRequestData): HttpResponseData {
        if (uploadOfflineFor == id) throw IOException("offline")
        val dto = decode(request, ActivityUploadDto.serializer())
        val sync = SyncValidation.upload(id, dto)
        val hash = ContentHash.of(sync.activity.points, sync.activity.samples)
        synchronized(this@FakeSyncServer) {
            if (id in tombstones) return error(410, "gone")
            val existing = activities[id]
            if (existing != null) {
                if (existing.hash != hash) return error(409, "content_conflict")
                merge(existing, dto.metadata)
                return json(ActivityStateDto.serializer(), existing.state(), HttpStatusCode.OK)
            }
            val stored = Stored(id, ++seq, hash, dto.metadata, sync.activity.points, sync.activity.samples)
            activities[id] = stored
            return json(ActivityStateDto.serializer(), stored.state(), HttpStatusCode.Created)
        }
    }

    private fun MockRequestHandleScope.get(id: UUID): HttpResponseData = synchronized(this@FakeSyncServer) {
        if (id in tombstones) return error(410, "gone")
        val s = activities[id] ?: return error(404, "not_found")
        json(
            ActivityDownloadDto.serializer(),
            ActivityDownloadDto(
                id = s.id, seq = s.seq, contentHash = s.hash,
                startTime = s.points.minOfOrNull { it.time }, endTime = s.points.maxOfOrNull { it.time },
                metadata = s.metadata,
                points = s.points.map { it.toDto() }, samples = s.samples.map { it.toDto() },
            ),
        )
    }

    private fun MockRequestHandleScope.patch(id: UUID, request: HttpRequestData): HttpResponseData {
        val dto = decode(request, ActivityMetadataDto.serializer())
        SyncValidation.metadata(dto)
        synchronized(this@FakeSyncServer) {
            if (id in tombstones) return error(410, "gone")
            val s = activities[id] ?: return error(404, "not_found")
            merge(s, dto)
            return json(ActivityStateDto.serializer(), s.state())
        }
    }

    private fun MockRequestHandleScope.delete(id: UUID, request: HttpRequestData): HttpResponseData {
        val at = request.url.parameters["deletedAt"]?.let { Instant.parse(it) } ?: Instant.fromEpochMilliseconds(0)
        synchronized(this@FakeSyncServer) {
            activities.remove(id)
            if (id !in tombstones) tombstones[id] = Tomb(at, ++seq)
        }
        return respond("", HttpStatusCode.NoContent)
    }

    private fun MockRequestHandleScope.changes(request: HttpRequestData): HttpResponseData {
        val call = changesCalls.incrementAndGet()
        val since = request.url.parameters["since"]
        sinces += since
        changesOfflineFrom?.let { if (call >= it) throw IOException("offline") }
        val after = since?.toLongOrNull() ?: 0L
        synchronized(this@FakeSyncServer) {
            val all = activities.values.map { s ->
                SyncChangeDto(
                    id = s.id, seq = s.seq, metadata = s.metadata, contentHash = s.hash,
                    startTime = s.points.minOfOrNull { it.time }, endTime = s.points.maxOfOrNull { it.time },
                )
            } + tombstones.map { (id, t) -> SyncChangeDto(id = id, seq = t.seq, deleted = true, deletedAt = t.deletedAt) }
            val rows = all.filter { it.seq > after }.sortedBy { it.seq }
            val page = rows.take(pageSize)
            return json(
                SyncChangesDto.serializer(),
                SyncChangesDto(page, (page.lastOrNull()?.seq ?: after).toString(), hasMore = rows.size > pageSize),
            )
        }
    }

    /** Last write wins on updatedAt; on a tie the stored value stays (ADR 0032). */
    private fun merge(stored: Stored, incoming: ActivityMetadataDto) {
        if (incoming.updatedAt > stored.metadata.updatedAt) {
            stored.metadata = incoming
            stored.seq = ++seq
        }
    }

    private fun Stored.state() = ActivityStateDto(
        id = id, seq = seq, contentHash = hashOverride ?: hash,
        startTime = points.minOfOrNull { it.time }, endTime = points.maxOfOrNull { it.time },
        metadata = metadata,
    )

    private fun <T> decode(request: HttpRequestData, serializer: KSerializer<T>): T {
        val raw = (request.body as OutgoingContent.ByteArrayContent).bytes()
        val bytes = if (request.headers[HttpHeaders.ContentEncoding] == "gzip") {
            GZIPInputStream(raw.inputStream()).use { it.readBytes() }
        } else {
            raw
        }
        return SyncJson.decodeFromString(serializer, bytes.decodeToString())
    }

    private fun <T> MockRequestHandleScope.json(
        serializer: KSerializer<T>,
        body: T,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) = respond(SyncJson.encodeToString(serializer, body), status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.error(status: Int, code: String) =
        respond("""{"error":"$code"}""", HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))

    /** The raw request bodies of every upload, decompressed. */
    fun uploads(): List<HttpRequestData> = base.requests.filter { it.method == HttpMethod.Put }
}
