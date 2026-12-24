package io.github.martinzitka.trailog.sync

import android.util.Log
import io.github.martinzitka.trailog.core.sync.ActivityMetadata
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ActivityUploadDto
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.core.sync.SyncChangeDto
import io.github.martinzitka.trailog.core.sync.SyncValidation
import io.github.martinzitka.trailog.core.sync.SyncValidationException
import io.github.martinzitka.trailog.core.sync.Visibility
import io.github.martinzitka.trailog.core.sync.parseUuidOrNull
import io.github.martinzitka.trailog.core.sync.toDto
import io.github.martinzitka.trailog.data.ActivityEntity
import io.github.martinzitka.trailog.data.ActivityRepository
import io.github.martinzitka.trailog.data.SyncErrorCodes
import io.github.martinzitka.trailog.data.SyncStatus
import io.github.martinzitka.trailog.data.TrailogDatabase
import io.github.martinzitka.trailog.remote.ApiError
import io.github.martinzitka.trailog.remote.ApiResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import java.util.UUID

/** How a [SyncEngine.sync] run ended. */
sealed interface SyncResult {
    /** No account: sync is simply off (CLAUDE.md, local-first). Nothing was done. */
    data object NotSignedIn : SyncResult

    /** The run went through every step. Individual activities may still have failed. */
    data class Completed(val report: SyncReport) : SyncResult

    /**
     * The run stopped early, leaving everything it had done so far consistent. [code] is a short
     * reason ([SyncRunErrors]); [retry] says whether trying again soon could help.
     */
    data class Stopped(val code: String, val retry: Boolean) : SyncResult
}

/** What one run did, in counts. Never anything but counts: this is what gets logged. */
data class SyncReport(
    val deletesSent: Int = 0,
    val uploaded: Int = 0,
    val metadataSent: Int = 0,
    val downloaded: Int = 0,
    val deletedHere: Int = 0,
    val conflicts: Int = 0,
    val failures: Int = 0,
)

/** The reasons a run stops early, stored in `sync_meta.lastError` and shown on screen. */
object SyncRunErrors {
    const val NETWORK = "network"
    const val CERTIFICATE = "certificate"
    const val NOT_TRAILOG = "not_trailog"
    const val SIGNED_OUT = "signed_out"
    const val SERVER = "server"
    const val RATE_LIMITED = "rate_limited"
    const val INVALID_CURSOR = "invalid_cursor"
    const val REFUSED = "refused"
    const val IDENTITY_CHANGED = "identity_changed"
}

/** Where sync writes its one-line summaries. Counts and codes only; never a coordinate. */
fun interface SyncLog {
    fun info(message: String)

    companion object {
        val ANDROID = SyncLog { Log.i("TrailogSync", it) }
    }
}

/**
 * Two-way sync between this phone's database and the user's Trailog server (ADR 0032, ADR 0034).
 *
 * One [sync] run, in order:
 * 1. **Deletes.** Every local tombstone not yet acknowledged is sent as `DELETE`.
 * 2. **Uploads.** Every finished activity the server has not acknowledged is sent whole — metadata,
 *    raw points and sensor samples in stored order — as gzip. The server's content hash must equal
 *    the one computed here, or the activity is flagged as a conflict. 409 is a conflict; 410 means
 *    the user deleted it on another device, so it is deleted here too.
 * 3. **Metadata.** Every edit made here since the server last confirmed the activity's metadata is
 *    sent as `PATCH`, and the winner the server returns is applied.
 * 4. **Pull.** The changes feed is read from the stored cursor, page by page; the cursor is saved
 *    after each page. A tombstone deletes the activity here; a header for an activity this phone
 *    lacks queues a download; a header for one it has merges metadata by last-write-wins, and a
 *    content hash that differs from this phone's is a conflict.
 * 5. **Downloads.** Each queued activity is fetched, validated, checked against its hash, and
 *    stored with its raw points and samples in one transaction; statistics are computed here.
 *
 * **Every activity is handled on its own.** One that the server refuses is marked and the run goes
 * on. A failure that would hit every request — no network, a certificate problem, the session gone,
 * the server down — stops the run at once; everything written until then is consistent, every step
 * is idempotent, and the next run picks up where this one stopped.
 *
 * **Conflicts are never resolved.** A 409 or a hash mismatch means a client bug; neither the local
 * raw data nor the server's is overwritten, nothing is retried, and the user sees it.
 *
 * **Unfinished recordings never sync.** An activity with a recording session row is skipped by
 * every step, including deletes coming from the server.
 *
 * Database writes are short transactions, one per activity, so recording — which writes a fix a
 * second — never waits long on sync. Nothing here logs more than counts and short codes.
 */
class SyncEngine(
    private val api: SyncApi,
    private val db: TrailogDatabase,
    /** The account sync runs as, or null when signed out. Suspends until the session is loaded. */
    private val identity: suspend () -> SyncIdentity?,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: SyncLog = SyncLog.ANDROID,
) {
    private val dao = db.syncDao()
    private val activities = db.activityDao()
    private val sessions = db.recordingSessionDao()

    /** Sync's own writes request no further sync. */
    private val repository = ActivityRepository(db, SyncRequester.NONE, now)
    private val store = SyncStore(db, now)

    private val runLock = Mutex()
    private val _running = MutableStateFlow(false)

    /** True while a run is in progress in this process. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Forgets every sync marker and the server they belonged to; for sign-out. */
    suspend fun unbind() = store.unbind()

    /** One sync run. Runs never overlap: a second caller waits for the first to finish. */
    suspend fun sync(): SyncResult = runLock.withLock {
        val who = identity() ?: return@withLock SyncResult.NotSignedIn
        store.adopt(who)
        _running.value = true
        val report = Counts()
        try {
            store.recordAttempt(who)
            pushDeletes(who, report)
            pushUploads(who, report)
            pushMetadata(who, report)
            pull(who, report)
            downloadPending(who, report)
            store.recordSuccess(who)
            log.info("sync completed: ${report.snapshot()}")
            SyncResult.Completed(report.snapshot())
        } catch (stop: Stop) {
            try {
                store.recordError(who, stop.code)
            } catch (_: IdentityChangedException) {
                // Signed out meanwhile; the state this error belonged to is already gone.
            }
            log.info("sync stopped: ${stop.code}, ${report.snapshot()}")
            SyncResult.Stopped(stop.code, stop.retry)
        } catch (_: IdentityChangedException) {
            log.info("sync stopped: ${SyncRunErrors.IDENTITY_CHANGED}")
            SyncResult.Stopped(SyncRunErrors.IDENTITY_CHANGED, retry = false)
        } finally {
            _running.value = false
        }
    }

    // ---- 1. deletes -------------------------------------------------------------------------

    private suspend fun pushDeletes(who: SyncIdentity, report: Counts) {
        for (tombstone in dao.unpushedTombstones()) {
            val id = parseUuidOrNull(tombstone.activityId) ?: continue
            when (val result = api.delete(id, Instant.fromEpochMilliseconds(tombstone.deletedAt))) {
                is ApiResult.Success -> {
                    store.guarded(who) { dao.markTombstonePushed(tombstone.activityId) }
                    report.deletesSent++
                }
                is ApiResult.Failure -> {
                    // Left unsent; tried again on the next run.
                    stopIfRunWide(result.error)
                    report.failures++
                }
            }
        }
    }

    // ---- 2. uploads -------------------------------------------------------------------------

    private suspend fun pushUploads(who: SyncIdentity, report: Counts) {
        for (activityId in dao.idsToUpload()) {
            val id = parseUuidOrNull(activityId) ?: continue
            val entity = activities.byId(activityId) ?: continue
            if (recording(activityId)) continue
            val (points, samples) = repository.loadForUpload(activityId) ?: continue
            val hash = ContentHash.of(points, samples)
            val body = ActivityUploadDto(
                metadata = entity.toMetadataDto(),
                points = points.map { it.toDto() },
                samples = samples.map { it.toDto() },
            )
            when (val result = api.upload(id, body)) {
                is ApiResult.Success -> {
                    val state = result.value
                    if (state.contentHash != hash) {
                        // Stored, but not what was sent: a bug on one side. Flag, never paper over.
                        conflict(who, activityId, SyncErrorCodes.HASH_MISMATCH, state.seq)
                        report.conflicts++
                    } else {
                        store.guarded(who) {
                            val synced = applyWinner(activityId, state.metadata)
                            store.putState(
                                activityId, SyncStatus.SYNCED, hash, state.seq, synced.updatedAt,
                                synced.error,
                            )
                        }
                        report.uploaded++
                    }
                }
                is ApiResult.Failure -> {
                    val error = result.error
                    when {
                        error.status == CONFLICT -> {
                            conflict(who, activityId, SyncErrorCodes.CONTENT_CONFLICT, null)
                            report.conflicts++
                        }
                        error.status == GONE -> if (deletedElsewhere(who, activityId)) report.deletedHere++
                        else -> {
                            stopIfRunWide(error)
                            store.guarded(who) {
                                store.putState(activityId, SyncStatus.FAILED, null, null, null, error.code())
                            }
                            report.failures++
                        }
                    }
                }
            }
        }
    }

    // ---- 3. metadata ------------------------------------------------------------------------

    private suspend fun pushMetadata(who: SyncIdentity, report: Counts) {
        for (edit in dao.metadataToPush()) {
            val id = parseUuidOrNull(edit.id) ?: continue
            val dto = ActivityMetadataDto(
                name = edit.name,
                notes = edit.notes.orEmpty(),
                type = edit.type,
                visibility = Visibility.PRIVATE.wireName,
                updatedAt = Instant.fromEpochMilliseconds(edit.updatedAt),
            )
            when (val result = api.patch(id, dto)) {
                is ApiResult.Success -> {
                    val state = result.value
                    store.guarded(who) {
                        val row = dao.state(edit.id) ?: return@guarded
                        val synced = applyWinner(edit.id, state.metadata)
                        store.putState(
                            edit.id, SyncStatus.SYNCED, row.contentHash, state.seq, synced.updatedAt, synced.error,
                        )
                    }
                    report.metadataSent++
                }
                is ApiResult.Failure -> {
                    val error = result.error
                    when (error.status) {
                        // The server lost it (restored from an older backup?): upload it again.
                        NOT_FOUND -> store.guarded(who) { dao.deleteState(edit.id) }
                        GONE -> if (deletedElsewhere(who, edit.id)) report.deletedHere++
                        else -> {
                            stopIfRunWide(error)
                            store.guarded(who) {
                                val row = dao.state(edit.id) ?: return@guarded
                                store.putState(
                                    edit.id, SyncStatus.FAILED, row.contentHash, row.serverSeq,
                                    row.syncedUpdatedAt, error.code(),
                                )
                            }
                            report.failures++
                        }
                    }
                }
            }
        }
    }

    // ---- 4. pull ----------------------------------------------------------------------------

    private suspend fun pull(who: SyncIdentity, report: Counts) {
        var cursor = store.cursor()
        while (true) {
            val page = when (val result = api.changes(cursor)) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> {
                    val error = result.error
                    if (error is ApiError.Http && error.code == INVALID_CURSOR_CODE) {
                        // The server does not know our cursor: it was rebuilt. Read from the start.
                        store.saveCursor(who, null)
                        throw Stop(SyncRunErrors.INVALID_CURSOR, retry = true)
                    }
                    stopIfRunWide(error)
                    throw Stop(SyncRunErrors.REFUSED, retry = false)
                }
            }
            for (entry in page.entries) applyChange(who, entry, report)
            // Saved only after the page is applied, so an interrupted run re-reads it; applying an
            // entry twice is harmless.
            store.saveCursor(who, page.nextCursor)
            if (!page.hasMore || page.nextCursor == cursor) break
            cursor = page.nextCursor
        }
    }

    private suspend fun applyChange(who: SyncIdentity, entry: SyncChangeDto, report: Counts) {
        val activityId = entry.id.toString()
        if (entry.deleted) {
            store.guarded(who) {
                if (recording(activityId)) return@guarded
                if (repository.deleteDeletedElsewhere(activityId)) report.deletedHere++
            }
            return
        }
        val hash = entry.contentHash ?: return
        val metadataDto = entry.metadata ?: return
        store.guarded(who) {
            // Deleted here: the delete was sent in step 1, or will be on the next run.
            if (dao.tombstone(activityId) != null) return@guarded
            if (recording(activityId)) return@guarded
            val row = dao.state(activityId)
            if (activities.byId(activityId) == null) {
                store.putState(activityId, SyncStatus.DOWNLOAD, hash, entry.seq, null, row?.errorCode)
                return@guarded
            }
            // A conflict is never cleared by sync, whatever the feed says now: the user was told.
            if (row?.status == SyncStatus.CONFLICT.name) return@guarded
            val known = row?.contentHash ?: localHash(activityId)
            if (known != hash) {
                store.putState(
                    activityId, SyncStatus.CONFLICT, null, entry.seq, row?.syncedUpdatedAt,
                    SyncErrorCodes.FEED_CONFLICT,
                )
                report.conflicts++
                return@guarded
            }
            val synced = applyWinner(activityId, metadataDto)
            store.putState(activityId, SyncStatus.SYNCED, hash, entry.seq, synced.updatedAt, synced.error)
        }
    }

    // ---- 5. downloads -----------------------------------------------------------------------

    private suspend fun downloadPending(who: SyncIdentity, report: Counts) {
        for (row in dao.pendingDownloads()) {
            val id = parseUuidOrNull(row.activityId) ?: continue
            when (val result = api.download(id)) {
                is ApiResult.Success -> {
                    val dto = result.value
                    val activity = try {
                        if (dto.id != id) throw SyncValidationException("id")
                        SyncValidation.download(dto).also {
                            if (ContentHash.of(it.activity.points, it.activity.samples) != dto.contentHash) {
                                throw SyncValidationException("contentHash")
                            }
                        }
                    } catch (_: SyncValidationException) {
                        // Nothing stored. Kept in the queue: a newer app may be able to read it.
                        store.guarded(who) {
                            store.putState(
                                row.activityId, SyncStatus.DOWNLOAD, row.contentHash, row.serverSeq, null,
                                SyncErrorCodes.INVALID_RESPONSE,
                            )
                        }
                        report.failures++
                        continue
                    }
                    store.guarded(who) {
                        if (dao.tombstone(row.activityId) != null) {
                            dao.deleteState(row.activityId)
                            return@guarded
                        }
                        val metadata = activity.metadata
                        val updatedAt = metadata.updatedAt.toEpochMilliseconds()
                        val points = activity.activity.points
                        val inserted = repository.insertDownloaded(
                            id = row.activityId,
                            type = metadata.type,
                            name = metadata.name,
                            notes = metadata.notes,
                            startTime = dto.startTime?.toEpochMilliseconds()
                                ?: points.minOfOrNull { it.time.toEpochMilliseconds() }
                                ?: updatedAt,
                            updatedAt = updatedAt,
                            points = points,
                            incoming = activity.activity.samples,
                        )
                        if (inserted) report.downloaded++
                        store.putState(row.activityId, SyncStatus.SYNCED, dto.contentHash, dto.seq, updatedAt, null)
                    }
                }
                is ApiResult.Failure -> {
                    val error = result.error
                    if (error.status == NOT_FOUND || error.status == GONE) {
                        // Deleted since it was announced; its tombstone is or will be in the feed.
                        store.guarded(who) { dao.deleteState(row.activityId) }
                    } else {
                        stopIfRunWide(error)
                        store.guarded(who) {
                            store.putState(
                                row.activityId, SyncStatus.DOWNLOAD, row.contentHash, row.serverSeq, null,
                                error.code(),
                            )
                        }
                        report.failures++
                    }
                }
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    private class Winner(val updatedAt: Long?, val error: String?)

    /**
     * Applies the server's winning metadata to the local activity by last-write-wins — the later
     * `updatedAt` wins, and on a tie the server's value is kept (ADR 0032) — and returns the
     * `updatedAt` the server holds. If the local edit is newer, the local value stays and is sent
     * on the next metadata step. Must run inside [SyncStore.guarded].
     */
    private suspend fun applyWinner(activityId: String, dto: ActivityMetadataDto): Winner {
        val remote: ActivityMetadata = try {
            SyncValidation.metadata(dto)
        } catch (_: SyncValidationException) {
            // A value this build cannot represent (a type from a newer server, say): keep ours.
            return Winner(null, SyncErrorCodes.INVALID_RESPONSE)
        }
        val remoteAt = remote.updatedAt.toEpochMilliseconds()
        val local = activities.byId(activityId) ?: return Winner(remoteAt, null)
        if (remoteAt >= local.updatedAt && !local.sameAs(remote, remoteAt)) {
            repository.applySyncedMetadata(activityId, remote.name, remote.notes, remote.type, remoteAt)
        }
        return Winner(remoteAt, null)
    }

    private fun ActivityEntity.sameAs(remote: ActivityMetadata, remoteAt: Long) =
        updatedAt == remoteAt && name == remote.name && notes.orEmpty() == remote.notes && type == remote.type.name

    private fun ActivityEntity.toMetadataDto() = ActivityMetadataDto(
        name = name,
        notes = notes.orEmpty(),
        type = type,
        visibility = Visibility.PRIVATE.wireName,
        updatedAt = Instant.fromEpochMilliseconds(updatedAt),
    )

    private suspend fun localHash(activityId: String): String? =
        repository.loadForUpload(activityId)?.let { (points, samples) -> ContentHash.of(points, samples) }

    private suspend fun recording(activityId: String): Boolean = sessions.active()?.activityId == activityId

    private suspend fun conflict(who: SyncIdentity, activityId: String, code: String, seq: Long?) =
        store.guarded(who) {
            val row = dao.state(activityId)
            store.putState(activityId, SyncStatus.CONFLICT, null, seq ?: row?.serverSeq, row?.syncedUpdatedAt, code)
        }

    private suspend fun deletedElsewhere(who: SyncIdentity, activityId: String): Boolean = store.guarded(who) {
        !recording(activityId) && repository.deleteDeletedElsewhere(activityId)
    }

    /**
     * Throws [Stop] for a failure that is not about one activity but about the whole run: no
     * network, an untrusted certificate, something that is not a Trailog server, no session, the
     * server overloaded or down. Returns for an answer about this one activity.
     */
    private fun stopIfRunWide(error: ApiError) {
        val stop = when (error) {
            ApiError.Network -> Stop(SyncRunErrors.NETWORK, retry = true)
            ApiError.Certificate -> Stop(SyncRunErrors.CERTIFICATE, retry = false)
            ApiError.NotTrailog -> Stop(SyncRunErrors.NOT_TRAILOG, retry = false)
            ApiError.SignedOut, ApiError.Storage, is ApiError.BrowserSignIn -> Stop(SyncRunErrors.SIGNED_OUT, retry = false)
            is ApiError.Http -> when {
                error.status == UNAUTHORIZED -> Stop(SyncRunErrors.SIGNED_OUT, retry = false)
                error.status == TOO_MANY_REQUESTS || error.status == REQUEST_TIMEOUT -> Stop(SyncRunErrors.RATE_LIMITED, retry = true)
                error.status >= SERVER_ERROR -> Stop(SyncRunErrors.SERVER, retry = true)
                else -> null
            }
        }
        if (stop != null) throw stop
    }

    private val ApiError.status: Int? get() = (this as? ApiError.Http)?.status

    private fun ApiError.code(): String = when (this) {
        is ApiError.Http -> code ?: SyncErrorCodes.http(status)
        else -> SyncErrorCodes.INVALID_RESPONSE
    }

    private class Stop(val code: String, val retry: Boolean) : Exception(code, null, false, false)

    private class Counts {
        var deletesSent = 0
        var uploaded = 0
        var metadataSent = 0
        var downloaded = 0
        var deletedHere = 0
        var conflicts = 0
        var failures = 0

        fun snapshot() = SyncReport(deletesSent, uploaded, metadataSent, downloaded, deletedHere, conflicts, failures)
    }

    private companion object {
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val GONE = 410
        const val UNAUTHORIZED = 401
        const val REQUEST_TIMEOUT = 408
        const val TOO_MANY_REQUESTS = 429
        const val SERVER_ERROR = 500
        const val INVALID_CURSOR_CODE = "invalid_cursor"
    }
}
