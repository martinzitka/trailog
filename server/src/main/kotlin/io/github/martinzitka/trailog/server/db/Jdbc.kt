package io.github.martinzitka.trailog.server.db

import kotlinx.datetime.Instant
import kotlinx.datetime.toJavaInstant
import kotlinx.datetime.toKotlinInstant
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/*
 * Small JDBC helpers shared by the repositories. Binding only: nothing here builds SQL text.
 *
 * Timestamps are `timestamptz`, which PostgreSQL keeps to the microsecond. An instant with
 * sub-microsecond digits comes back rounded to the microsecond; fixes from Android carry
 * millisecond times, so nothing real is lost.
 */

internal fun PreparedStatement.setInstant(index: Int, value: Instant?) {
    if (value == null) {
        setNull(index, Types.TIMESTAMP_WITH_TIMEZONE)
    } else {
        setObject(index, OffsetDateTime.ofInstant(value.toJavaInstant(), ZoneOffset.UTC))
    }
}

internal fun PreparedStatement.setNullableDouble(index: Int, value: Double?) {
    if (value == null) setNull(index, Types.DOUBLE) else setDouble(index, value)
}

internal fun PreparedStatement.setUuid(index: Int, value: UUID) = setObject(index, value)

internal fun ResultSet.getInstant(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()

internal fun ResultSet.getNullableDouble(column: String): Double? =
    getDouble(column).takeUnless { wasNull() }

internal fun ResultSet.getUuid(column: String): UUID = getObject(column, UUID::class.java)

/** Length in characters as PostgreSQL's `length()` counts them: code points, not UTF-16 units. */
internal fun String.codePointLength(): Int = codePointCount(0, length)
