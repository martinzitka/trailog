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

    /** Applies pending migrations from `db/migration`. Forward-only: there is no undo. */
    fun migrate(dataSource: DataSource) {
        Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(true)
            .load()
            .migrate()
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
