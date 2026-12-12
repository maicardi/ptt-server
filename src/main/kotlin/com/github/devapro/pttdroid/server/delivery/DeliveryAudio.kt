package com.github.devapro.pttdroid.server.delivery

import com.github.devapro.pttdroid.server.archive.ArchiveAudio
import io.github.jaredmdobson.concentus.OpusDecoder
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

internal const val PCM_CODEC = "pcm16le"
internal const val OPUS_CODEC = "opus"
internal const val DELIVERY_OPUS_HEADER = "X-PTT-Delivery-Opus"

/** Canonical Opus delivery payload: repeated u16 big-endian length + one 40 ms packet.
 * No container or transcoding is required for hashing, storage or retransmission.
 * Legacy receivers get a deterministic PCM view, never compressed bytes labeled PCM.
 */
internal object DeliveryAudio {
    const val PCM_FRAME_BYTES = 1280
    const val FRAME_MS = 40
    const val MAX_PACKET = 1275
    data class Metadata(val durationMs: Long, val legacyBytes: Int, val legacySha: String)

    fun digest(payload: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(payload))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun framed(packet: ByteArray): ByteArray {
        require(packet.size in 1..MAX_PACKET && ArchiveAudio.opusSamples(packet) == 1920)
        return byteArrayOf((packet.size ushr 8).toByte(), packet.size.toByte()) + packet
    }

    fun packets(payload: ByteArray, maxDurationMs: Long = 3_600_000L): Sequence<ByteArray> = sequence {
        require(payload.isNotEmpty())
        var pos = 0
        var count = 0L
        while (pos < payload.size) {
            require(payload.size - pos >= 2) { "Truncated Opus length" }
            val n = ((payload[pos].toInt() and 255) shl 8) or (payload[pos + 1].toInt() and 255)
            pos += 2
            require(n in 1..MAX_PACKET && n <= payload.size - pos) { "Invalid Opus packet length" }
            require(++count * FRAME_MS <= maxDurationMs) { "Audio duration exceeded" }
            val packet = payload.copyOfRange(pos, pos + n)
            require(ArchiveAudio.opusSamples(packet) == 1920) { "Expected 40 ms Opus packet" }
            yield(packet)
            pos += n
        }
    }

    class Decoder {
        private val decoder = OpusDecoder(16000, 1)
        fun decode(packet: ByteArray): ByteArray {
            require(packet.size in 1..MAX_PACKET && ArchiveAudio.opusSamples(packet) == 1920)
            val samples = ShortArray(640)
            val count = try {
                decoder.decode(packet, 0, packet.size, samples, 0, samples.size, false)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid Opus audio packet", e)
            }
            require(count == samples.size)
            return ByteArray(PCM_FRAME_BYTES).also { pcm ->
                for (i in samples.indices) {
                    pcm[2 * i] = samples[i].toByte()
                    pcm[2 * i + 1] = (samples[i].toInt() ushr 8).toByte()
                }
            }
        }
    }

    fun inspect(payload: ByteArray, codec: String, maxDurationMs: Long): Metadata {
        require(maxDurationMs in 1..3_600_000L)
        if (codec == PCM_CODEC) {
            require(payload.isNotEmpty() && payload.size % 2 == 0 && payload.size.toLong() <= maxDurationMs * 32)
            return Metadata(payload.size / 32L, payload.size, digest(payload))
        }
        require(codec == OPUS_CODEC)
        val decoder = Decoder()
        val hash = MessageDigest.getInstance("SHA-256")
        var frames = 0
        for (packet in packets(payload, maxDurationMs)) {
            hash.update(decoder.decode(packet))
            frames++
        }
        return Metadata(frames * FRAME_MS.toLong(), frames * PCM_FRAME_BYTES, hex(hash.digest()))
    }

    fun legacyPcm(payload: ByteArray): ByteArray {
        val decoder = Decoder()
        val output = ByteArrayOutputStream()
        for (packet in packets(payload)) output.write(decoder.decode(packet))
        return output.toByteArray()
    }

    // ArchiveAudio uses a separate Ogg page for each header and audio packet.
    fun oggBytes(payload: ByteArray): Long =
        (27L + 1 + 19) + (27L + 1 + 16 + "Walkie Talkie".length) +
            packets(payload).sumOf { 27L + it.size / 255 + 1 + it.size }
}
