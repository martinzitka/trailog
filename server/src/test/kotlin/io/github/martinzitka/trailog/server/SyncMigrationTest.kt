package io.github.martinzitka.trailog.server

import com.zaxxer.hikari.HikariDataSource
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.activities.Lookup
import io.github.martinzitka.trailog.server.db.Database
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.insertUser
import io.github.martinzitka.trailog.server.support.queryLong
import io.github.martinzitka.trailog.server.support.queryOne
import kotlinx.datetime.Instant
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V5 moves ADR 0028's in-row tombstones into `activity_tombstones` and purges their data. Run
 * against a database of its own, migrated to V4 first, with rows of the old shape in it.
 */
class SyncMigrationTest {

    private fun freshDatabase(): HikariDataSource {
        val name = "v5_" + UUID.randomUUID().toString().replace("-", "").take(12)
        TestDatabase.dataSource.connection.use { c -> c.createStatement().use { it.execute("CREATE DATABASE $name") } }
        val base = TestDatabase.config
        val url = base.url.replace(Regex("/[^/?]+(\\?|$)"), "/$name$1")
        return Database.connect(base.copy(url = url, maxPoolSize = 2))
    }

    private fun DataSource.exec(sql: String, vararg params: Any?) {
        connection.use { c ->
            c.prepareStatement(sql).use { st ->
                params.forEachIndexed { i, p -> st.setObject(i + 1, p) }
                st.executeUpdate()
            }
        }
    }

    @Test
    fun `old tombstones become purged tombstones and live rows get a seq`() {
        freshDatabase().use { ds ->
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("4").load().migrate()

            val user = ds.insertUser()
            val deleted = UUID.randomUUID()
            val live = UUID.randomUUID()
            val deletedAt = Instant.parse("2026-03-01T10:00:00Z")
            ds.exec(
                "INSERT INTO activities (user_id, id, type, deleted_at) VALUES (?, ?, 'CYCLING', ?::timestamptz)",
                user, deleted, deletedAt.toString(),
            )
            ds.exec("INSERT INTO activities (user_id, id, type, name) VALUES (?, ?, 'RUNNING', 'kept')", user, live)
            for (id in listOf(deleted, live)) {
                ds.exec(
                    """
                    INSERT INTO raw_points (user_id, activity_id, ordinal, segment_index, time, latitude, longitude)
                    VALUES (?, ?, 0, 0, '2026-03-01T09:00:00Z', 10.5, 20.5)
                    """.trimIndent(),
                    user, id,
                )
            }

            Database.migrate(ds)

            assertEquals(0, ds.queryLong("SELECT count(*) FROM activities WHERE user_id = ? AND id = ?", user, deleted))
            assertEquals(0, ds.queryLong("SELECT count(*) FROM raw_points WHERE user_id = ? AND activity_id = ?", user, deleted))
            assertEquals(1, ds.queryLong("SELECT count(*) FROM raw_points WHERE user_id = ? AND activity_id = ?", user, live))
            val columns = ds.queryLong(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'activities' AND column_name = 'deleted_at'",
            )
            assertEquals(0, columns)

            val repo = ActivityRepository(ds)
            assertEquals(deletedAt, repo.tombstone(user, deleted))
            assertEquals(Lookup.Gone, repo.download(user, deleted))

            assertNull(ds.queryOne("SELECT content_hash FROM activities WHERE user_id = ? AND id = ?", user, live))
            val seq = ds.queryLong("SELECT seq FROM activities WHERE user_id = ? AND id = ?", user, live)
            val tombstoneSeq = ds.queryLong("SELECT seq FROM activity_tombstones WHERE user_id = ? AND id = ?", user, deleted)
            assertTrue(seq > 0 && tombstoneSeq > 0 && seq != tombstoneSeq)

            // The repository fills the missing hash from the stored points when first asked.
            val found = repo.download(user, live) as Lookup.Found
            val activity = found.value.activity
            assertEquals(ContentHash.of(activity.points, activity.samples), found.value.state.contentHash)
            assertNotNull(ds.queryOne("SELECT content_hash FROM activities WHERE user_id = ? AND id = ?", user, live))
        }
    }
}
