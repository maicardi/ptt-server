package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.delivery.DeliveryAudio
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

/** CI exchanges actual encoded audio with Chromium, not just codec-local round trips. */
class WebOpusInteropTest {
    @Test fun exchangeWithChromium() {
        val dir = System.getenv("WT_OPUS_INTEROP_DIR")?.let { Path.of(it) } ?: return
        val frames = DeliveryAudio.packets(Files.readAllBytes(dir.resolve("chromium.opus"))).toList()
        assertTrue(frames.size in 25..26)
        val pcm = DeliveryAudio.legacyPcm(Files.readAllBytes(dir.resolve("chromium.opus")))
        assertEquals(frames.size * 1280, pcm.size)
        var energy = 0.0
        var peak = 0.0
        for (i in pcm.indices step 2) {
            val value = (((pcm[i+1].toInt() shl 8) or (pcm[i].toInt() and 255)).toShort().toDouble()) / 32768
            energy += value * value
            peak = maxOf(peak, kotlin.math.abs(value))
        }
        val rms = sqrt(energy / (pcm.size / 2))
        println("Chromium -> Concentus: packets=${frames.size}, rms=$rms, peak=$peak")
        // Emit the reverse fixture even if the forward signal is muted.
        val encoder = OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
            setBitrate(24000); setUseVBR(true); setUseDTX(false)
        }
        val native = java.io.ByteArrayOutputStream()
        repeat(25) { frame ->
            val samples = ShortArray(640) { i -> (6000 * sin(2 * PI * 440 * (frame * 640 + i) / 16000)).toInt().toShort() }
            val buffer = ByteArray(1275)
            val n = encoder.encode(samples, 0, samples.size, buffer, 0, buffer.size)
            native.write(DeliveryAudio.framed(buffer.copyOf(n)))
        }
        Files.write(dir.resolve("concentus.opus"), native.toByteArray())
        assertTrue(rms > 0.01 && peak > 0.02, "Chromium -> Concentus lost audible signal: rms=$rms peak=$peak")
    }
}
