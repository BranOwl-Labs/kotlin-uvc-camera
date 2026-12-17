package dev.branowl.uvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcFramePipelineTest {

    @Test
    fun mjpegAssemblerDropsPartialFirstFrameAndCorruptedErrFrames() {
        val assembler = UvcFrameAssembler(UvcPixelFormat.MJPEG, 640, 480)
        val emitted = mutableListOf<ByteArray>()

        // 1. Mid-frame initial fragment (no FF D8 SOI) -> must be dropped cleanly
        assembler.feedPacket(byteArrayOf(2, 0x02, 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assertEquals(0, emitted.size)

        // 2. Valid 2-packet MJPEG frame (FID=1, EOF on pkt 2)
        assembler.feedPacket(byteArrayOf(2, 0x01, 0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte())) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assembler.feedPacket(byteArrayOf(2, 0x03, 0xAA.toByte(), 0xFF.toByte(), 0xD9.toByte())) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assertEquals(1, emitted.size)
        assertEquals(7, emitted[0].size)

        // 3. 512-byte sector-padded MJPEG frame (e.g., 300 bytes of trailing 0x00 after FF D9) -> must pass & trim!
        val paddedPayload = ByteArray(512)
        paddedPayload[0] = 0xFF.toByte()
        paddedPayload[1] = 0xD8.toByte()
        paddedPayload[2] = 0xFF.toByte()
        paddedPayload[3] = 0xDA.toByte()
        paddedPayload[200] = 0xFF.toByte()
        paddedPayload[201] = 0xD9.toByte()
        val paddedPkt = ByteArray(2 + paddedPayload.size).also {
            it[0] = 2
            it[1] = 0x02 // FID=0, EOF=1
            System.arraycopy(paddedPayload, 0, it, 2, paddedPayload.size)
        }
        assembler.feedPacket(paddedPkt) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assertEquals(2, emitted.size)
        assertEquals(202, emitted[1].size) // Trimmed cleanly right after FF D9!

        // 4. Corrupted frame (ERR bit 0x40 set) -> must be discarded even when EOF arrives
        assembler.feedPacket(byteArrayOf(2, 0x01, 0xFF.toByte(), 0xD8.toByte())) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assembler.feedPacket(byteArrayOf(2, 0x43, 0xFF.toByte(), 0xD9.toByte())) { b, len ->
            emitted.add(b.copyOf(len))
        }
        assertEquals(2, emitted.size)
    }

    @Test
    fun injectsStandardHuffmanTableOnlyWhenMissing() {
        // Minimal SOI + APP0(len=4) + SOS + payload + EOI without FF C4
        val noDht = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02,
            0x12, 0x34,
            0xFF.toByte(), 0xD9.toByte(),
        )
        val (patched, patchedLen) = UvcFrameDecoder.ensureMjpegHasHuffmanTable(noDht, noDht.size)
        assertEquals(noDht.size + UvcFrameDecoder.STANDARD_MJPEG_DHT.size, patchedLen)
        // Standard DHT spliced right at offset 8 (immediately before FF DA)
        assertEquals(0xFF.toByte(), patched[8])
        assertEquals(0xC4.toByte(), patched[9])
        val sosOff = 8 + UvcFrameDecoder.STANDARD_MJPEG_DHT.size
        assertEquals(0xFF.toByte(), patched[sosOff])
        assertEquals(0xDA.toByte(), patched[sosOff + 1])

        // Already-patched frame must pass through untouched
        val (second, secondLen) = UvcFrameDecoder.ensureMjpegHasHuffmanTable(patched, patchedLen)
        assertTrue(second === patched)
        assertEquals(patchedLen, secondLen)
    }

    @Test
    fun yuyvDecoderConvertsGrayAndChecksFrameSize() {
        // 2x1 YUYV: Y0=16 (black), U=128, Y1=235 (white), V=128
        val yuyv = byteArrayOf(16, 128.toByte(), 235.toByte(), 128.toByte())
        val out = IntArray(2)
        UvcFrameDecoder.decodeYuyvToArgbPixels(yuyv, 2, 1, out)
        assertEquals(0xFF000000.toInt(), out[0])
        assertEquals(0xFFFFFFFF.toInt(), out[1])

        // Truncated YUYV frame must be dropped by assembler
        val assembler = UvcFrameAssembler(UvcPixelFormat.YUYV, 2, 1)
        var count = 0
        assembler.feedPacket(byteArrayOf(2, 0x02, 16, 128.toByte())) { _, _ -> count++ }
        assertEquals(0, count)
        assembler.feedPacket(byteArrayOf(2, 0x03, 16, 128.toByte(), 235.toByte(), 128.toByte())) { _, _ -> count++ }
        assertEquals(1, count)
    }
}
