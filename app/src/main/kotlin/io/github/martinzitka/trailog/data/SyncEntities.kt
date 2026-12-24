package io.github.martinzitka.trailog.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/*
 * What the phone knows about its sync with the server (ADR 0034). None of these tables holds a
 * coordinate, a name or a note: ids, hashes, sequence numbers, times and short error codes only.
 * Everything here is bookkeeping that can be thrown away — dropping all three tables loses no data,
 * it only makes the next sync re-check everything against the server.
 */

/**
 * An activity the user deleted on this phone, kept until the server has been told.
 *
 * Written in the same transaction as the delete itself ([ActivityRepository.delete]), so a delete
 * can never happen without the phone remembering to propagate it. Holds the id and the time and
 * nothing else; the activity's data is already gone.
 *
 * @property deletedAt epoch millis of the delete, on this phone's clock; sent as `deletedAt`.
 * @property pushed true once the current server answered 204. Reset to false when the phone is
 *   bound to a different server or account, so that one hears about the delete too.
 */
@Entity(tableName = "sync_tombstones")
data class SyncTombstoneEntity(
    @PrimaryKey val activityId: String,
    val deletedAt: Long,
    val pushed: Boolean,
)

/**
 * Where one activity stands with the server the phone is bound to ([SyncMetaEntity]).
 *
 * No row means "never synced": a local activity with no row is waiting to be uploaded. A row can
 * exist without a local activity only in [SyncStatus.DOWNLOAD], for an activity the changes feed
 * announced and the phone has yet to fetch. There is deliberately no foreign key to `activities`
 * for that reason; every delete path removes the row explicitly.
 *
 * @property status a [SyncStatus] name.
 * @property contentHash the content hash the server is known to hold *and* that matches this
 *   phone's raw data; null until that is established. For a [SyncStatus.DOWNLOAD] row, the hash the
 *   server announced, which the download is checked against.
 * @property serverSeq the server's change sequence number last seen for this activity.
 * @property syncedUpdatedAt the metadata version (epoch millis of `updatedAt`) the server is known
 *   to hold. A local `updatedAt` later than this is an edit still to be sent.
 * @property errorCode why the last attempt failed or why this is a conflict: a short machine code
 *   ([SyncErrorCodes]), never a value or a server message.
 * @property changedAt epoch millis this row was last written.
 */
@Entity(tableName = "activity_sync")
data class ActivitySyncEntity(
    @PrimaryKey val activityId: String,
    val status: String,
    val contentHash: String?,
    val serverSeq: Long?,
    val syncedUpdatedAt: Long?,
    val errorCode: String?,
    val changedAt: Long,
)

/** The states of an [ActivitySyncEntity]. Stored by name. */
enum class SyncStatus {
    /** The server holds exactly this phone's raw data; metadata is pushed when edited. */
    SYNCED,

    /**
     * The server holds different raw data under this id (a 409, or a hash that does not match).
     * A correct client never causes it. Shown to the user and never resolved automatically:
     * neither copy is overwritten, and nothing is retried.
     */
    CONFLICT,

    /** The last upload was refused for a reason other than a conflict. Retried on the next run. */
    FAILED,

    /** Announced by the changes feed, not yet downloaded. Retried until it is. */
    DOWNLOAD,
}

/** The per-activity error codes in [ActivitySyncEntity.errorCode], besides the server's own codes. */
object SyncErrorCodes {
    /** The server stored the upload, but reports a content hash other than the phone's own. */
    const val HASH_MISMATCH = "hash_mismatch"

    /** The server answered 409: it holds different raw data under this id. */
    const val CONTENT_CONFLICT = "content_conflict"

    /** The changes feed announced a hash that differs from the phone's copy. */
    const val FEED_CONFLICT = "feed_conflict"

    /** A download or a response the phone could not accept (failed validation, wrong hash). */
    const val INVALID_RESPONSE = "invalid_response"

    /** An error status the server sent without a code of its own. */
    fun http(status: Int) = "http_$status"
}

/**
 * The single row of sync bookkeeping: which server and account the rest of the sync state belongs
 * to, how far the changes feed has been read, and how the last run went.
 *
 * @property server the normalised server URL the state was built against, or null when unbound.
 * @property accountId the account id on that server (`/me`), or null when unbound.
 * @property cursor the changes-feed cursor to send as `since`, opaque; null to read from the start.
 * @property lastSuccessAt epoch millis the last run completed, or null.
 * @property lastAttemptAt epoch millis the last run started, or null.
 * @property lastError why the last run stopped early, a short code, or null if it did not.
 */
@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey val id: Int = SINGLE_ROW,
    val server: String?,
    val accountId: String?,
    val cursor: String?,
    val lastSuccessAt: Long?,
    val lastAttemptAt: Long?,
    val lastError: String?,
) {
    companion object {
        const val SINGLE_ROW = 0

        /** No identity, no progress: the state before the first sync and after a sign-out. */
        val EMPTY = SyncMetaEntity(
            server = null,
            accountId = null,
            cursor = null,
            lastSuccessAt = null,
            lastAttemptAt = null,
            lastError = null,
        )
    }
}

/** An activity in [SyncStatus.CONFLICT], with what the status screen needs to name it. */
data class ConflictedActivity(
    val id: String,
    val name: String,
    val type: String,
    val startTime: Long,
    val errorCode: String?,
)

/** An activity whose metadata is to be pushed, as it stands locally. */
data class MetadataToPush(
    val id: String,
    val name: String,
    val notes: String?,
    val type: String,
    val updatedAt: Long,
)
