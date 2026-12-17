package dev.branowl.uvc

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Pure-Kotlin UVC frame decoders:
 *  - MJPEG with automatic Annex K standard Huffman (`DHT`, `FF C4`) injection for cameras that omit DHT.
 *  - BT.601 YUYV (`Y0 U Y1 V`) -> `ARGB_8888`.
 */
object UvcFrameDecoder {

    /**
     * Ensures an MJPEG frame contains a JPEG Huffman table (`FF C4`) before the `SOS` (`FF DA`) marker.
     * Returns the original [data] and [length] untouched if `FF C4` is already present.
     */
    fun ensureMjpegHasHuffmanTable(data: ByteArray, length: Int): Pair<ByteArray, Int> {
        if (length < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) {
            return data to length
        }
        var pos = 2
        var sosPos = -1
        while (pos + 1 < length) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) break
            while (pos < length && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= length) break
            val marker = data[pos].toInt() and 0xFF
            pos++
            if (marker == 0xC4) {
                // DHT already present!
                return data to length
            }
            if (marker == 0xDA) {
                // Found SOS before any DHT; insert standard MJPEG DHT right before `FF DA`.
                sosPos = pos - 2
                break
            }
            if (marker == 0xD9 || marker == 0x00 || (marker in 0xD0..0xD7)) continue
            if (pos + 2 > length) break
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            if (segLen < 2) break
            pos += segLen
        }
        if (sosPos < 2) return data to length

        val out = ByteArray(length + STANDARD_MJPEG_DHT.size)
        System.arraycopy(data, 0, out, 0, sosPos)
        System.arraycopy(STANDARD_MJPEG_DHT, 0, out, sosPos, STANDARD_MJPEG_DHT.size)
        System.arraycopy(data, sosPos, out, sosPos + STANDARD_MJPEG_DHT.size, length - sosPos)
        return out to out.size
    }

    /** Decodes an MJPEG frame into an `ARGB_8888` [Bitmap], safely falling back if `inBitmap` reuse fails. */
    fun decodeMjpegToBitmap(
        data: ByteArray,
        length: Int,
        reusableBitmap: Bitmap? = null,
    ): Bitmap? {
        val (jpegBytes, jpegLen) = ensureMjpegHasHuffmanTable(data, length)
        if (reusableBitmap != null && reusableBitmap.isMutable && !reusableBitmap.isRecycled) {
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inBitmap = reusableBitmap
                inSampleSize = 1
            }
            try {
                val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegLen, opts)
                if (bmp != null) return bmp
            } catch (_: IllegalArgumentException) {
                // Dimension/format mismatch on inBitmap — fall through to fresh decode cleanly.
            }
        }
        val fallbackOpts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegLen, fallbackOpts)
    }

    /** Converts packed `YUYV` (`Y0 U Y1 V`) bytes into `ARGB_8888` pixel ints. */
    fun decodeYuyvToArgbPixels(
        yuyv: ByteArray,
        width: Int,
        height: Int,
        outPixels: IntArray,
    ) {
        val pairCount = (width * height) / 2
        var src = 0
        var dst = 0
        for (i in 0 until pairCount) {
            val y0 = yuyv[src].toInt() and 0xFF
            val u = (yuyv[src + 1].toInt() and 0xFF) - 128
            val y1 = yuyv[src + 2].toInt() and 0xFF
            val v = (yuyv[src + 3].toInt() and 0xFF) - 128
            src += 4

            outPixels[dst] = yuvToArgb(y0, u, v)
            outPixels[dst + 1] = yuvToArgb(y1, u, v)
            dst += 2
        }
    }

    fun decodeYuyvToBitmap(
        yuyv: ByteArray,
        width: Int,
        height: Int,
        reusablePixels: IntArray? = null,
        reusableBitmap: Bitmap? = null,
    ): Bitmap {
        val pixels = if (reusablePixels != null && reusablePixels.size >= width * height) {
            reusablePixels
        } else {
            IntArray(width * height)
        }
        decodeYuyvToArgbPixels(yuyv, width, height, pixels)
        val bmp = if (
            reusableBitmap != null &&
            reusableBitmap.isMutable &&
            !reusableBitmap.isRecycled &&
            reusableBitmap.width == width &&
            reusableBitmap.height == height
        ) {
            reusableBitmap
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun yuvToArgb(y: Int, u: Int, v: Int): Int {
        val c = (y - 16).coerceAtLeast(0)
        val r = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Standard ITU-T T.81 (JPEG Annex K) / MJPEG Huffman (`DHT`, `FF C4`) segment (420 bytes).
     * Spliced before `FF DA` when a USB webcam omits DHT headers from MJPEG frames.
     */
    internal val STANDARD_MJPEG_DHT: ByteArray = byteArrayOf(
        // Marker FF C4 + length 0x01A2 (418 bytes including 2-byte length)
        0xFF.toByte(), 0xC4.toByte(), 0x01, 0xA2.toByte(),
        // Table 0x00: DC luminance
        0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
        // Table 0x01: DC chrominance
        0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
        // Table 0x10: AC luminance
        0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
        0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
        0x22, 0x71, 0x14, 0x32, 0x81.toByte(), 0x91.toByte(), 0xA1.toByte(), 0x08, 0x23, 0x42, 0xB1.toByte(), 0xC1.toByte(), 0x15, 0x52, 0xD1.toByte(), 0xF0.toByte(),
        0x24, 0x33, 0x62, 0x72, 0x82.toByte(), 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
        0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
        0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
        0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(), 0x88.toByte(), 0x89.toByte(),
        0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(), 0xA6.toByte(), 0xA7.toByte(),
        0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(), 0xC4.toByte(), 0xC5.toByte(),
        0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(), 0xE1.toByte(), 0xE2.toByte(),
        0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF1.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
        0xF9.toByte(), 0xFA.toByte(),
        // Table 0x11: AC chrominance
        0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
        0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
        0x13, 0x22, 0x32, 0x81.toByte(), 0x08, 0x14, 0x42, 0x91.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0xC1.toByte(), 0x09, 0x23, 0x33, 0x52, 0xF0.toByte(),
        0x15, 0x62, 0x72, 0xD1.toByte(), 0x0A, 0x16, 0x24, 0x34, 0xE1.toByte(), 0x25, 0xF1.toByte(), 0x17, 0x18, 0x19, 0x1A, 0x26,
        0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
        0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
        0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82.toByte(), 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(),
        0x88.toByte(), 0x89.toByte(), 0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(),
        0xA6.toByte(), 0xA7.toByte(), 0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(),
        0xC4.toByte(), 0xC5.toByte(), 0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(),
        0xE2.toByte(), 0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
        0xF9.toByte(), 0xFA.toByte(),
    )
}
