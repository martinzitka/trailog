package io.github.martinzitka.trailog.sync

import io.github.martinzitka.trailog.core.sync.ActivityDownloadDto
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.ActivityUploadDto
import io.github.martinzitka.trailog.core.sync.SyncChangesDto
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.remote.ApiResult
import io.github.martinzitka.trailog.remote.ServerSession
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import kotlinx.datetime.Instant
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * The sync endpoints of ADR 0032, called through [ServerSession.authorized] — so every request
 * goes only to the configured server, carries the access token, and refreshes it once on a 401.
 *
 * Bodies are encoded and decoded with `:core`'s [SyncJson], the one configuration the server uses
 * too. Nothing here logs: bodies are coordinates.
 */
class SyncApi(private val session: ServerSession) {

    /**
     * `PUT /api/v1/activities/{id}`, gzip-compressed. The body is encoded and compressed once,
     * before the call, so the retry after a token refresh sends the very same bytes.
     */
    suspend fun upload(id: UUID, body: ActivityUploadDto): ApiResult<ActivityStateDto> {
        val bytes = gzip(SyncJson.encodeToString(ActivityUploadDto.serializer(), body).encodeToByteArray())
        return session.authorized(
            HttpMethod.Put,
            "api/v1/activities/$id",
            configure = {
                header(HttpHeaders.ContentEncoding, GZIP)
                setBody(ByteArrayContent(bytes, ContentType.Application.Json))
            },
        ) { decode(it, ActivityStateDto.serializer()) }
    }

    /** `GET /api/v1/activities/{id}`: the whole activity, raw points included. */
    suspend fun download(id: UUID): ApiResult<ActivityDownloadDto> =
        session.authorized(HttpMethod.Get, "api/v1/activities/$id") { decode(it, ActivityDownloadDto.serializer()) }

    /** `PATCH /api/v1/activities/{id}`: answers with the winning metadata, which may not be ours. */
    suspend fun patch(id: UUID, metadata: ActivityMetadataDto): ApiResult<ActivityStateDto> {
        val text = SyncJson.encodeToString(ActivityMetadataDto.serializer(), metadata)
        return session.authorized(
            HttpMethod.Patch,
            "api/v1/activities/$id",
            configure = { setBody(TextContent(text, ContentType.Application.Json)) },
        ) { decode(it, ActivityStateDto.serializer()) }
    }

    /** `DELETE /api/v1/activities/{id}?deletedAt=…`: 204 for any id, uploaded or not. */
    suspend fun delete(id: UUID, deletedAt: Instant): ApiResult<Unit> =
        session.authorized(
            HttpMethod.Delete,
            "api/v1/activities/$id",
            configure = { parameter("deletedAt", deletedAt.toString()) },
        ) { }

    /** `GET /api/v1/sync/changes`: one page after [since], or from the start when it is null. */
    suspend fun changes(since: String?): ApiResult<SyncChangesDto> =
        session.authorized(
            HttpMethod.Get,
            "api/v1/sync/changes",
            configure = { if (since != null) parameter("since", since) },
        ) { decode(it, SyncChangesDto.serializer()) }

    private suspend fun <T> decode(response: HttpResponse, serializer: kotlinx.serialization.KSerializer<T>): T =
        SyncJson.decodeFromString(serializer, response.bodyAsText())

    private companion object {
        const val GZIP = "gzip"

        fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(bytes.size / 4 + 64)
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}
