package io.github.martinzitka.trailog.sync

import androidx.room.withTransaction
import io.github.martinzitka.trailog.data.ActivitySyncEntity
import io.github.martinzitka.trailog.data.SyncMetaEntity
import io.github.martinzitka.trailog.data.SyncStatus
import io.github.martinzitka.trailog.data.TrailogDatabase

/** Which server, and which account on it, the sync state belongs to. */
data class SyncIdentity(val server: String, val accountId: String) {
    companion object
}

/**
 * The identity the sync state is bound to changed while a run was going: a sign-out, or a sign-in
 * as someone else. The run stops without writing anything more.
 */
class IdentityChangedException : Exception("sync identity changed")

/**
 * Sync bookkeeping writes, each bound to one [SyncIdentity] (ADR 0034).
 *
 * The state in `activity_sync` and the feed cursor describe one server and one account. Writing a
 * marker under the wrong one would claim an activity is on a server that has never seen it. So
 * every write goes through [guarded], which checks — inside the same transaction — that the bound
 * identity is still the one the run started with. A sign-out or account switch that lands
 * mid-run therefore cannot be overwritten by the run's late results.
 */
class SyncStore(private val db: TrailogDatabase, private val now: () -> Long) {

    private val dao = db.syncDao()

    /** Runs [block] in one transaction, if and only if the state is still bound to [identity]. */
    suspend fun <T> guarded(identity: SyncIdentity, block: suspend () -> T): T = db.withTransaction {
        val meta = dao.meta()
        if (meta?.server != identity.server || meta.accountId != identity.accountId) {
            throw IdentityChangedException()
        }
        block()
    }

    /**
     * Binds the sync state to [identity]. If it was bound to anything else, or to nothing, every
     * per-activity marker and the cursor are dropped first, and every local tombstone is marked
     * unsent: the new server knows none of it. Local activities are untouched — they are simply
     * not uploaded to this server yet.
     */
    suspend fun adopt(identity: SyncIdentity) = db.withTransaction {
        val meta = dao.meta()
        if (meta?.server == identity.server && meta.accountId == identity.accountId) return@withTransaction
        dao.deleteAllStates()
        dao.markAllTombstonesUnpushed()
        dao.upsertMeta(SyncMetaEntity.EMPTY.copy(server = identity.server, accountId = identity.accountId))
    }

    /** Signed out: forget which server the state belonged to, and everything that came with it. */
    suspend fun unbind() = db.withTransaction {
        val meta = dao.meta()
        if (meta == null || meta == SyncMetaEntity.EMPTY) return@withTransaction
        dao.deleteAllStates()
        dao.markAllTombstonesUnpushed()
        dao.upsertMeta(SyncMetaEntity.EMPTY)
    }

    suspend fun cursor(): String? = dao.meta()?.cursor

    suspend fun saveCursor(identity: SyncIdentity, cursor: String?) = guarded(identity) {
        dao.upsertMeta(dao.meta()!!.copy(cursor = cursor))
    }

    suspend fun recordAttempt(identity: SyncIdentity) = guarded(identity) {
        dao.upsertMeta(dao.meta()!!.copy(lastAttemptAt = now()))
    }

    suspend fun recordSuccess(identity: SyncIdentity) = guarded(identity) {
        dao.upsertMeta(dao.meta()!!.copy(lastSuccessAt = now(), lastError = null))
    }

    suspend fun recordError(identity: SyncIdentity, code: String) = guarded(identity) {
        dao.upsertMeta(dao.meta()!!.copy(lastError = code))
    }

    /** Writes one activity's row; call inside [guarded]. */
    suspend fun putState(
        activityId: String,
        status: SyncStatus,
        contentHash: String?,
        serverSeq: Long?,
        syncedUpdatedAt: Long?,
        errorCode: String?,
    ) = dao.upsertState(
        ActivitySyncEntity(
            activityId = activityId,
            status = status.name,
            contentHash = contentHash,
            serverSeq = serverSeq,
            syncedUpdatedAt = syncedUpdatedAt,
            errorCode = errorCode,
            changedAt = now(),
        ),
    )
}
