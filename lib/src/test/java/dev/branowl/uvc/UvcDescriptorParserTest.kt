package dev.branowl.uvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class UvcDescriptorParserTest {

    @Test
    fun parsesUvc11MjpegAndYuyvWithHighBandwidthIsoEndpoint() {
        val raw = buildSyntheticUvc11Descriptors(includeIad = true, includeSecondConfig = true)
        val cfg = UvcDescriptorParser.parse(raw, activeConfigurationValue = 1)
        assertNotNull(cfg)
        cfg!!

        assertEquals(0x0110, cfg.bcdUvc)
        assertEquals(0, cfg.videoControlInterface)
        assertEquals(1, cfg.videoStreamingInterface)
        assertEquals(2, cfg.frames.size)

        val mjpeg = cfg.frames.first { it.format == UvcPixelFormat.MJPEG }
        assertEquals(1, mjpeg.formatIndex)
        assertEquals(1, mjpeg.frameIndex)
        assertEquals(640, mjpeg.width)
        assertEquals(480, mjpeg.height)
        assertEquals(333_333L, mjpeg.defaultFrameInterval100Ns)

        val yuyv = cfg.frames.first { it.format == UvcPixelFormat.YUYV }
        assertEquals(2, yuyv.formatIndex)
        assertEquals(1, yuyv.frameIndex)
        assertEquals(320, yuyv.width)
        assertEquals(240, yuyv.height)

        assertEquals(2, cfg.altSettings.size)
        assertEquals(1024, cfg.altSettings[0].effectiveMaxPacketSize)
        assertEquals(1, cfg.altSettings[0].altSetting)
        // 0x1400 = (bits 12..11 = 2 -> 3x) * 1024 = 3072
        assertEquals(3072, cfg.altSettings[1].effectiveMaxPacketSize)
        assertEquals(2, cfg.altSettings[1].altSetting)
        assertEquals(0x81, cfg.altSettings[1].endpointAddress)
    }

    @Test
    fun parsesLegacyUvc10WithoutIadAndIgnoresMalformedZeroLength() {
        val raw = buildSyntheticUvc11Descriptors(includeIad = false, includeSecondConfig = false)
        val cfg = UvcDescriptorParser.parse(raw)
        assertNotNull(cfg)
        assertEquals(2, cfg!!.frames.size)

        // Malformed bLength == 0 must terminate cleanly without hanging
        val malformed = byteArrayOf(0x09, 0x02, 0x10, 0x00, 0x01, 0x01, 0x00, 0x80.toByte(), 0x32, 0x00, 0x04, 0x00)
        assertNull(UvcDescriptorParser.parse(malformed))
    }

    @Test
    fun negotiatorFallsBackFrom34ByteTo26ByteOnStallAndSelectsAltSetting() {
        val cfg = UvcDescriptorParser.parse(buildSyntheticUvc11Descriptors(true, false))!!
        val desired = cfg.frames.first { it.format == UvcPixelFormat.MJPEG }
        var saw26Commit = false
        val fakeChannel = UvcControlChannel { reqType, req, value, _, buf, len, _ ->
            if (len == 34) return@UvcControlChannel -1 // Simulate UVC 1.0 camera stalling on 34-byte probe
            if (reqType == 0xA1 && req == 0x81 && value == 0x0100) {
                // Report dwMaxVideoFrameSize = 614400, dwMaxPayloadTransferSize = 2048
                writeU32(buf, 18, 614_400L)
                writeU32(buf, 22, 2048L)
                return@UvcControlChannel len
            }
            if (reqType == 0x21 && req == 0x01 && value == 0x0200 && len == 26) {
                saw26Commit = true
            }
            len
        }

        val negotiated = UvcControlNegotiator.negotiate(fakeChannel, cfg, desired)
        assertNotNull(negotiated)
        assertTrue(saw26Commit)
        // 2048 B required -> skips alt 1 (1024 B), selects alt 2 (3072 B)
        assertEquals(2, negotiated!!.altSetting.altSetting)
        assertEquals(3072, negotiated.altSetting.effectiveMaxPacketSize)
    }

    @Test
    fun negotiatorHandlesBogusZeroPayloadTransferSize() {
        val cfg = UvcDescriptorParser.parse(buildSyntheticUvc11Descriptors(true, false))!!
        val alt = UvcControlNegotiator.selectAltSetting(cfg.altSettings, requiredPayloadBytes = 0)
        assertNotNull(alt)
        assertEquals(3072, alt!!.effectiveMaxPacketSize)
    }

    private fun buildSyntheticUvc11Descriptors(includeIad: Boolean, includeSecondConfig: Boolean): ByteArray {
        val cfg1Body = ByteArrayOutputStream()
        if (includeIad) {
            cfg1Body.write(byteArrayOf(8, 0x0B, 0, 2, 0x0E, 0x03, 0x00, 0))
        }
        // VC Interface 0
        cfg1Body.write(byteArrayOf(9, 0x04, 0, 0, 0, 0x0E, 0x01, 0x00, 0))
        // VC_HEADER (bcdUVC = 0x0110)
        cfg1Body.write(byteArrayOf(13, 0x24, 0x01, 0x10, 0x01, 13, 0, 0, 0, 0, 0, 1, 1))
        // VS Interface 1 alt 0 (zero-bandwidth control)
        cfg1Body.write(byteArrayOf(9, 0x04, 1, 0, 0, 0x0E, 0x02, 0x00, 0))
        // VS_FORMAT_MJPEG (formatIndex = 1)
        cfg1Body.write(byteArrayOf(11, 0x24, 0x06, 1, 1, 1, 1, 0, 0, 0, 0))
        // VS_FRAME_MJPEG (frameIndex = 1, 640x480, interval = 333333)
        cfg1Body.write(buildFrameDesc(0x07, frameIndex = 1, width = 640, height = 480, interval = 333_333L))
        // VS_FORMAT_UNCOMPRESSED YUY2 (formatIndex = 2)
        val yuy2Fmt = ByteArray(27)
        yuy2Fmt[0] = 27
        yuy2Fmt[1] = 0x24
        yuy2Fmt[2] = 0x04
        yuy2Fmt[3] = 2
        yuy2Fmt[4] = 1
        val guid = byteArrayOf(
            0x59, 0x55, 0x59, 0x32, 0x00, 0x00, 0x10, 0x00,
            0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
        )
        System.arraycopy(guid, 0, yuy2Fmt, 5, 16)
        cfg1Body.write(yuy2Fmt)
        // VS_FRAME_UNCOMPRESSED (frameIndex = 1, 320x240)
        cfg1Body.write(buildFrameDesc(0x05, frameIndex = 1, width = 320, height = 240, interval = 333_333L))

        // VS Interface 1 alt 1: ISO 1024 B
        cfg1Body.write(byteArrayOf(9, 0x04, 1, 1, 1, 0x0E, 0x02, 0x00, 0))
        cfg1Body.write(byteArrayOf(7, 0x05, 0x81.toByte(), 0x05, 0x00, 0x04, 0x01))

        // VS Interface 1 alt 2: ISO 3x1024 = 3072 B (0x1400 LE -> 0x00, 0x14)
        cfg1Body.write(byteArrayOf(9, 0x04, 1, 2, 1, 0x0E, 0x02, 0x00, 0))
        cfg1Body.write(byteArrayOf(7, 0x05, 0x81.toByte(), 0x05, 0x00, 0x14, 0x01))

        val cfg1Bytes = cfg1Body.toByteArray()
        val cfg1Total = 9 + cfg1Bytes.size
        val out = ByteArrayOutputStream()
        // Device descriptor (18 B)
        out.write(ByteArray(18).also { it[0] = 18; it[1] = 0x01 })
        // Config 1 header
        out.write(
            byteArrayOf(
                9, 0x02,
                (cfg1Total and 0xFF).toByte(), ((cfg1Total ushr 8) and 0xFF).toByte(),
                2, 1, 0, 0x80.toByte(), 250.toByte(),
            ),
        )
        out.write(cfg1Bytes)

        if (includeSecondConfig) {
            // Config 2 decoy with an extra bogus 999x999 frame that must NOT leak into Config 1
            val cfg2Body = ByteArrayOutputStream()
            cfg2Body.write(byteArrayOf(9, 0x04, 1, 0, 0, 0x0E, 0x02, 0x00, 0))
            cfg2Body.write(byteArrayOf(11, 0x24, 0x06, 1, 1, 1, 1, 0, 0, 0, 0))
            cfg2Body.write(buildFrameDesc(0x07, frameIndex = 9, width = 999, height = 999, interval = 333_333L))
            val c2b = cfg2Body.toByteArray()
            val c2Total = 9 + c2b.size
            out.write(
                byteArrayOf(
                    9, 0x02,
                    (c2Total and 0xFF).toByte(), ((c2Total ushr 8) and 0xFF).toByte(),
                    2, 2, 0, 0x80.toByte(), 250.toByte(),
                ),
            )
            out.write(c2b)
        }

        return out.toByteArray()
    }

    private fun buildFrameDesc(subType: Int, frameIndex: Int, width: Int, height: Int, interval: Long): ByteArray {
        val b = ByteArray(30)
        b[0] = 30
        b[1] = 0x24
        b[2] = subType.toByte()
        b[3] = frameIndex.toByte()
        b[5] = (width and 0xFF).toByte()
        b[6] = ((width ushr 8) and 0xFF).toByte()
        b[7] = (height and 0xFF).toByte()
        b[8] = ((height ushr 8) and 0xFF).toByte()
        writeU32(b, 21, interval)
        return b
    }

    private fun writeU32(buf: ByteArray, off: Int, v: Long) {
        buf[off] = (v and 0xFFL).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFFL).toByte()
    }
}
