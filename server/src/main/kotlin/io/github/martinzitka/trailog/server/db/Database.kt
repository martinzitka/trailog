package io.github.martinzitka.trailog.server.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.martinzitka.trailog.server.config.DatabaseConfig
import org.flywaydb.core.Flyway
import java.sql.Connection
import javax.sql.DataSource

/**
 * The connection pool and schema migrations. Access is plain JDBC with parameterised statements
 * only (ADR 0027): PostGIS functions are SQL, and an ORM would stand between us and them.
 */
object Database {
    fun connect(config: DatabaseConfig): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = config.url
                username = config.user
                password = config.password
                maximumPoolSize = config.maxPoolSize
                isAutoCommit = true
                poolName = "trailog"
            },
        )

    /**
     * Applies pending migrations from `db/migration`. Forward-only: there is no undo.
     *
     * Checks for PostGIS first, because the database login is normally not a superuser and cannot
     * create the extension itself (ADR 0037); Flyway's own error for that is a page of noise.
     */
    fun migrate(dataSource: DataSource) {
        requirePostgis(dataSource)
        Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(true)
            .load()
            .migrate()
    }
}

/**
 * Fails with a message an operator can act on if PostGIS is not in the database and the login
 * cannot add it. A superuser login passes: V1 then creates the extension itself.
 */
internal fun requirePostgis(dataSource: DataSource) {
    val sql = """
        SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'postgis'),
               EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'postgis'),
               (SELECT rolsuper FROM pg_roles WHERE rolname = current_user),
               current_database(),
               current_user
    """.trimIndent()
    dataSource.connection.use { c ->
        c.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next()
                checkPostgis(
                    installed = rs.getBoolean(1),
                    available = rs.getBoolean(2),
                    superuser = rs.getBoolean(3),
                    database = rs.getString(4),
                    user = rs.getString(5),
                )
            }
        }
    }
}

private fun checkPostgis(installed: Boolean, available: Boolean, superuser: Boolean, database: String, user: String) {
    if (installed) return
    check(available) {
        "PostGIS is not available on this PostgreSQL server: install the PostGIS package for its " +
            "PostgreSQL version, then, as a superuser, run CREATE EXTENSION postgis; in database " +
            "'$database' (docs/deployment.md)"
    }
    check(superuser) {
        "The PostGIS extension is missing from database '$database' and '$user' is not a superuser, " +
            "so it cannot create it. As a superuser, connect to '$database' and run " +
            "CREATE EXTENSION postgis; then start again (docs/deployment.md)"
    }
}

/**
 * Runs [block] in one transaction: committed if it returns, rolled back if it throws.
 */
fun <T> DataSource.transaction(block: (Connection) -> T): T =
    connection.use { connection ->
        connection.autoCommit = false
        try {
            block(connection).also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        }
    }
