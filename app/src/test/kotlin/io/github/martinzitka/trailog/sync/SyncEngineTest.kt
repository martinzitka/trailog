package io.github.martinzitka.trailog.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import io.github.martinzitka.trailog.core.sync.ActivityMetadataDto
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.data.ActivityRepository
import io.github.martinzitka.trailog.data.RecordingSessionEntity
import io.github.martinzitka.trailog.data.SyncErrorCodes
import io.github.martinzitka.trailog.data.SyncMetaEntity
import io.github.martinzitka.trailog.data.SyncStatus
import io.github.martinzitka.trailog.data.TrailogDatabase
import io.github.martinzitka.trailog.data.toDomain
import io.github.martinzitka.trailog.remote.Account
import io.github.martinzitka.trailog.remote.AccountState
import io.github.martinzitka.trailog.remote.FakeAccountPrefs
import io.github.martinzitka.trailog.remote.FakeTokenStore
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.TokenPair
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * [SyncEngine] against a real Room database (Robolectric, in memory) and an in-memory server
 * speaking ADR 0032 through the real [ServerSession] and [SyncApi]. Each test sets up the two sides,
 * runs sync, and checks both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncEngineTest {

    private lateinit var db: TrailogDatabase
    private lateinit var repository: ActivityRepository
    private val server = FakeSyncServer()
    private val tokens = FakeTokenStore()
    private val prefs = FakeAccountPrefs()
    private val clock = AtomicLong(50_000_000)
    private val logs = mutableListOf<String>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), TrailogDatabase::class.java)
            .build()
        repository = ActivityRepository(db) { clock.incrementAndGet() }
    }

    @After
    fun tearDown() = db.close()

    // ---- uploads ----------------------------------------------------------------------------

    @Test
    fun `a new activity is uploaded gzip-compressed, in stored order, and marked synced`() = runTest {
        local(A, track(segments = 2, outOfOrder = true))

        val result = engine().sync()

        assertEquals(1, (result as SyncResult.Completed).report.uploaded)
        val put = server.uploads().single()
        assertEquals("gzip", put.headers[HttpHeaders.ContentEncoding])
        val stored = server.activities.getValue(A)
        // Exactly the stored order, the out-of-order fix included, so both sides hash the same.
        assertEquals(db.rawPointDao().pointsInStoredOrder(A.toString()).map { it.toDomain() }, stored.points)
        val state = db.syncDao().state(A.toString())!!
        assertEquals(SyncStatus.SYNCED.name, state.status)
        assertEquals(stored.hash, state.contentHash)
        assertEquals(stored.seq, state.serverSeq)

        // Nothing left to send: a second run uploads nothing.
        engine().sync()
        assertEquals(1, server.uploads().size)
    }

    @Test
    fun `an upload the server already holds answers 200 and is recorded once`() = runTest {
        val points = track()
        local(A, points)
        // As if an earlier upload went through but its answer was lost on the way back.
        server.seed(A, metadata("Ride", 1_000), points)

        engine().sync()

        assertEquals(1, server.activities.size)
        assertEquals(SyncStatus.SYNCED.name, db.syncDao().state(A.toString())!!.status)
        engine().sync()
        assertEquals(1, server.uploads().size)
    }

    @Test
    fun `a server hash that differs from the local one is flagged, never accepted`() = runTest {
        local(A, track())
        server.hashOverride = "v1:" + "0".repeat(64)

        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.conflicts)
        val state = db.syncDao().state(A.toString())!!
        assertEquals(SyncStatus.CONFLICT.name, state.status)
        assertEquals(SyncErrorCodes.HASH_MISMATCH, state.errorCode)
        assertNull(state.contentHash)

        // Not retried, and not cleared by a later run whatever the feed says.
        server.hashOverride = null
        engine().sync()
        assertEquals(1, server.uploads().size)
        assertEquals(SyncStatus.CONFLICT.name, db.syncDao().state(A.toString())!!.status)
        assertEquals(1, db.syncDao().conflictsFlow().first().size)
    }

    @Test
    fun `a 409 is a conflict, leaves both copies untouched, and is not retried`() = runTest {
        val mine = track()
        local(A, mine)
        val theirs = track(shift = 0.01)
        server.seed(A, metadata("Theirs", 5_000), theirs)

        engine().sync()

        val state = db.syncDao().state(A.toString())!!
        assertEquals(SyncStatus.CONFLICT.name, state.status)
        assertEquals(SyncErrorCodes.CONTENT_CONFLICT, state.errorCode)
        assertEquals(mine, repository.loadForUpload(A.toString())!!.first)
        assertEquals("Ride", db.activityDao().byId(A.toString())!!.name)
        assertEquals(theirs, server.activities.getValue(A).points)
        assertEquals("Theirs", server.activities.getValue(A).metadata.name)

        engine().sync()
        assertEquals(1, server.uploads().size)
        // Still a conflict after the pull saw the server's different hash.
        assertEquals(SyncStatus.CONFLICT.name, db.syncDao().state(A.toString())!!.status)
    }

    @Test
    fun `a 410 means it was deleted elsewhere, so it is deleted here without a new tombstone`() = runTest {
        local(A, track())
        server.deleteFromAnotherDevice(A)

        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.deletedHere)
        assertNull(db.activityDao().byId(A.toString()))
        assertEquals(0, db.rawPointDao().countFor(A.toString()))
        assertNull(db.syncDao().tombstone(A.toString()))
        assertNull(db.syncDao().state(A.toString()))
    }

    @Test
    fun `an activity with a recording session is never uploaded, nor deleted by a tombstone`() = runTest {
        local(A, track())
        db.recordingSessionDao().upsert(
            RecordingSessionEntity(A.toString(), "CYCLING", "RECORDING", 1_000, 0, null),
        )
        engine().sync()
        assertTrue(server.uploads().isEmpty())
        assertEquals(0, db.syncDao().pendingUploadCountFlow().first())

        server.deleteFromAnotherDevice(A)
        engine().sync()
        assertNotNull(db.activityDao().byId(A.toString()))
        assertTrue(db.rawPointDao().countFor(A.toString()) > 0)
    }

    // ---- deletes ----------------------------------------------------------------------------

    @Test
    fun `a local delete writes a tombstone and sends it, also for an id never uploaded`() = runTest {
        local(A, track())
        assertTrue(repository.delete(A.toString()))
        val tombstone = db.syncDao().tombstone(A.toString())!!
        assertFalse(tombstone.pushed)

        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.deletesSent)
        assertTrue(db.syncDao().tombstone(A.toString())!!.pushed)
        assertEquals(Instant.fromEpochMilliseconds(tombstone.deletedAt), server.tombstones.getValue(A).deletedAt)
        assertTrue(server.uploads().isEmpty())
    }

    @Test
    fun `deleting an uploaded activity purges it on the server`() = runTest {
        local(A, track())
        engine().sync()
        assertTrue(A in server.activities)

        repository.delete(A.toString())
        engine().sync()

        assertFalse(A in server.activities)
        assertTrue(A in server.tombstones)
        assertNull(db.syncDao().state(A.toString()))
    }

    @Test
    fun `a tombstone in the feed deletes the activity here, raw points included`() = runTest {
        local(A, track())
        engine().sync()

        server.deleteFromAnotherDevice(A)
        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.deletedHere)
        assertNull(db.activityDao().byId(A.toString()))
        assertEquals(0, db.rawPointDao().countFor(A.toString()))
        assertNull(db.activityStatsDao().byId(A.toString()))
    }

    // ---- metadata ---------------------------------------------------------------------------

    @Test
    fun `a local edit newer than the server's is pushed`() = runTest {
        local(A, track())
        engine().sync()

        repository.updateMetadata(A.toString(), "Evening loop", "Windy", ActivityType.MOUNTAIN_BIKING)
        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.metadataSent)
        val remote = server.activities.getValue(A).metadata
        assertEquals("Evening loop", remote.name)
        assertEquals("Windy", remote.notes)
        assertEquals("MOUNTAIN_BIKING", remote.type)
        val local = db.activityDao().byId(A.toString())!!
        assertEquals(local.updatedAt, db.syncDao().state(A.toString())!!.syncedUpdatedAt)
        // Sent once; nothing to send after.
        engine().sync()
        assertEquals(1, server.base.requests.count { it.method == HttpMethod.Patch })
    }

    @Test
    fun `a server edit newer than the local one is applied here, with its own time`() = runTest {
        local(A, track())
        engine().sync()

        server.editMetadata(A, metadata("Renamed elsewhere", 80_000_000, type = "RUNNING", notes = "From the web"))
        engine().sync()

        val local = db.activityDao().byId(A.toString())!!
        assertEquals("Renamed elsewhere", local.name)
        assertEquals("From the web", local.notes)
        assertEquals("RUNNING", local.type)
        assertEquals(80_000_000L, local.updatedAt)
        // The type changed, so the statistics were recomputed; nothing is sent back.
        assertTrue(server.base.requests.none { it.method == HttpMethod.Patch })
    }

    @Test
    fun `on a tie the server's value is kept on both sides`() = runTest {
        local(A, track())
        engine().sync()
        repository.updateMetadata(A.toString(), "Mine", null, ActivityType.CYCLING)
        val editedAt = db.activityDao().byId(A.toString())!!.updatedAt
        // Another device made a different edit at the very same millisecond, and got there first.
        server.editMetadata(A, metadata("Theirs", editedAt))

        engine().sync()

        assertEquals("Theirs", server.activities.getValue(A).metadata.name)
        assertEquals("Theirs", db.activityDao().byId(A.toString())!!.name)
    }

    @Test
    fun `an edit after a future-dated remote edit still wins`() = runTest {
        local(A, track())
        engine().sync()
        // A device whose clock runs far ahead.
        server.editMetadata(A, metadata("From the future", 90_000_000_000))
        engine().sync()

        repository.updateMetadata(A.toString(), "Corrected", null, ActivityType.CYCLING)
        engine().sync()

        assertEquals("Corrected", server.activities.getValue(A).metadata.name)
        assertEquals("Corrected", db.activityDao().byId(A.toString())!!.name)
    }

    // ---- pull -------------------------------------------------------------------------------

    @Test
    fun `a server activity missing here is downloaded with its points, samples and segments`() = runTest {
        val points = track(segments = 2, outOfOrder = true)
        val samples = listOf(
            SensorSample(points[0].time, SensorType.HEART_RATE, 120.0),
            SensorSample(points[1].time, SensorType.HEART_RATE, 125.0),
        )
        server.seed(B, metadata("Downloaded", 2_000, notes = "Notes"), points, samples)

        val report = (engine().sync() as SyncResult.Completed).report

        assertEquals(1, report.downloaded)
        val activity = db.activityDao().byId(B.toString())!!
        assertEquals("Downloaded", activity.name)
        assertEquals("Notes", activity.notes)
        assertEquals(2_000L, activity.updatedAt)
        val (storedPoints, storedSamples) = repository.loadForUpload(B.toString())!!
        assertEquals(points, storedPoints)
        assertEquals(samples, storedSamples)
        // Stored exactly as the server hashed it, so the two sides agree on the hash.
        assertEquals(server.activities.getValue(B).hash, ContentHash.of(storedPoints, storedSamples))
        val stats = db.activityStatsDao().byId(B.toString())!!
        assertEquals(2, stats.segmentCount)
        assertEquals(SyncStatus.SYNCED.name, db.syncDao().state(B.toString())!!.status)
        // A download is not something to upload back.
        assertTrue(server.uploads().isEmpty())
        assertEquals(0, db.syncDao().pendingUploadCountFlow().first())
    }

    @Test
    fun `the pull stops at a lost connection, keeps the cursor of every applied page, and resumes`() = runTest {
        server.pageSize = 1
        server.seed(B, metadata("One", 1_000), track())
        server.seed(C, metadata("Two", 1_000), track(shift = 0.1))
        server.seed(D, metadata("Three", 1_000), track(shift = 0.2))
        server.changesOfflineFrom = 2

        val first = engine().sync()

        assertEquals(SyncResult.Stopped(SyncRunErrors.NETWORK, retry = true), first)
        val meta = db.syncDao().meta()!!
        assertEquals("1", meta.cursor)
        assertEquals(SyncRunErrors.NETWORK, meta.lastError)
        assertNull(meta.lastSuccessAt)
        // The first page's activity is queued, not yet downloaded: downloads follow the pull.
        assertEquals(SyncStatus.DOWNLOAD.name, db.syncDao().state(B.toString())!!.status)

        server.changesOfflineFrom = null
        val second = engine().sync()

        assertTrue(second is SyncResult.Completed)
        assertEquals("1", server.sinces[2])
        for (id in listOf(B, C, D)) assertNotNull(db.activityDao().byId(id.toString()))
        assertEquals("3", db.syncDao().meta()!!.cursor)
        assertNull(db.syncDao().meta()!!.lastError)
    }

    @Test
    fun `a connection lost mid-run leaves what was done consistent, and the next run finishes`() = runTest {
        local(A, track(), startTime = 1_000)
        local(B, track(shift = 0.1), startTime = 2_000)
        server.uploadOfflineFor = B

        val result = engine().sync()

        assertEquals(SyncResult.Stopped(SyncRunErrors.NETWORK, retry = true), result)
        assertEquals(SyncStatus.SYNCED.name, db.syncDao().state(A.toString())!!.status)
        assertNull(db.syncDao().state(B.toString()))
        assertEquals(1, db.syncDao().pendingUploadCountFlow().first())

        server.uploadOfflineFor = null
        assertTrue(engine().sync() is SyncResult.Completed)
        assertEquals(SyncStatus.SYNCED.name, db.syncDao().state(B.toString())!!.status)
        assertEquals(2, server.activities.size)
    }

    // ---- identity ---------------------------------------------------------------------------

    @Test
    fun `signed out, sync does nothing at all`() = runTest {
        local(A, track())
        val session = ServerSession(
            FakeTokenStore(), FakeAccountPrefs(), server.base.engine, REDIRECT,
            Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined),
        )

        assertEquals(SyncResult.NotSignedIn, engine(session).sync())
        assertTrue(server.base.requests.isEmpty())
        assertNull(db.syncDao().meta())
    }

    @Test
    fun `another account or a sign-out starts the sync state afresh`() = runTest {
        local(A, track())
        repository.delete(A.toString())
        local(B, track(shift = 0.1))
        engine().sync()
        assertTrue(db.syncDao().tombstone(A.toString())!!.pushed)
        assertNotNull(db.syncDao().state(B.toString()))

        // Signed in as somebody else: nothing is marked as on their server yet.
        engine(session(accountId = "u2")).sync()
        assertEquals("u2", db.syncDao().meta()!!.accountId)
        assertEquals(2, server.uploads().size)
        assertEquals(2, server.base.requests.count { it.method == HttpMethod.Delete })

        val engine = engine()
        engine.unbind()
        assertEquals(SyncMetaEntity.EMPTY, db.syncDao().meta())
        assertNull(db.syncDao().state(B.toString()))
        assertFalse(db.syncDao().tombstone(A.toString())!!.pushed)
    }

    // ---- privacy ----------------------------------------------------------------------------

    @Test
    fun `sync logs counts and codes, never a coordinate`() = runTest {
        ShadowLog.clear()
        local(A, track())
        server.seed(B, metadata("Downloaded", 2_000), track(shift = 0.3))
        repository.delete(A.toString())
        local(C, track(shift = 0.5))
        val engine = engine(log = SyncLog.ANDROID)

        engine.sync()
        server.changesOfflineFrom = 1
        engine.sync()

        val lines = ShadowLog.getLogs().filter { it.tag == "TrailogSync" }.map { it.msg }
        assertTrue(lines.isNotEmpty())
        for (line in lines) {
            assertFalse(line, COORDINATE.containsMatchIn(line))
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    private fun session(accountId: String = "u1"): ServerSession {
        tokens.tokens = TokenPair(server.base.validAccess, server.base.validRefresh)
        prefs.serverUrl = server.base.base
        prefs.account = Account(accountId, "alice", null, "user")
        return ServerSession(
            tokens, prefs, server.base.engine, REDIRECT, Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined),
        )
    }

    private fun engine(session: ServerSession = session(), log: SyncLog = SyncLog { logs += it }) = SyncEngine(
        api = SyncApi(session),
        db = db,
        identity = { SyncIdentity.of(session.state.first { it !is AccountState.Loading }) },
        now = { clock.incrementAndGet() },
        log = log,
    )

    private suspend fun local(id: UUID, points: List<RawPoint>, startTime: Long = 1_000, updatedAt: Long = 1_000) {
        repository.importActivity(id.toString(), ActivityType.CYCLING, "Ride", null, startTime, points, emptyList())
        db.activityDao().updateMetadata(id.toString(), "Ride", null, "CYCLING", updatedAt)
    }

    private fun metadata(name: String, updatedAt: Long, type: String = "CYCLING", notes: String = "") =
        ActivityMetadataDto(name = name, notes = notes, type = type, updatedAt = Instant.fromEpochMilliseconds(updatedAt))

    /**
     * A short ride near 50.08 N 14.42 E, one fix a second, [segments] segments. [outOfOrder] swaps
     * two fixes, as a provider sometimes delivers them.
     */
    private fun track(segments: Int = 1, shift: Double = 0.0, outOfOrder: Boolean = false): List<RawPoint> {
        val points = (0 until segments * 5).map { i ->
            RawPoint(
                latitude = 50.0812345 + shift + i * 0.0001,
                longitude = 14.4212345 + i * 0.0001,
                altitude = 250.0 + i,
                accuracy = 4.0,
                time = Instant.fromEpochMilliseconds(1_000_000L + i * 1_000L + (i / 5) * 600_000L),
                speed = 5.0,
                bearing = 45.0,
                pressure = null,
                segmentIndex = i / 5,
                verticalAccuracy = 3.0,
            )
        }
        return if (outOfOrder) points.toMutableList().apply { add(2, removeAt(3)) } else points
    }

    private companion object {
        const val REDIRECT = "io.github.martinzitka.trailog.debug:/oauth2redirect"
        val A: UUID = UUID.fromString("019fdd0d-0000-7000-8000-00000000000a")
        val B: UUID = UUID.fromString("019fdd0d-0000-7000-8000-00000000000b")
        val C: UUID = UUID.fromString("019fdd0d-0000-7000-8000-00000000000c")
        val D: UUID = UUID.fromString("019fdd0d-0000-7000-8000-00000000000d")

        /** Any decimal number with four or more fractional digits, the shape a coordinate takes. */
        val COORDINATE = Regex("""\d+\.\d{4,}""")
    }
}
