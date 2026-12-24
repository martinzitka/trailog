package io.github.martinzitka.trailog.core.sync

import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ContentHashTest {

    private val p1 = RawPoint(
        latitude = 49.5,
        longitude = 16.25,
        altitude = 300.0,
        accuracy = 5.0,
        time = Instant.parse("2026-01-02T03:04:05.123456Z"),
        speed = 4.5,
        bearing = null,
        pressure = 98_000.0,
        segmentIndex = 0,
        verticalAccuracy = 3.0,
        speedAccuracy = null,
        bearingAccuracy = null,
    )
    private val p2 = RawPoint(
        latitude = -33.875,
        longitude = 151.125,
        altitude = null,
        accuracy = null,
        time = Instant.parse("2026-01-02T03:04:06Z"),
        segmentIndex = 1,
    )
    private val hr = SensorSample(Instant.parse("2026-01-02T03:04:05Z"), SensorType.HEART_RATE, 130.0)

    /**
     * Pinned. These values were computed independently of this implementation, from the byte layout
     * in ContentHash's KDoc (Python `struct` + `hashlib`). If this test fails, the encoding changed:
     * every stored hash just stopped matching. Bump [ContentHash.VERSION] instead.
     */
    @Test
    fun `golden hashes`() {
        assertEquals(
            "v1:d991feacc14b078782dbddf32b7b6d78b722cebdcb5b537b55d08bdbaabb2117",
            ContentHash.of(listOf(p1, p2), listOf(hr)),
        )
        assertEquals(
            "v1:af5570f5a1810b7af78caf4bc70a660f0df51e42baf91d4de5b2328de0e83dfc",
            ContentHash.of(emptyList(), emptyList()),
        )
    }

    @Test
    fun `format is versioned lowercase hex`() {
        val hash = ContentHash.of(listOf(p1), emptyList())
        assertTrue(ContentHash.FORMAT.matches(hash), hash)
        assertTrue(hash.startsWith("v${ContentHash.VERSION}:"))
    }

    @Test
    fun `changing any point field changes the hash`() {
        val base = ContentHash.of(listOf(p1, p2), listOf(hr))
        val variants = listOf(
            p1.copy(latitude = 49.500001),
            p1.copy(longitude = 16.250001),
            p1.copy(altitude = 300.1),
            p1.copy(altitude = null),
            p1.copy(accuracy = 5.5),
            p1.copy(time = Instant.parse("2026-01-02T03:04:05.123457Z")),
            p1.copy(speed = 4.4),
            p1.copy(bearing = 0.0),
            p1.copy(pressure = 98_001.0),
            p1.copy(segmentIndex = 1),
            p1.copy(verticalAccuracy = 3.5),
            p1.copy(speedAccuracy = 0.1),
            p1.copy(bearingAccuracy = 0.1),
        )
        val hashes = variants.map { ContentHash.of(listOf(it, p2), listOf(hr)) }
        hashes.forEach { assertNotEquals(base, it) }
        assertEquals(hashes.size, hashes.toSet().size, "every variant hashes differently")
    }

    @Test
    fun `a present zero is not an absent value`() {
        assertNotEquals(
            ContentHash.of(listOf(p2.copy(altitude = 0.0)), emptyList()),
            ContentHash.of(listOf(p2), emptyList()),
        )
        assertNotEquals(
            ContentHash.of(listOf(p2.copy(altitude = -0.0)), emptyList()),
            ContentHash.of(listOf(p2.copy(altitude = 0.0)), emptyList()),
        )
    }

    @Test
    fun `changing any sample field changes the hash`() {
        val base = ContentHash.of(listOf(p1), listOf(hr))
        listOf(
            hr.copy(value = 131.0),
            hr.copy(type = SensorType.CADENCE),
            hr.copy(time = Instant.parse("2026-01-02T03:04:05.000001Z")),
        ).forEach { assertNotEquals(base, ContentHash.of(listOf(p1), listOf(it))) }
        assertNotEquals(base, ContentHash.of(listOf(p1), emptyList()))
    }

    @Test
    fun `order is data`() {
        assertNotEquals(ContentHash.of(listOf(p1, p2), emptyList()), ContentHash.of(listOf(p2, p1), emptyList()))
        // A duplicated fix is kept, and hashed.
        assertNotEquals(ContentHash.of(listOf(p1), emptyList()), ContentHash.of(listOf(p1, p1), emptyList()))
    }

    @Test
    fun `points and samples are not interchangeable`() {
        // The counts frame each list, so moving the boundary changes the bytes.
        val s2 = hr.copy(type = SensorType.POWER)
        assertNotEquals(
            ContentHash.of(listOf(p1), listOf(hr, s2)),
            ContentHash.of(listOf(p1), listOf(hr)),
        )
    }

    @Test
    fun `sub-microsecond digits do not count`() {
        val nanos = p1.copy(time = Instant.parse("2026-01-02T03:04:05.123456789Z"))
        assertEquals(ContentHash.of(listOf(p1), emptyList()), ContentHash.of(listOf(nanos), emptyList()))
    }

    @Test
    fun `epochMicros floors, before and after the epoch`() {
        assertEquals(0L, ContentHash.epochMicros(Instant.parse("1970-01-01T00:00:00Z")))
        assertEquals(1L, ContentHash.epochMicros(Instant.parse("1970-01-01T00:00:00.000001999Z")))
        assertEquals(-1L, ContentHash.epochMicros(Instant.parse("1969-12-31T23:59:59.999999999Z")))
        assertEquals(-1_000_000L, ContentHash.epochMicros(Instant.parse("1969-12-31T23:59:59Z")))
    }

    @Test
    fun `truncateToMicros agrees with epochMicros`() {
        val t = Instant.parse("2026-01-02T03:04:05.123456789Z")
        assertEquals(Instant.parse("2026-01-02T03:04:05.123456Z"), ContentHash.truncateToMicros(t))
        val before = Instant.parse("1969-12-31T23:59:59.999999999Z")
        assertEquals(Instant.parse("1969-12-31T23:59:59.999999Z"), ContentHash.truncateToMicros(before))
        assertEquals(ContentHash.epochMicros(before), ContentHash.epochMicros(ContentHash.truncateToMicros(before)))
    }

    @Test
    fun `hash is stable across calls and list implementations`() {
        val a = ContentHash.of(listOf(p1, p2), listOf(hr))
        val b = ContentHash.of(ArrayList(listOf(p1, p2)), ArrayList(listOf(hr)))
        assertEquals(a, b)
    }
}
