package io.github.martinzitka.trailog.server.privacy

import io.github.martinzitka.trailog.server.support.METRES_PER_DEGREE
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.insertUser
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivacyZoneRepositoryTest {
    private val ds = TestDatabase.dataSource
    private val repo = PrivacyZoneRepository(ds)

    private fun zone(name: String = "Home", latitude: Double = 49.1951234, longitude: Double = 16.6078765, radius: Double = 200.0) =
        PrivacyZone(UUID.randomUUID(), name, latitude, longitude, radius)

    @Test
    fun `create, list, update and delete`() {
        val user = ds.insertUser()
        val home = zone("Home")
        val work = zone("Work", latitude = 49.2, longitude = 16.61, radius = 150.0)
        repo.create(user, home)
        repo.create(user, work)
        assertEquals(listOf(home, work), repo.list(user))

        val moved = home.copy(name = "Home (new)", latitude = -33.8688, longitude = 151.2093, radius = 500.0)
        assertTrue(repo.update(user, moved))
        assertEquals(moved, repo.list(user).first { it.id == home.id })

        assertTrue(repo.delete(user, work.id))
        assertFalse(repo.delete(user, work.id))
        assertEquals(listOf(home.id), repo.list(user).map { it.id })
        assertFalse(repo.update(user, work))
    }

    @Test
    fun `a duplicate id within one user is refused`() {
        val user = ds.insertUser()
        val home = zone()
        repo.create(user, home)
        assertFailsWith<SQLException> { repo.create(user, home.copy(name = "Again")) }
    }

    @Test
    fun `zonesContaining hits inside the radius and misses just outside`() {
        val user = ds.insertUser()
        val home = zone(radius = 200.0)
        repo.create(user, home)
        repo.create(user, zone("Elsewhere", latitude = 50.08, longitude = 14.42))

        fun north(metres: Double) = home.latitude + metres / METRES_PER_DEGREE

        assertEquals(listOf(home.id), repo.zonesContaining(user, home.latitude, home.longitude).map { it.id })
        assertEquals(listOf(home.id), repo.zonesContaining(user, north(190.0), home.longitude).map { it.id })
        assertTrue(repo.zonesContaining(user, north(210.0), home.longitude).isEmpty())
    }

    @Test
    fun `another user cannot see, match, change or delete a zone`() {
        val alice = ds.insertUser()
        val bob = ds.insertUser()
        val home = zone()
        repo.create(alice, home)

        assertTrue(repo.list(bob).isEmpty())
        assertTrue(repo.zonesContaining(bob, home.latitude, home.longitude).isEmpty())
        assertFalse(repo.update(bob, home.copy(name = "Taken")))
        assertFalse(repo.delete(bob, home.id))

        // The same id under another user is a separate zone, not a conflict.
        repo.create(bob, home.copy(name = "Bob's", latitude = 50.0))
        assertEquals(home, repo.list(alice).single())
        assertEquals("Bob's", repo.list(bob).single().name)
    }

    @Test
    fun `invalid zones are rejected`() {
        val bad = listOf<() -> PrivacyZone>(
            { zone(name = "") },
            { zone(name = "x".repeat(PrivacyZone.MAX_NAME_LENGTH + 1)) },
            { zone(latitude = 90.0001) },
            { zone(latitude = Double.NaN) },
            { zone(longitude = -180.5) },
            { zone(radius = 0.0) },
            { zone(radius = -1.0) },
            { zone(radius = 100_000.1) },
            { zone(radius = Double.NaN) },
        )
        for (make in bad) assertFailsWith<IllegalArgumentException> { make() }

        // Boundaries are accepted; the name limit counts characters, not UTF-16 units.
        zone(name = "\uD83C\uDFE0".repeat(PrivacyZone.MAX_NAME_LENGTH), latitude = -90.0, longitude = 180.0, radius = 100_000.0)
            .also { repo.create(ds.insertUser(), it) }

        val user = ds.insertUser()
        assertFailsWith<IllegalArgumentException> { repo.zonesContaining(user, 91.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { repo.zonesContaining(user, 0.0, Double.NaN) }
    }

    @Test
    fun `toString does not reveal the location`() {
        val text = zone().toString()
        assertFalse("49.19" in text || "16.60" in text, text)
    }
}
