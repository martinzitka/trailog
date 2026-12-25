package io.github.martinzitka.trailog.server.support

import com.zaxxer.hikari.HikariDataSource
import io.github.martinzitka.trailog.server.config.DatabaseConfig
import io.github.martinzitka.trailog.server.db.Database
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import javax.sql.DataSource

/**
 * One PostGIS container for the whole test run, migrated once. Tests isolate themselves by
 * creating their own users (fresh UUIDs) rather than by truncating, so they can share it.
 *
 * Needs a Docker daemon. `./gradlew check` without one fails here, loudly, by design: the
 * server's tests are only meaningful against real PostgreSQL with PostGIS.
 */
object TestDatabase {
    private val image = DockerImageName.parse("postgis/postgis:17-3.5")
        .asCompatibleSubstituteFor("postgres")

    private val container: PostgreSQLContainer<*> by lazy {
        PostgreSQLContainer(image).apply { start() }
    }

    val config: DatabaseConfig by lazy {
        DatabaseConfig(
            url = container.jdbcUrl,
            user = container.username,
            password = container.password,
            maxPoolSize = 5,
        )
    }

    /** A JDBC URL for another database on the same server, for tests that create their own. */
    fun jdbcUrl(database: String): String =
        "jdbc:postgresql://${container.host}:${container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)}/$database"

    val dataSource: DataSource by lazy {
        val ds: HikariDataSource = Database.connect(config)
        Database.migrate(ds)
        ds
    }
}
