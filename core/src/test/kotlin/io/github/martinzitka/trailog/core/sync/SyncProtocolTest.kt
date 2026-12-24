package io.github.martinzitka.trailog.core.sync

import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import kotlinx.datetime.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SyncProtocolTest {
    private val t0 = Instant.parse("2026-05-01T08:00:00.250Z")
    private val id = UUID.fromString("01890a5d-ac96-774b-bcce-b302099a8057")

    private fun fix(i: Int, segment: Int) = RawPoint(
        latitude = 10.0 + i * 1e-4,
        longitude = 20.0 + i * 1e-4,
        altitude = if (i % 2 == 0) 100.0 + i else null,
        accuracy = 4.0,
        time = t0 + i.seconds,
        speed = if (i % 3 == 0) null else 3.5,
        bearing = 90.0,
        pressure = if (i % 2 == 0) 98_000.0 else null,
        segmentIndex = segment,
        verticalAccuracy = 2.0,
        speedAccuracy = if (i % 2 == 0) 0.2 else null,
        bearingAccuracy = 7.5,
    )

    private val points = List(5) { fix(it, 0) } + List(4) { fix(it + 100, 1) } + fix(200, 3)
    private val samples = listOf(
        SensorSample(t0, SensorType.HEART_RATE, 120.0),
        SensorSample(t0 + 1.seconds, SensorType.POWER, 250.5),
        SensorSample(t0 + 1.seconds, SensorType.HEART_RATE, 121.0),
    )
    private val metadata = ActivityMetadata(
        name = "Loop – ěščř",
        notes = "line one\nline two",
        type = ActivityType.MOUNTAIN_BIKING,
        visibility = Visibility.PRIVATE,
        updatedAt = t0 + 3600.seconds,
    )
    private val sync = SyncActivity(
        Activity(id, metadata.type, metadata.name, points, samples),
        metadata,
    )

    // --- Serialization --------------------------------------------------------------------

    @Test
    fun `an upload round trips through JSON and back to the same activity`() {
        val text = SyncJson.encodeToString(sync.toUploadDto())
        val decoded = SyncJson.decodeFromString<ActivityUploadDto>(text)
        assertEquals(sync.toUploadDto(), decoded)
        assertEquals(sync, SyncValidation.upload(id, decoded))
    }

    @Test
    fun `segment boundaries survive the wire`() {
        val decoded = SyncValidation.upload(id, SyncJson.decodeFromString(SyncJson.encodeToString(sync.toUploadDto())))
        val before = sync.activity.segments()
        val after = decoded.activity.segments()
        assertEquals(listOf(0, 1, 3), after.map { it.index })
        assertEquals(before, after)
        assertEquals(points.map { it.segmentIndex }, decoded.activity.points.map { it.segmentIndex })
    }

    @Test
    fun `every response body round trips`() {
        val state = ActivityStateDto(id, 42, ContentHash.of(points, samples), t0, t0 + 200.seconds, metadata.toDto())
        assertEquals(state, SyncJson.decodeFromString(SyncJson.encodeToString(state)))

        val download = ActivityDownloadDto(
            id, 42, state.contentHash, t0, t0 + 200.seconds, metadata.toDto(),
            points.map { it.toDto() }, samples.map { it.toDto() },
        )
        val back = SyncJson.decodeFromString<ActivityDownloadDto>(SyncJson.encodeToString(download))
        assertEquals(download, back)
        assertEquals(sync, SyncValidation.download(back))

        val changes = SyncChangesDto(
            entries = listOf(
                SyncChangeDto(id, 7, metadata = metadata.toDto(), contentHash = state.contentHash, startTime = t0, endTime = t0),
                SyncChangeDto(UUID.randomUUID(), 9, deleted = true, deletedAt = t0),
            ),
            nextCursor = "9",
            hasMore = false,
        )
        assertEquals(changes, SyncJson.decodeFromString(SyncJson.encodeToString(changes)))

        val error = SyncErrorDto("invalid_field", "points[3].latitude")
        assertEquals(error, SyncJson.decodeFromString(SyncJson.encodeToString(error)))
    }

    @Test
    fun `absent values are omitted and instants are ISO-8601`() {
        val dto = RawPointDto(time = Instant.parse("2026-05-01T08:00:00.123456Z"), latitude = 1.5, longitude = 2.5)
        val text = SyncJson.encodeToString(dto)
        assertFalse("null" in text, text)
        assertFalse("altitude" in text, text)
        assertTrue("\"segmentIndex\":0" in text, text)
        assertTrue("\"time\":\"2026-05-01T08:00:00.123456Z\"" in text, text)
        val tombstone = SyncJson.encodeToString(SyncChangeDto(id, 1, deleted = true, deletedAt = t0))
        assertFalse("metadata" in tombstone, tombstone)
        assertTrue("\"id\":\"$id\"" in tombstone, tombstone)
    }

    @Test
    fun `unknown keys are ignored and missing optionals default`() {
        val text = """
            {"metadata":{"name":"x","type":"RUNNING","updatedAt":"2026-05-01T08:00:00Z","future":1},
             "points":[{"time":"2026-05-01T08:00:00Z","latitude":1.0,"longitude":2.0,"newField":"y"}],
             "extra":{"nested":true}}
        """.trimIndent()
        val dto = SyncJson.decodeFromString<ActivityUploadDto>(text)
        assertEquals("", dto.metadata.notes)
        assertEquals("private", dto.metadata.visibility)
        assertEquals(0, dto.points.single().segmentIndex)
        assertNull(dto.points.single().altitude)
        assertEquals(emptyList(), dto.samples)
    }

    @Test
    fun `non-finite numbers are not JSON`() {
        val text = """{"time":"2026-05-01T08:00:00Z","latitude":NaN,"longitude":2.0}"""
        assertFailsWith<SerializationException> { SyncJson.decodeFromString<RawPointDto>(text) }
    }

    @Test
    fun `ids must be canonical UUIDs`() {
        val ok = """{"id":"${id.toString().uppercase()}","seq":1,"deleted":true}"""
        assertEquals(id, SyncJson.decodeFromString<SyncChangeDto>(ok).id)
        for (bad in listOf("1-2-3-4-5", "not-a-uuid", "", "${id}0")) {
            assertFailsWith<SerializationException>(bad) {
                SyncJson.decodeFromString<SyncChangeDto>("""{"id":"$bad","seq":1}""")
            }
        }
        assertNull(parseUuidOrNull("1-2-3-4-5"))
        assertEquals(id, parseUuidOrNull(id.toString()))
    }

    // --- Validation -----------------------------------------------------------------------

    private fun uploadWith(
        points: List<RawPointDto> = this.points.map { it.toDto() },
        samples: List<SensorSampleDto> = this.samples.map { it.toDto() },
        metadata: ActivityMetadataDto = this.metadata.toDto(),
    ) = ActivityUploadDto(metadata, points, samples)

    private fun assertInvalid(field: String, dto: ActivityUploadDto) {
        val e = assertFailsWith<SyncValidationException> { SyncValidation.upload(id, dto) }
        assertEquals(field, e.field)
        assertEquals("invalid field: $field", e.message)
    }

    @Test
    fun `each invalid point field is named, with its index`() {
        val good = points.map { it.toDto() }
        fun withThird(p: RawPointDto) = good.toMutableList().also { it[2] = p }
        val p = good[2]
        assertInvalid("points[2].latitude", uploadWith(withThird(p.copy(latitude = 90.0001))))
        assertInvalid("points[2].latitude", uploadWith(withThird(p.copy(latitude = Double.NaN))))
        assertInvalid("points[2].longitude", uploadWith(withThird(p.copy(longitude = -180.5))))
        assertInvalid("points[2].longitude", uploadWith(withThird(p.copy(longitude = Double.POSITIVE_INFINITY))))
        assertInvalid("points[2].segmentIndex", uploadWith(withThird(p.copy(segmentIndex = -1))))
        assertInvalid("points[2].altitude", uploadWith(withThird(p.copy(altitude = Double.NaN))))
        assertInvalid("points[2].accuracy", uploadWith(withThird(p.copy(accuracy = Double.NaN))))
        assertInvalid("points[2].speed", uploadWith(withThird(p.copy(speed = Double.NaN))))
        assertInvalid("points[2].bearing", uploadWith(withThird(p.copy(bearing = Double.NEGATIVE_INFINITY))))
        assertInvalid("points[2].pressure", uploadWith(withThird(p.copy(pressure = Double.NaN))))
        assertInvalid("points[2].verticalAccuracy", uploadWith(withThird(p.copy(verticalAccuracy = Double.NaN))))
        assertInvalid("points[2].speedAccuracy", uploadWith(withThird(p.copy(speedAccuracy = Double.NaN))))
        assertInvalid("points[2].bearingAccuracy", uploadWith(withThird(p.copy(bearingAccuracy = Double.NaN))))
        assertInvalid("points[2].time", uploadWith(withThird(p.copy(time = Instant.parse("1899-12-31T23:59:59Z")))))
        assertInvalid("points[2].time", uploadWith(withThird(p.copy(time = Instant.parse("+10000-01-01T00:00:00Z")))))
    }

    @Test
    fun `boundary values are accepted`() {
        val edges = listOf(
            RawPointDto(SyncLimits.MIN_TIME, -90.0, -180.0),
            RawPointDto(SyncLimits.MAX_TIME, 90.0, 180.0, segmentIndex = Int.MAX_VALUE),
        )
        val name = "n".repeat(SyncLimits.MAX_NAME_LENGTH)
        val notes = "\uD83D\uDEB4".repeat(SyncLimits.MAX_NOTES_LENGTH) // one code point, two chars
        val result = SyncValidation.upload(id, uploadWith(edges, metadata = metadata.toDto().copy(name = name, notes = notes)))
        assertEquals(2, result.activity.points.size)
        assertEquals(notes, result.metadata.notes)
    }

    @Test
    fun `invalid samples and metadata are named`() {
        val s = samples.first().toDto()
        assertInvalid("samples[0].type", uploadWith(samples = listOf(s.copy(type = "BLOOD_OXYGEN"))))
        assertInvalid("samples[0].value", uploadWith(samples = listOf(s.copy(value = Double.NaN))))
        assertInvalid("samples[0].time", uploadWith(samples = listOf(s.copy(time = Instant.parse("1800-01-01T00:00:00Z")))))

        val m = metadata.toDto()
        assertInvalid("metadata.name", uploadWith(metadata = m.copy(name = "x".repeat(SyncLimits.MAX_NAME_LENGTH + 1))))
        assertInvalid("metadata.notes", uploadWith(metadata = m.copy(notes = "x".repeat(SyncLimits.MAX_NOTES_LENGTH + 1))))
        assertInvalid("metadata.type", uploadWith(metadata = m.copy(type = "cycling")))
        assertInvalid("metadata.visibility", uploadWith(metadata = m.copy(visibility = "public")))
        assertInvalid("metadata.updatedAt", uploadWith(metadata = m.copy(updatedAt = Instant.parse("1800-01-01T00:00:00Z"))))

        val patch = assertFailsWith<SyncValidationException> { SyncValidation.metadata(m.copy(type = "?"), field = "body") }
        assertEquals("body.type", patch.field)
    }

    @Test
    fun `validation messages never carry a value`() {
        val e = assertFailsWith<SyncValidationException> {
            SyncValidation.upload(id, uploadWith(listOf(RawPointDto(t0, 91.123456, 16.654321))))
        }
        assertFalse("91.12" in e.message.orEmpty())
        assertFalse("16.65" in e.toString())
    }

    @Test
    fun `metadata maps both ways and the hash ignores it`() {
        assertEquals(metadata, SyncValidation.metadata(metadata.toDto()))
        val renamed = sync.copy(metadata = metadata.copy(name = "other", notes = "", type = ActivityType.WALKING))
        val a = SyncValidation.upload(id, sync.toUploadDto())
        val b = SyncValidation.upload(id, renamed.toUploadDto())
        assertEquals(ActivityType.WALKING, b.activity.type)
        assertEquals("other", b.activity.name)
        assertEquals(
            ContentHash.of(a.activity.points, a.activity.samples),
            ContentHash.of(b.activity.points, b.activity.samples),
        )
    }

    @Test
    fun `visibility wire names`() {
        assertEquals(Visibility.PRIVATE, Visibility.byWireNameOrNull("private"))
        assertNull(Visibility.byWireNameOrNull("PRIVATE"))
    }

    @Test
    fun `the JSON shape of an upload is stable`() {
        val dto = ActivityUploadDto(
            metadata = ActivityMetadataDto("a", "", "CYCLING", "private", Instant.parse("2026-05-01T08:00:00Z")),
            points = listOf(RawPointDto(Instant.parse("2026-05-01T08:00:00Z"), 1.5, 2.5, altitude = 3.0, segmentIndex = 1)),
            samples = listOf(SensorSampleDto(Instant.parse("2026-05-01T08:00:01Z"), "HEART_RATE", 140.0)),
        )
        assertEquals(
            """{"metadata":{"name":"a","notes":"","type":"CYCLING","visibility":"private","updatedAt":"2026-05-01T08:00:00Z"},""" +
                """"points":[{"time":"2026-05-01T08:00:00Z","latitude":1.5,"longitude":2.5,"altitude":3.0,"segmentIndex":1}],""" +
                """"samples":[{"time":"2026-05-01T08:00:01Z","type":"HEART_RATE","value":140.0}]}""",
            SyncJson.encodeToString(dto),
        )
        assertEquals(setOf("metadata", "points", "samples"), SyncJson.parseToJsonElement(SyncJson.encodeToString(dto)).jsonObject.keys)
    }
}
