package io.github.martinzitka.trailog.core.sync

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The one JSON configuration of the sync protocol, used by the server and the phone alike, so the
 * two can never disagree about how a body is written.
 *
 * - `ignoreUnknownKeys`: a field added by a newer build is skipped, not an error. Forward
 *   compatibility in both directions.
 * - `explicitNulls = false`: an absent optional value is left out instead of written as `null`. A
 *   fix without a barometer reading costs nothing on the wire, and a missing nullable field decodes
 *   as null.
 * - `encodeDefaults`: every non-null field is written, so a body never depends on the reader
 *   sharing the writer's defaults.
 * - Non-finite numbers are refused by default (`NaN` is not JSON), which [SyncValidation] relies on.
 */
val SyncJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/**
 * A [UUID] as its canonical lowercase string. Parsing is strict: [UUID.fromString] alone accepts
 * forms like `1-2-3-4-5`, which would let two different strings name one activity.
 */
object UuidSerializer : KSerializer<UUID> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("io.github.martinzitka.trailog.core.sync.Uuid", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): UUID {
        val text = decoder.decodeString()
        return parseUuidOrNull(text) ?: throw SerializationException("not a UUID")
    }
}

/** [text] as a UUID if it is one in canonical form (either case), else null. */
fun parseUuidOrNull(text: String): UUID? =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }
