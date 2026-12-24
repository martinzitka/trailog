package io.github.martinzitka.trailog.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Sync bookkeeping (ADR 0034). Reads and writes ids, hashes, sequence numbers and times; never a
 * coordinate. Activities with a recording session row — recording, paused, stopping or interrupted
 * — are excluded from every worklist: an unfinished recording never syncs.
 */
@Dao
interface SyncDao {

    // ---- meta ----

    @Query("SELECT * FROM sync_meta WHERE id = 0")
    suspend fun meta(): SyncMetaEntity?

    @Query("SELECT * FROM sync_meta WHERE id = 0")
    fun metaFlow(): Flow<SyncMetaEntity?>

    @Upsert
    suspend fun upsertMeta(meta: SyncMetaEntity)

    // ---- tombstones ----

    @Upsert
    suspend fun upsertTombstone(tombstone: SyncTombstoneEntity)

    @Query("SELECT * FROM sync_tombstones WHERE activityId = :activityId")
    suspend fun tombstone(activityId: String): SyncTombstoneEntity?

    @Query("SELECT * FROM sync_tombstones WHERE pushed = 0 ORDER BY deletedAt")
    suspend fun unpushedTombstones(): List<SyncTombstoneEntity>

    @Query("UPDATE sync_tombstones SET pushed = 1 WHERE activityId = :activityId")
    suspend fun markTombstonePushed(activityId: String)

    /** A new server or account has not heard of any delete yet. */
    @Query("UPDATE sync_tombstones SET pushed = 0")
    suspend fun markAllTombstonesUnpushed()

    // ---- per-activity state ----

    @Query("SELECT * FROM activity_sync WHERE activityId = :activityId")
    suspend fun state(activityId: String): ActivitySyncEntity?

    @Upsert
    suspend fun upsertState(state: ActivitySyncEntity)

    @Query("DELETE FROM activity_sync WHERE activityId = :activityId")
    suspend fun deleteState(activityId: String)

    @Query("DELETE FROM activity_sync")
    suspend fun deleteAllStates()

    /**
     * Finished activities the server has not acknowledged: never synced, or whose last upload
     * failed for a reason other than a conflict. Oldest first, so a backlog goes up in order.
     */
    @Query(
        "SELECT a.id FROM activities a LEFT JOIN activity_sync s ON s.activityId = a.id " +
            "WHERE a.id NOT IN (SELECT activityId FROM recording_sessions) " +
            "AND (s.activityId IS NULL OR (s.status = 'FAILED' AND s.contentHash IS NULL)) " +
            "ORDER BY a.startTime",
    )
    suspend fun idsToUpload(): List<String>

    /** Synced activities whose metadata was edited here since the server last confirmed it. */
    @Query(
        "SELECT a.id, a.name, a.notes, a.type, a.updatedAt FROM activities a " +
            "JOIN activity_sync s ON s.activityId = a.id " +
            "WHERE a.id NOT IN (SELECT activityId FROM recording_sessions) " +
            "AND s.contentHash IS NOT NULL AND s.status != 'CONFLICT' " +
            "AND (s.syncedUpdatedAt IS NULL OR a.updatedAt > s.syncedUpdatedAt)",
    )
    suspend fun metadataToPush(): List<MetadataToPush>

    /** Activities the changes feed announced and the phone has yet to download. */
    @Query("SELECT * FROM activity_sync WHERE status = 'DOWNLOAD' ORDER BY serverSeq")
    suspend fun pendingDownloads(): List<ActivitySyncEntity>

    /** How many finished activities have an upload or a metadata edit still to send. */
    @Query(
        "SELECT COUNT(*) FROM activities a LEFT JOIN activity_sync s ON s.activityId = a.id " +
            "WHERE a.id NOT IN (SELECT activityId FROM recording_sessions) " +
            "AND (s.activityId IS NULL " +
            "OR (s.status = 'FAILED' AND s.contentHash IS NULL) " +
            "OR (s.contentHash IS NOT NULL AND s.status != 'CONFLICT' " +
            "AND (s.syncedUpdatedAt IS NULL OR a.updatedAt > s.syncedUpdatedAt)))",
    )
    fun pendingUploadCountFlow(): Flow<Int>

    /** How many activities failed to upload or download, conflicts aside. */
    @Query("SELECT COUNT(*) FROM activity_sync WHERE errorCode IS NOT NULL AND status != 'CONFLICT'")
    fun failedCountFlow(): Flow<Int>

    /** Every activity in conflict, most recent first, for the status screen. */
    @Query(
        "SELECT a.id, a.name, a.type, a.startTime, s.errorCode FROM activity_sync s " +
            "JOIN activities a ON a.id = s.activityId WHERE s.status = 'CONFLICT' " +
            "ORDER BY a.startTime DESC",
    )
    fun conflictsFlow(): Flow<List<ConflictedActivity>>
}
