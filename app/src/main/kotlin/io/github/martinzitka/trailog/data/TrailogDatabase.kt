package io.github.martinzitka.trailog.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The app's Room database. Holds raw points (written on arrival), sensor samples (a stream of their
 * own, on the track's clock), the single recording session, activity metadata, a derived
 * statistics cache, and sync bookkeeping (ADR 0034). `PRAGMA synchronous = FULL` is set on open:
 * at 1 Hz the write volume is negligible and durability is the whole point (CLAUDE.md), so
 * recently committed fixes must survive power loss rather than sit in the WAL.
 *
 * Schema is exported to `app/schemas/` and committed. Migrations are forward-only and
 * **non-destructive** — the developer's device carries real, irreplaceable recordings, and raw
 * points are immutable and sacred (CLAUDE.md), so a destructive fallback is never configured.
 */
@Database(
    entities = [
        RawPointEntity::class,
        RecordingSessionEntity::class,
        ActivityEntity::class,
        ActivityStatsEntity::class,
        SensorSampleEntity::class,
        SyncTombstoneEntity::class,
        ActivitySyncEntity::class,
        SyncMetaEntity::class,
    ],
    version = 6,
    exportSchema = true,
)
abstract class TrailogDatabase : RoomDatabase() {

    abstract fun rawPointDao(): RawPointDao
    abstract fun recordingSessionDao(): RecordingSessionDao
    abstract fun activityDao(): ActivityDao
    abstract fun activityStatsDao(): ActivityStatsDao
    abstract fun sensorSampleDao(): SensorSampleDao
    abstract fun syncDao(): SyncDao

    companion object {
        @Volatile
        private var instance: TrailogDatabase? = null

        /**
         * Migration 1 → 2: introduce the `activities` and `activity_stats` tables. `raw_points`
         * and `recording_sessions` are untouched, so every fix recorded under version 1 survives.
         *
         * The migration also **backfills** an `activities` row for every activity already present
         * in `raw_points` (the field recordings made under M1.3, before this table existed), so
         * they become visible and recomputable rather than orphaned. The activity type is taken
         * from a still-live recording session where one exists, otherwise it defaults to CYCLING
         * — editable metadata the user can correct later, never touching the sacred raw points.
         * `activity_stats` is left empty; the recompute path fills it on demand.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activities` (" +
                        "`id` TEXT NOT NULL, `type` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`notes` TEXT, `startTime` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_stats` (" +
                        "`activityId` TEXT NOT NULL, `distance` REAL NOT NULL, " +
                        "`elapsedTime` INTEGER NOT NULL, `movingTime` INTEGER NOT NULL, " +
                        "`averageSpeed` REAL NOT NULL, `maxSpeed` REAL NOT NULL, " +
                        "`elevationGain` REAL NOT NULL, `elevationLoss` REAL NOT NULL, " +
                        "`segmentCount` INTEGER NOT NULL, `pointCount` INTEGER NOT NULL, " +
                        "`computedAt` INTEGER NOT NULL, PRIMARY KEY(`activityId`), " +
                        "FOREIGN KEY(`activityId`) REFERENCES `activities`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                // Backfill activities for recordings that predate this table.
                db.execSQL(
                    "INSERT INTO `activities` (id, type, name, notes, startTime, createdAt, updatedAt) " +
                        "SELECT rp.activityId, " +
                        "COALESCE((SELECT s.type FROM recording_sessions s WHERE s.activityId = rp.activityId), 'CYCLING'), " +
                        "'', NULL, MIN(rp.time), MIN(rp.time), MIN(rp.time) " +
                        "FROM raw_points rp GROUP BY rp.activityId",
                )
            }
        }

        /**
         * Migration 2 → 3: introduce the `sensor_samples` table. Purely additive — no existing
         * table is touched, so every raw point and every activity survives untouched, and a device
         * upgrading from version 2 simply gains an empty table.
         *
         * Nothing is backfilled, because there is nothing to backfill from: no activity recorded
         * before this version carries a sensor reading anywhere. Imported activities get theirs
         * from the file they came out of, on the import's first pass.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sensor_samples` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`activityId` TEXT NOT NULL, `time` INTEGER NOT NULL, " +
                        "`type` TEXT NOT NULL, `value` REAL NOT NULL, " +
                        "FOREIGN KEY(`activityId`) REFERENCES `activities`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sensor_samples_activityId_time` " +
                        "ON `sensor_samples` (`activityId`, `time`)",
                )
            }
        }

        /**
         * Migration 3 → 4: record which version of the statistics algorithms computed each cached
         * row. Every existing row was computed before the column existed, by version 1, so that is
         * its default; the startup backfill then sees them as stale and rebuilds them from raw
         * points. Nothing else is touched — the cache is the only thing that changes meaning.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `activity_stats` ADD COLUMN `algorithmVersion` INTEGER NOT NULL DEFAULT 1",
                )
            }
        }

        /**
         * Migration 4 → 5: three nullable columns on `raw_points` for the OS's error estimates of
         * altitude, speed and bearing (ADR 0031). Purely additive: every existing fix keeps every
         * value it had and reads the new columns as null, which is the truth — they were never
         * recorded. Nothing derived changes, so no statistics cache is invalidated.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `raw_points` ADD COLUMN `verticalAccuracy` REAL")
                db.execSQL("ALTER TABLE `raw_points` ADD COLUMN `speedAccuracy` REAL")
                db.execSQL("ALTER TABLE `raw_points` ADD COLUMN `bearingAccuracy` REAL")
            }
        }

        /**
         * Migration 5 → 6: the sync bookkeeping tables (ADR 0034) — local tombstones, per-activity
         * sync state and the single meta row. Purely additive: no existing table is touched, so
         * every raw point, sample and activity survives as it was.
         *
         * Nothing is backfilled. An activity with no sync row is one the server has not
         * acknowledged, which is the truth for everything recorded before sync existed; the first
         * sync after signing in uploads it. Deletes made before this version left no tombstone,
         * and none is needed: those activities were never on a server.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_tombstones` (" +
                        "`activityId` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL, " +
                        "`pushed` INTEGER NOT NULL, PRIMARY KEY(`activityId`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_sync` (" +
                        "`activityId` TEXT NOT NULL, `status` TEXT NOT NULL, `contentHash` TEXT, " +
                        "`serverSeq` INTEGER, `syncedUpdatedAt` INTEGER, `errorCode` TEXT, " +
                        "`changedAt` INTEGER NOT NULL, PRIMARY KEY(`activityId`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_meta` (" +
                        "`id` INTEGER NOT NULL, `server` TEXT, `accountId` TEXT, `cursor` TEXT, " +
                        "`lastSuccessAt` INTEGER, `lastAttemptAt` INTEGER, `lastError` TEXT, " +
                        "PRIMARY KEY(`id`))",
                )
            }
        }

        fun get(context: Context): TrailogDatabase =
            instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }

        private fun build(context: Context): TrailogDatabase =
            Room.databaseBuilder(context, TrailogDatabase::class.java, "trailog.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        // Durability beats throughput at 1 Hz (CLAUDE.md).
                        db.query("PRAGMA synchronous = FULL").close()
                    }
                })
                .build()
    }
}
