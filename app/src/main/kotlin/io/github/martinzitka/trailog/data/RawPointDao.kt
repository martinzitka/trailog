package io.github.martinzitka.trailog.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RawPointDao {

    /** Persist one fix. Called on arrival for every location update — never batched. */
    @Insert
    suspend fun insert(point: RawPointEntity)

    /**
     * Persist a whole activity's fixes in one statement — the **import** path only.
     *
     * Recording never uses this, and must not: durability there means each fix reaching the disk as
     * it arrives, so that a crash costs seconds rather than a session (CLAUDE.md). An import is the
     * opposite situation. The points already exist in a file on disk, nothing is lost if the process
     * dies mid-way, and inserting a long ride one row at a time would mean thousands of separate
     * transactions against a database running `synchronous = FULL`.
     */
    @Insert
    suspend fun insertAll(points: List<RawPointEntity>)

    @Query("SELECT COUNT(*) FROM raw_points")
    fun countFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM raw_points WHERE activityId = :activityId")
    suspend fun countFor(activityId: String): Int

    /** The timestamp of the most recent fix of an activity — the recovery gap is measured from it. */
    @Query("SELECT MAX(time) FROM raw_points WHERE activityId = :activityId")
    suspend fun maxTime(activityId: String): Long?

    /** The highest segment index seen for an activity, or null if it has no points yet. */
    @Query("SELECT MAX(segmentIndex) FROM raw_points WHERE activityId = :activityId")
    suspend fun maxSegmentIndex(activityId: String): Int?

    /** All points of one activity in time order — for export. */
    @Query("SELECT * FROM raw_points WHERE activityId = :activityId ORDER BY time ASC")
    suspend fun pointsFor(activityId: String): List<RawPointEntity>

    /**
     * All points of one activity in the order they were stored — the sync upload's order.
     *
     * Not time order: the content hash covers the points in the order given, and raw order is data
     * (fixes may arrive out of order or duplicated, and are kept that way). Insertion order is the
     * one order that is stable — ties in `time` have no defined order in SQL — and a download is
     * inserted in the server's order, so it reads back exactly as it hashed (ADR 0034).
     */
    @Query("SELECT * FROM raw_points WHERE activityId = :activityId ORDER BY id ASC")
    suspend fun pointsInStoredOrder(activityId: String): List<RawPointEntity>

    /**
     * Drop every fix of one activity. The **only** deletion path for raw points, and it exists
     * solely to serve an explicit user delete of the whole activity — made on this phone, or on
     * another device and propagated by sync (ADR 0034).
     *
     * "Raw points are immutable and sacred" (CLAUDE.md) constrains the app, not the user: nothing
     * automatic — no filter, no recompute, no migration — may reach this. But when the user
     * deletes a ride, the fixes must go with it. Leaving orphaned coordinates behind would keep
     * location history the user believes they erased, which is the opposite of this project's
     * point and is not defensible under GDPR either.
     *
     * There is no foreign key from `raw_points` to `activities` (points predate that table and
     * survive independently of it), so this is called explicitly rather than cascading.
     */
    @Query("DELETE FROM raw_points WHERE activityId = :activityId")
    suspend fun deleteFor(activityId: String)

    /** The activity id of the most recently recorded fix, or null if nothing was ever recorded. */
    @Query("SELECT activityId FROM raw_points ORDER BY time DESC LIMIT 1")
    suspend fun latestActivityId(): String?

    /** The most recent fix across everything — drives the live "last fix" diagnostic. */
    @Query("SELECT * FROM raw_points ORDER BY time DESC LIMIT 1")
    fun latestFlow(): Flow<RawPointEntity?>
}
