package io.github.martinzitka.trailog.core.sync

import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import kotlinx.datetime.Instant
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * The identity of an activity's raw data: a SHA-256 over its raw points and sensor samples, and
 * nothing else. Metadata (name, notes, type, visibility) is deliberately outside it, because
 * metadata may change and raw data may not (ADR 0032: raw points are write-once on the server).
 *
 * The same activity hashes the same on the phone and on the server, whatever either stored it in.
 * Two uploads of one activity are the same upload exactly when their hashes match.
 *
 * ## Encoding, version 1
 *
 * The digest is taken over this byte sequence. All integers are big-endian two's complement; a
 * `double` is its [Double.toRawBits] as a big-endian 64-bit integer; an *optional double* is one
 * byte `0x00` when absent, or one byte `0x01` followed by the double when present.
 *
 * 1. Point count, int32.
 * 2. For each point **in the order given** (raw order is data; nothing is sorted or de-duplicated),
 *    in [RawPoint]'s declaration order:
 *    latitude (double), longitude (double), altitude (optional), accuracy (optional),
 *    time (int64, see below), speed (optional), bearing (optional), pressure (optional),
 *    segmentIndex (int32), verticalAccuracy (optional), speedAccuracy (optional),
 *    bearingAccuracy (optional).
 * 3. Sample count, int32.
 * 4. For each sample in the order given: time (int64), the [SensorSample.type]'s enum name as
 *    UTF-8 bytes preceded by their length (int32), value (double).
 *
 * **Time** is microseconds since the Unix epoch, **truncated** (floored) to the microsecond:
 * [epochMicros]. PostgreSQL's `timestamptz` keeps only microseconds, and the server stores every
 * instant truncated with [truncateToMicros], so its stored copy hashes identically to what the
 * phone sent. Android fixes carry milliseconds, so in practice nothing is lost.
 *
 * The result is `"v1:"` followed by 64 lowercase hex digits. The prefix names the encoding, so a
 * later encoding can coexist with stored v1 hashes instead of silently disagreeing with them.
 */
object ContentHash {
    /** The encoding version this build writes. */
    const val VERSION: Int = 1

    private const val PREFIX = "v$VERSION:"

    /** The pattern every hash of any version matches. */
    val FORMAT: Regex = Regex("^v[0-9]+:[0-9a-f]{64}$")

    /** The version-1 content hash of [points] and [samples]. */
    fun of(points: List<RawPoint>, samples: List<SensorSample>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(BufferedOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))).use { out ->
            out.writeInt(points.size)
            for (p in points) {
                out.writeRawDouble(p.latitude)
                out.writeRawDouble(p.longitude)
                out.writeOptional(p.altitude)
                out.writeOptional(p.accuracy)
                out.writeLong(epochMicros(p.time))
                out.writeOptional(p.speed)
                out.writeOptional(p.bearing)
                out.writeOptional(p.pressure)
                out.writeInt(p.segmentIndex)
                out.writeOptional(p.verticalAccuracy)
                out.writeOptional(p.speedAccuracy)
                out.writeOptional(p.bearingAccuracy)
            }
            out.writeInt(samples.size)
            for (s in samples) {
                out.writeLong(epochMicros(s.time))
                val type = s.type.name.encodeToByteArray()
                out.writeInt(type.size)
                out.write(type)
                out.writeRawDouble(s.value)
            }
        }
        return PREFIX + digest.digest().toHex()
    }

    /**
     * Microseconds since the Unix epoch, floored: an instant 0.9 µs after a whole microsecond
     * counts as that microsecond, before and after 1970 alike.
     */
    fun epochMicros(instant: Instant): Long =
        Math.addExact(Math.multiplyExact(instant.epochSeconds, 1_000_000L), (instant.nanosecondsOfSecond / 1_000).toLong())

    /** [instant] with its sub-microsecond digits dropped, as [epochMicros] counts it. */
    fun truncateToMicros(instant: Instant): Instant =
        Instant.fromEpochSeconds(instant.epochSeconds, (instant.nanosecondsOfSecond / 1_000) * 1_000)

    // DataOutputStream.writeDouble is doubleToLongBits, which collapses NaN payloads; raw bits
    // keep the value exactly. Validation refuses NaN anyway.
    private fun DataOutputStream.writeRawDouble(value: Double) = writeLong(value.toRawBits())

    private fun DataOutputStream.writeOptional(value: Double?) {
        if (value == null) {
            writeByte(0)
        } else {
            writeByte(1)
            writeRawDouble(value)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
