package io.github.martinzitka.trailog.server.privacy

import io.github.martinzitka.trailog.server.db.codePointLength
import io.github.martinzitka.trailog.server.db.getUuid
import io.github.martinzitka.trailog.server.db.setUuid
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

/**
 * A circle the user wants kept out of anything that leaves their tenant: a centre in degrees and
 * a [radius] in metres. Constructing one validates it against the V1 constraints, so an invalid
 * zone fails here with an [IllegalArgumentException] naming the field, never the value.
 */
data class PrivacyZone(
    val id: UUID,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radius: Double,
) {
    init {
        require(name.codePointLength() in 1..MAX_NAME_LENGTH) { "name must be 1 to $MAX_NAME_LENGTH characters" }
        require(latitude in -90.0..90.0) { "latitude out of range" }
        require(longitude in -180.0..180.0) { "longitude out of range" }
        require(radius > 0.0 && radius <= MAX_RADIUS) { "radius must be in (0, $MAX_RADIUS]" }
    }

    // A zone is where someone lives or works; keep it out of any accidental toString in a log.
    override fun toString(): String = "PrivacyZone(id=$id)"

    companion object {
        const val MAX_NAME_LENGTH: Int = 128

        /** The largest radius V1 accepts, in metres. */
        const val MAX_RADIUS: Double = 100_000.0
    }
}

/**
 * A user's privacy zones (ADR 0028). Tenant-scoped like every repository: each method takes the
 * user id first and every statement filters on it, so another user's zone behaves exactly like
 * one that does not exist.
 */
class PrivacyZoneRepository(private val dataSource: DataSource) {

    /** Stores a new [zone] for [userId]. An id the user already holds is an error. */
    fun create(userId: UUID, zone: PrivacyZone) {
        execute(
            """
            INSERT INTO privacy_zones (user_id, id, name, center, radius)
            VALUES (?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?)
            """.trimIndent(),
        ) { st ->
            st.setUuid(1, userId)
            st.setUuid(2, zone.id)
            st.setString(3, zone.name)
            st.setDouble(4, zone.longitude)
            st.setDouble(5, zone.latitude)
            st.setDouble(6, zone.radius)
        }
    }

    /** All of [userId]'s zones, by name. */
    fun list(userId: UUID): List<PrivacyZone> =
        query("$SELECT WHERE user_id = ? ORDER BY name, id") { st -> st.setUuid(1, userId) }

    /** Replaces name, centre and radius of [userId]'s zone [PrivacyZone.id]; false if absent. */
    fun update(userId: UUID, zone: PrivacyZone): Boolean =
        execute(
            """
            UPDATE privacy_zones
            SET name = ?, center = ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, radius = ?,
                updated_at = now()
            WHERE user_id = ? AND id = ?
            """.trimIndent(),
        ) { st ->
            st.setString(1, zone.name)
            st.setDouble(2, zone.longitude)
            st.setDouble(3, zone.latitude)
            st.setDouble(4, zone.radius)
            st.setUuid(5, userId)
            st.setUuid(6, zone.id)
        } == 1

    /** Deletes [userId]'s zone [id]; false if absent. */
    fun delete(userId: UUID, id: UUID): Boolean =
        execute("DELETE FROM privacy_zones WHERE user_id = ? AND id = ?") { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
        } == 1

    /**
     * [userId]'s zones whose circle contains the point, measured on the WGS84 spheroid. A point
     * exactly on the edge counts as inside.
     */
    fun zonesContaining(userId: UUID, latitude: Double, longitude: Double): List<PrivacyZone> {
        require(latitude in -90.0..90.0) { "latitude out of range" }
        require(longitude in -180.0..180.0) { "longitude out of range" }
        return query(
            """
            $SELECT
            WHERE user_id = ? AND ST_DWithin(center, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, radius)
            ORDER BY name, id
            """.trimIndent(),
        ) { st ->
            st.setUuid(1, userId)
            st.setDouble(2, longitude)
            st.setDouble(3, latitude)
        }
    }

    private fun execute(sql: String, bind: (PreparedStatement) -> Unit): Int =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                bind(st)
                st.executeUpdate()
            }
        }

    private fun query(sql: String, bind: (PreparedStatement) -> Unit): List<PrivacyZone> =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                bind(st)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toZone()) } }
            }
        }

    private fun ResultSet.toZone() = PrivacyZone(
        id = getUuid("id"),
        name = getString("name"),
        latitude = getDouble("latitude"),
        longitude = getDouble("longitude"),
        radius = getDouble("radius"),
    )

    private companion object {
        /** A constant column list, never data: concatenating it builds no SQL from input. */
        const val SELECT =
            "SELECT id, name, ST_Y(center::geometry) AS latitude, ST_X(center::geometry) AS longitude, radius " +
                "FROM privacy_zones"
    }
}
