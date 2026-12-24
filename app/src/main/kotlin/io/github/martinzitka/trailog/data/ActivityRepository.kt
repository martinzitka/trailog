package io.github.martinzitka.trailog.data

import androidx.room.withTransaction
import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.stats.Statistics
import io.github.martinzitka.trailog.sync.SyncRequester
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * The read/write surface over activities and their derived statistics, and the home of the
 * **recompute path** M1.4 requires: rebuilding the [ActivityStatsEntity] cache from raw points
 * via the single `:core` [Statistics] implementation.
 *
 * This path is why raw points are immutable and sacred (CLAUDE.md): the cache is disposable,
 * and every displayed number is a recomputable view over the raw fixes. When a statistics
 * algorithm improves or a bug is fixed, [recomputeAll] rebuilds every activity's numbers from
 * the fixes that were preserved exactly as the OS delivered them.
 *
 * No coordinates are ever logged here (nothing is logged here); statistics carry none anyway.
 */
class ActivityRepository(
    private val activities: ActivityDao,
    private val points: RawPointDao,
    private val stats: ActivityStatsDao,
    private val sessions: RecordingSessionDao,
    private val samples: SensorSampleDao,
    private val sync: SyncDao,
    private val syncRequester: SyncRequester,
    private val now: () -> Long,
    private val inTransaction: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    /**
     * @param syncRequester told after every local change sync should send: an edit, a delete, an
     *   import. The app passes WorkManager; tests and the paths sync itself uses pass nothing.
     */
    constructor(
        db: TrailogDatabase,
        syncRequester: SyncRequester = SyncRequester.NONE,
        now: () -> Long = { System.currentTimeMillis() },
    ) : this(
        activities = db.activityDao(),
        points = db.rawPointDao(),
        stats = db.activityStatsDao(),
        sessions = db.recordingSessionDao(),
        samples = db.sensorSampleDao(),
        sync = db.syncDao(),
        syncRequester = syncRequester,
        now = now,
        inTransaction = { block -> db.withTransaction(block) },
    )

    /** All activities, most recent first. */
    fun activitiesByRecency(): Flow<List<ActivityEntity>> = activities.allByStartTimeDesc()

    /**
     * All activities with their cached statistics, most recent first — the History screen's
     * backing flow. Rows whose cache has not been built yet come through with null stats and are
     * still listed; the figures are derived data, never a reason to hide a recording.
     */
    fun activitiesWithStatsByRecency(): Flow<List<ActivityWithStats>> =
        activities.allWithStatsByStartTimeDesc()

    /**
     * Every activity as an id and a start time, most recent first — the bulk export worklist.
     * A snapshot, not a flow: an export is one pass over the history as it stands when the user
     * asks for it, not a view that keeps changing under the writer.
     */
    suspend fun activityRefs(): List<ActivityRef> = activities.allRefsByStartTimeDesc()

    /** An activity's cached stats, observed. Null until the first recompute. */
    fun statsFlow(activityId: String): Flow<ActivityStatsEntity?> = stats.byIdFlow(activityId)

    /**
     * One activity with its cached statistics, observed — the Activity detail screen's backing
     * flow. Emits null when the activity does not exist, including after it is deleted, which is
     * how the detail screen learns that it should navigate away.
     */
    fun activityWithStatsFlow(activityId: String): Flow<ActivityWithStats?> =
        activities.withStatsByIdFlow(activityId)

    /**
     * Edit an activity's user-owned metadata. These three fields plus visibility are the *only*
     * mutable parts of an activity (CLAUDE.md's sync model); `updatedAt` is stamped here because
     * it is the last-write-wins clock sync resolves on (ADR 0032).
     *
     * The stamp is the current time, or one millisecond past the stored `updatedAt` if that is
     * later — which happens when sync applied an edit from a device whose clock runs ahead. An edit
     * made here is always newer than what this phone already holds, or it would silently lose to
     * it under last-write-wins.
     *
     * Nothing derived is touched: the type feeds the moving-time threshold, so the cached stats
     * are now stale, and [recompute] is called to rebuild them from the raw points rather than
     * adjusting the cache in place.
     */
    suspend fun updateMetadata(
        activityId: String,
        name: String,
        notes: String?,
        type: ActivityType,
    ) {
        val previous = activities.byId(activityId)?.updatedAt ?: Long.MIN_VALUE
        activities.updateMetadata(
            id = activityId,
            name = name,
            notes = notes?.takeIf { it.isNotBlank() },
            type = type.name,
            updatedAt = maxOf(now(), previous + 1),
        )
        recompute(activityId)
        syncRequester.requestSync()
    }

    /**
     * Delete an activity outright: its metadata, its cached statistics, **its raw points**, its
     * sensor samples, and any recording session row that still points at it. Returns false and
     * touches nothing when no such activity exists.
     *
     * This is the one path that removes raw points, and only ever at the user's explicit request
     * (the detail screen confirms first). "Raw points are immutable and sacred" binds the app, not
     * the person whose location history it is — keeping the fixes of a ride the user deleted would
     * mean holding coordinates they believe are gone. Every delete runs in one transaction so a
     * crash mid-delete cannot leave an activity without its points or points without an activity.
     *
     * The session row is included because leaving it behind produced a session pointing at
     * nothing: harmless in the end — startup recovery finalises it and both of its steps tolerate
     * a missing activity — but it made the app do recovery work on the next launch for a ride the
     * user had already thrown away. Deleting a recording that is *in progress* is a separate
     * matter and is not defended against here: the running service still holds the session in
     * memory and its next heartbeat writes the row back.
     *
     * The same transaction writes a sync tombstone (ADR 0034), so the delete reaches the server
     * and every other device whether or not the user is signed in right now. It holds only the id
     * and the time.
     */
    suspend fun delete(activityId: String): Boolean {
        if (activities.byId(activityId) == null) return false
        inTransaction {
            deleteRows(activityId)
            sync.upsertTombstone(SyncTombstoneEntity(activityId, deletedAt = now(), pushed = false))
        }
        syncRequester.requestSync()
        return true
    }

    /**
     * Apply a delete the user made **on another device**, which sync learned of from the server:
     * a tombstone in the changes feed, or a 410 answering an upload. Removes exactly what [delete]
     * removes, raw points included, but writes no tombstone of its own — the server already has
     * one — and marks any local one as acknowledged.
     *
     * This is still an explicit user delete, made elsewhere (ADR 0012, amended by ADR 0034). It is
     * the only other way raw points are ever removed, and it refuses an activity with a recording
     * session row: a recording in progress or interrupted is never deleted from under the user.
     * Returns true if the activity was deleted. Meant to run inside the caller's transaction.
     */
    suspend fun deleteDeletedElsewhere(activityId: String): Boolean {
        if (sessions.active()?.activityId == activityId) return false
        val existed = activities.byId(activityId) != null
        inTransaction {
            deleteRows(activityId)
            if (sync.tombstone(activityId) != null) sync.markTombstonePushed(activityId)
        }
        return existed
    }

    private suspend fun deleteRows(activityId: String) {
        // Stats and sensor samples cascade from the activity row's foreign key; points have
        // no FK and go first, so no window exists where the activity is gone but its
        // coordinates remain. The sync row has no FK either (ADR 0034).
        points.deleteFor(activityId)
        sessions.delete(activityId)
        activities.delete(activityId)
        sync.deleteState(activityId)
    }

    /**
     * Load an activity as a platform-free domain [Activity] — its metadata, every raw point in
     * time order, and every sensor reading. Returns null when no such activity exists.
     *
     * This is the single place raw points are read into the domain, so the Record screen's live
     * stats, the detail screen, and [recompute] all segment and compute through the one `:core`
     * [Statistics] path — a figure can never be computed two different ways (CLAUDE.md).
     */
    suspend fun loadActivity(activityId: String): Activity? {
        val activity = activities.byId(activityId) ?: return null
        return Activity(
            id = UUID.fromString(activity.id),
            type = ActivityType.valueOf(activity.type),
            name = activity.name,
            points = points.pointsFor(activityId).map { it.toDomain() },
            samples = samples.samplesFor(activityId).mapNotNull { it.toDomainOrNull() },
        )
    }

    /**
     * Append sensor readings to an activity. Additive by design: this never replaces or edits what
     * is already stored, because samples are raw data and as immutable as the fixes beside them.
     *
     * Written in one batch because the callers that have a whole stream in hand — an import, a
     * restored session — have it all at once. The live recording path writes each reading through
     * [SensorSampleDao.insert] as it arrives instead, so a crash costs at most the last one.
     *
     * No coordinates and no readings are logged here; nothing is logged here.
     */
    suspend fun addSamples(activityId: String, incoming: List<SensorSample>) {
        if (incoming.isEmpty()) return
        samples.insertAll(incoming.map { it.toEntity(activityId) })
    }

    /** How many sensor readings an activity holds. */
    suspend fun sampleCount(activityId: String): Int = samples.countFor(activityId)

    /** Whether an activity with this id is already stored — the import's de-duplication check. */
    suspend fun exists(activityId: String): Boolean = activities.byId(activityId) != null

    /**
     * Write one imported activity: its metadata, every raw point, every sensor sample, and its
     * computed statistics. Returns false and touches nothing when the id is already present.
     *
     * **Additive only.** An id that already exists is skipped rather than overwritten, because a
     * re-import would otherwise silently discard the name, notes and type the user corrected after
     * the first run — and those corrections are the whole reason a history gets imported once and
     * then lived with.
     *
     * The whole activity goes in **one transaction**, so an interrupted import can never leave an
     * activity without its points, or points belonging to no activity. That matters more here than
     * anywhere else: an archive can hold years of riding, and a partial write in the middle of it
     * would be both invisible and impossible to resume from correctly.
     *
     * Statistics are computed **inside** the same transaction from the points just written, through
     * the one `:core` implementation. An imported ride's figures are therefore Trailog's own,
     * recomputed from raw data, never the source app's claims — the same rule every recorded
     * activity follows.
     */
    suspend fun importActivity(
        id: String,
        type: ActivityType,
        name: String,
        notes: String?,
        startTime: Long,
        points: List<RawPoint>,
        incoming: List<SensorSample>,
    ): Boolean {
        if (exists(id)) return false
        val at = now()
        inTransaction {
            activities.upsert(
                ActivityEntity(
                    id = id,
                    type = type.name,
                    name = name,
                    notes = notes,
                    startTime = startTime,
                    createdAt = at,
                    updatedAt = at,
                ),
            )
            this.points.insertAll(points.map { it.toEntity(id, recordedAt = at) })
            if (incoming.isNotEmpty()) {
                samples.insertAll(incoming.map { it.toEntity(id) })
            }
            stats.upsert(
                Statistics.compute(
                    Activity(
                        id = UUID.fromString(id),
                        type = type,
                        name = name,
                        points = points,
                        samples = incoming,
                    ),
                ).toEntity(id, at),
            )
        }
        syncRequester.requestSync()
        return true
    }

    /**
     * Write an activity downloaded from the server (ADR 0034): metadata, every raw point and every
     * sensor sample **in the order the server sent them**, and statistics computed here from those
     * points. Returns false and touches nothing when the id is already present.
     *
     * Like [importActivity], one transaction, and additive only. Differences: `updatedAt` is the
     * metadata's own last-write-wins time, not now, so this phone does not claim an edit it never
     * made; and points are inserted in the given order, so reading them back in stored order
     * yields what the server hashed. `recordedAt` on each point is the time of the download: it is
     * when this row was written on this phone, which is what the column means.
     *
     * Times are stored as epoch milliseconds, as everywhere in this database. A fix recorded by
     * Android carries nothing finer, so nothing is lost in practice.
     */
    suspend fun insertDownloaded(
        id: String,
        type: ActivityType,
        name: String,
        notes: String?,
        startTime: Long,
        updatedAt: Long,
        points: List<RawPoint>,
        incoming: List<SensorSample>,
    ): Boolean {
        if (exists(id)) return false
        val at = now()
        inTransaction {
            activities.upsert(
                ActivityEntity(
                    id = id,
                    type = type.name,
                    name = name,
                    notes = notes?.takeIf { it.isNotBlank() },
                    startTime = startTime,
                    createdAt = at,
                    updatedAt = updatedAt,
                ),
            )
            this.points.insertAll(points.map { it.toEntity(id, recordedAt = at) })
            if (incoming.isNotEmpty()) samples.insertAll(incoming.map { it.toEntity(id) })
            stats.upsert(
                Statistics.compute(
                    Activity(id = UUID.fromString(id), type = type, name = name, points = points, samples = incoming),
                ).toEntity(id, at),
            )
        }
        return true
    }

    /**
     * Apply metadata that won last-write-wins elsewhere, keeping its own `updatedAt` rather than
     * stamping a new one — this is not an edit made on this phone. Recomputes the statistics when
     * the type changed, because the moving-time threshold depends on it. Requests no sync.
     */
    suspend fun applySyncedMetadata(
        activityId: String,
        name: String,
        notes: String?,
        type: ActivityType,
        updatedAt: Long,
    ) {
        val before = activities.byId(activityId) ?: return
        activities.updateMetadata(
            id = activityId,
            name = name,
            notes = notes?.takeIf { it.isNotBlank() },
            type = type.name,
            updatedAt = updatedAt,
        )
        if (before.type != type.name) recompute(activityId)
    }

    /**
     * An activity's raw data exactly as stored, in stored order, for upload and hashing — not
     * time order (see [RawPointDao.pointsInStoredOrder]). Null if there is no such activity.
     */
    suspend fun loadForUpload(activityId: String): Pair<List<RawPoint>, List<SensorSample>>? {
        if (activities.byId(activityId) == null) return null
        return points.pointsInStoredOrder(activityId).map { it.toDomain() } to
            samples.samplesInStoredOrder(activityId).mapNotNull { it.toDomainOrNull() }
    }

    /**
     * Recompute one activity's derived statistics from its raw points and overwrite the cache
     * row. Returns false (and touches nothing) when no such activity exists.
     *
     * The raw points are read in time order and grouped into segments by [Statistics], so the
     * result is fully segment-aware — nothing is interpolated across a gap between segments.
     */
    suspend fun recompute(activityId: String): Boolean {
        val domain = loadActivity(activityId) ?: return false
        stats.upsert(Statistics.compute(domain).toEntity(activityId, now()))
        return true
    }

    /**
     * Recompute the activities whose cached statistics are **missing or out of date**, and return
     * how many were rebuilt. A cache row computed by the current [Statistics.ALGORITHM_VERSION] is
     * left alone.
     *
     * This is how an improvement to the statistics reaches activities already recorded. Without
     * it, [recompute] only runs when an activity is finalised or edited, so every older activity
     * would keep its old figures forever. It also fills the rows the 1 → 2 migration left empty.
     *
     * Cheap when there is nothing to do: one query returning no rows. Each activity is rebuilt and
     * stamped on its own, so a run cut short resumes where it stopped on the next launch.
     */
    suspend fun recomputeStale(): Int {
        val ids = activities.idsWithStaleStats(Statistics.ALGORITHM_VERSION)
        for (id in ids) recompute(id)
        return ids.size
    }

    /**
     * Recompute every activity's statistics from raw points. This is the "recompute all derived
     * data from raw points" path: run it after an algorithm change to rebuild the whole cache.
     * Returns the number of activities recomputed.
     */
    suspend fun recomputeAll(): Int {
        val ids = activities.allIds()
        for (id in ids) recompute(id)
        return ids.size
    }
}
