package com.github.devapro.pttdroid.server.archive

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.random.Random

/** One accepted wire packet per Ogg page. No lossy re-encoding. PCM is standard mono WAV. */
internal class ArchiveAudio(path: Path, private val opus: Boolean) : AutoCloseable {
    private val file = RandomAccessFile(path.toFile(), "rw")
    private val serial = Random.nextInt()
    private var sequence = 0
    private var granule = 0L
    private var lastPage = 0L
    var durationMs = 0L
        private set
    val size: Long get() = file.length()

    init {
        file.setLength(0)
        if (opus) {
            val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(16000).putShort(0).put(0).array()
            val vendor = "Walkie Talkie".toByteArray()
            val tags = ByteBuffer.allocate(16 + vendor.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusTags".toByteArray()).putInt(vendor.size).put(vendor).putInt(0).array()
            page(head, 2)
            page(tags, 0)
        } else file.write(ByteArray(44))
    }

    /** Validate the Opus TOC duration against the existing 40 ms wire contract. */
    fun append(payload: ByteArray): Boolean {
        if (opus) {
            if (opusSamples(payload) != 1920) return false
            granule += 1920
            page(payload, 0)
            durationMs += 40
        } else {
            if (payload.size % 2 != 0 || size + payload.size > 0xfffffff0L) return false
            file.write(payload)
            durationMs = (file.length() - 44L) / 32
        }
        return true
    }

    private fun page(packet: ByteArray, flags: Int) {
        val n = packet.size / 255 + 1
        val b = ByteBuffer.allocate(27 + n + packet.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(granule)
            .putInt(serial).putInt(sequence++).putInt(0).put(n.toByte())
        repeat(n) { i -> b.put(if (i == n - 1) (packet.size % 255).toByte() else 255.toByte()) }
        b.put(packet)
        val bytes = b.array()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc(bytes))
        lastPage = file.filePointer
        file.write(bytes)
    }

    override fun close() {
        try {
            if (opus) {
                val n = (file.length() - lastPage).toInt()
                if (n in 28..2048) {
                    val bytes = ByteArray(n)
                    file.seek(lastPage); file.readFully(bytes)
                    bytes[5] = (bytes[5].toInt() or 4).toByte()
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, 0)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc(bytes))
                    file.seek(lastPage); file.write(bytes)
                }
            } else writeWavHeader(file)
            file.fd.sync()
        } finally { file.close() }
    }

    companion object {
        internal fun crc(data: ByteArray): Int {
            var r = 0
            for (b in data) {
                r = r xor ((b.toInt() and 255) shl 24)
                repeat(8) { r = if (r < 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
            }
            return r
        }
        internal fun opusSamples(packet: ByteArray): Int {
            if (packet.isEmpty()) return 0
            val toc = packet[0].toInt() and 255
            val config = toc ushr 3
            val per = when {
                config >= 16 -> 120 shl (config and 3)
                config >= 12 -> 480 shl (config and 1)
                (config and 3) == 3 -> 2880
                else -> 480 shl (config and 3)
            }
            val frames = when (toc and 3) {
                0 -> 1
                1, 2 -> 2
                else -> if (packet.size >= 2) packet[1].toInt() and 63 else 0
            }
            return per * frames
        }
        private fun writeWavHeader(f: RandomAccessFile) {
            val audio = (f.length() - 44).coerceAtLeast(0) and -2L
            f.setLength(44 + audio)
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt((36 + audio).toInt()).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(audio.toInt()).array()
            f.seek(0); f.write(h)
        }
        /** Repair a crash-truncated file, retaining only complete PCM samples / valid Ogg pages. */
        fun recover(path: Path, opus: Boolean): Long = RandomAccessFile(path.toFile(), "rw").use { f ->
            if (!opus) {
                if (f.length() < 44) return@use 0L
                writeWavHeader(f); f.fd.sync()
                return@use (f.length() - 44) / 32
            }
            var end = 0L
            var last = 0L
            var page: ByteArray? = null
            var samples = 0L
            while (f.length() - end >= 27) {
                f.seek(end)
                val head = ByteArray(27); f.readFully(head)
                if (String(head, 0, 4, Charsets.US_ASCII) != "OggS") break
                val count = head[26].toInt() and 255
                if (f.length() - end < 27 + count) break
                val lacing = ByteArray(count); f.readFully(lacing)
                val len = lacing.sumOf { it.toInt() and 255 }
                if (f.length() - end < 27 + count + len) break
                val body = ByteArray(len); f.readFully(body)
                val bytes = head + lacing + body
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val expected = bb.getInt(22); bb.putInt(22, 0)
                if (crc(bytes) != expected) break
                samples = bb.getLong(6).coerceAtLeast(0)
                last = end; end = f.filePointer; page = bytes
            }
            f.setLength(end)
            if (page != null && samples > 0) {
                page[5] = (page[5].toInt() or 4).toByte()
                ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc(page))
                f.seek(last); f.write(page); f.fd.sync()
            }
            samples / 48
        }
    }
}
