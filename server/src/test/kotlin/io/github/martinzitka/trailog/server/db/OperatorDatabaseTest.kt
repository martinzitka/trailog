package io.github.martinzitka.trailog.server.db

import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.config.DatabaseConfig
import io.github.martinzitka.trailog.server.support.TestDatabase
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The database an operator hands Trailog (ADR 0037, docs/deployment.md): an ordinary login that
 * owns its database and is not a superuser, with PostGIS created beforehand by a superuser.
 */
class OperatorDatabaseTest {
    private val admin = TestDatabase.config

    /** Runs [statements] as the container's superuser, in its own database or in [database]. */
    private fun asSuperuser(database: String?, vararg statements: String) {
        val url = database?.let(TestDatabase::jdbcUrl) ?: admin.url
        DriverManager.getConnection(url, admin.user, admin.password).use { c ->
            c.createStatement().use { st -> statements.forEach { st.execute(it) } }
        }
    }

    /** A fresh non-superuser login owning a fresh database; returns its connection settings. */
    private fun operatorDatabase(withPostgis: Boolean): DatabaseConfig {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val role = "trailog_$suffix"
        val database = "trailog_$suffix"
        val password = Secrets.token()
        TestDatabase.dataSource // starts the container
        asSuperuser(
            null,
            "CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '$password'",
            "CREATE DATABASE $database OWNER $role",
        )
        if (withPostgis) asSuperuser(database, "CREATE EXTENSION postgis")
        return DatabaseConfig(TestDatabase.jdbcUrl(database), role, password, maxPoolSize = 2)
    }

    @Test
    fun `migrations run as a non-superuser once the operator has created postgis`() {
        val config = operatorDatabase(withPostgis = true)
        Database.connect(config).use { ds ->
            Database.migrate(ds)
            ds.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname = current_user").use {
                        it.next()
                        assertFalse(it.getBoolean(1), "the test must run as a non-superuser")
                    }
                    st.executeQuery("SELECT count(*) FROM flyway_schema_history WHERE NOT success").use {
                        it.next()
                        assertEquals(0, it.getInt(1))
                    }
                    // The schema works: PostGIS types and functions are usable by the owner.
                    st.executeQuery("SELECT ST_AsText(ST_GeogFromText('POINT(14.4 50.1)')::geometry)").use {
                        it.next()
                        assertEquals("POINT(14.4 50.1)", it.getString(1))
                    }
                }
            }
            // Running again is a no-op, as on every later start.
            Database.migrate(ds)
        }
    }

    @Test
    fun `without postgis a non-superuser is told what the operator must do`() {
        val config = operatorDatabase(withPostgis = false)
        Database.connect(config).use { ds ->
            val e = assertFailsWith<IllegalStateException> { Database.migrate(ds) }
            val message = e.message!!
            assertTrue("CREATE EXTENSION postgis" in message, message)
            assertTrue(config.user in message && "not a superuser" in message, message)
            // Nothing was half-applied: Flyway never ran.
            ds.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT to_regclass('flyway_schema_history') IS NULL").use {
                        it.next()
                        assertTrue(it.getBoolean(1))
                    }
                }
            }
        }
    }
}
