package io.github.martinzitka.trailog.server.support

import java.util.UUID
import javax.sql.DataSource

/** Inserts a bare user row and returns its id. Each test makes its own tenants. */
fun DataSource.insertUser(username: String = "u-${UUID.randomUUID()}"): UUID {
    val id = UUID.randomUUID()
    connection.use { c ->
        c.prepareStatement("INSERT INTO users (id, username) VALUES (?, ?)").use {
            it.setObject(1, id)
            it.setString(2, username)
            it.executeUpdate()
        }
    }
    return id
}
