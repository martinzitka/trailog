package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ActivityUploadDto
import io.github.martinzitka.trailog.core.sync.SyncErrorDto
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.core.sync.toUploadDto
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals

/** The `PUT` body for [activity], its metadata stamped [updatedAt]. */
fun uploadOf(activity: Activity, updatedAt: Instant = T0, notes: String = ""): ActivityUploadDto =
    activity.toSync(updatedAt, notes).toUploadDto()

fun gzip(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

suspend fun HttpClient.putActivity(
    access: String,
    id: UUID,
    body: ActivityUploadDto,
    gzip: Boolean = false,
): HttpResponse = putActivityRaw(access, id.toString(), SyncJson.encodeToString(body).encodeToByteArray(), gzip)

suspend fun HttpClient.putActivityRaw(
    access: String?,
    id: String,
    body: ByteArray,
    gzip: Boolean = false,
    contentEncoding: String? = if (gzip) "gzip" else null,
): HttpResponse = put("/api/v1/activities/$id") {
    if (access != null) bearerAuth(access)
    contentType(ContentType.Application.Json)
    if (contentEncoding != null) header(HttpHeaders.ContentEncoding, contentEncoding)
    setBody(if (gzip) gzip(body) else body)
}

suspend fun HttpClient.getActivity(access: String, id: UUID): HttpResponse =
    get("/api/v1/activities/$id") { bearerAuth(access) }

suspend fun HttpClient.patchActivity(access: String, id: UUID, metadata: ActivityMetadataDto): HttpResponse =
    patch("/api/v1/activities/$id") {
        bearerAuth(access)
        contentType(ContentType.Application.Json)
        setBody(SyncJson.encodeToString(metadata))
    }

suspend fun HttpClient.deleteActivity(access: String, id: UUID, deletedAt: Instant? = null): HttpResponse =
    delete("/api/v1/activities/$id") {
        bearerAuth(access)
        if (deletedAt != null) parameter("deletedAt", deletedAt.toString())
    }

suspend fun HttpClient.changes(access: String, since: String? = null, limit: Int? = null): HttpResponse =
    get("/api/v1/sync/changes") {
        bearerAuth(access)
        if (since != null) parameter("since", since)
        if (limit != null) parameter("limit", limit)
    }

suspend inline fun <reified T> HttpResponse.syncBody(): T = SyncJson.decodeFromString(bodyAsText())

/** Asserts the response is a sync error with [code] and [field]. */
suspend fun HttpResponse.assertSyncError(code: String, field: String? = null) {
    assertEquals(SyncErrorDto(code, field), syncBody<SyncErrorDto>())
}
