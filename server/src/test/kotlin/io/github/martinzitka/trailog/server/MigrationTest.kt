package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.insertUser
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MigrationTest {
    private val ds = TestDatabase.dataSource

    private fun query(sql: String): List<String> =
        ds.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    @Test
    fun `postgis is installed`() {
        assertEquals(1, query("SELECT extname FROM pg_extension WHERE extname = 'postgis'").size)
    }

    @Test
    fun `every per-user table carries user_id as the first primary key column`() {
        val tables = listOf(
            "activities", "raw_points", "sensor_samples", "activity_stats", "privacy_zones",
        )
        for (table in tables) {
            val first = query(
                """
                SELECT a.attname FROM pg_index i
                JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                WHERE i.indrelid = '$table'::regclass AND i.indisprimary
                """.trimIndent(),
            )
            assertEquals(listOf("user_id"), first, table)
        }
    }

    @Test
    fun `geometry columns are spatially indexed`() {
        val indexed = query(
            """
            SELECT indexdef FROM pg_indexes
            WHERE tablename IN ('activities', 'privacy_zones') AND indexdef LIKE '%USING gist%'
            """.trimIndent(),
        ).joinToString("\n")
        for (column in listOf("(route)", "(bbox)", "(preview)", "(center)")) {
            assertTrue(column in indexed, column)
        }
    }

    @Test
    fun `usernames are unique regardless of case`() {
        val name = "Rider-${UUID.randomUUID()}"
        ds.insertUser(name)
        assertFailsWith<SQLException> { ds.insertUser(name.uppercase()) }
    }

    @Test
    fun `the same activity id may exist in two tenants`() {
        val id = UUID.randomUUID()
        for (user in listOf(ds.insertUser(), ds.insertUser())) {
            ds.connection.use { c ->
                c.prepareStatement("INSERT INTO activities (user_id, id, type) VALUES (?, ?, 'CYCLING')").use {
                    it.setObject(1, user)
                    it.setObject(2, id)
                    it.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `routes are multilinestrings, one line per segment`() {
        // PostGIS promotes a LineString to a MultiLineString on insert rather than refusing it, so
        // the column type is what is asserted; joining no two segments is the writer's job.
        val types = query(
            """
            SELECT f_geography_column || ':' || type FROM geography_columns
            WHERE f_table_name = 'activities'
            """.trimIndent(),
        )
        assertEquals(listOf("route:MultiLineString"), types)
    }
}
