package io.github.martinzitka.trailog.server.support

import javax.sql.DataSource

/** The first column of the single row [sql] returns, with [params] bound in order. */
fun DataSource.queryOne(sql: String, vararg params: Any?): Any? =
    connection.use { c ->
        c.prepareStatement(sql).use { st ->
            params.forEachIndexed { i, p -> st.setObject(i + 1, p) }
            st.executeQuery().use { rs ->
                check(rs.next()) { "no row" }
                rs.getObject(1)
            }
        }
    }

fun DataSource.queryLong(sql: String, vararg params: Any?): Long = (queryOne(sql, *params) as Number).toLong()
