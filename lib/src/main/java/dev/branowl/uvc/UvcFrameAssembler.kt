package dev.branowl.uvc

import java.nio.ByteBuffer

/**
 * Reassembles UVC video frames from raw Isochronous or Bulk USB payload packets.
 *
 * Strips standard 2–12 B UVC payload headers (`FID` bit 0, `EOF` bit 1, `ERR` bit 6),
 * enforces a strict [maxFrameBytes] anti-OOM ceiling, validates MJPEG `SOI`/`EOI` framing
 * (dropping initial partial frames cleanly), and validates YUYV minimum frame byte count.
 */
class UvcFrameAssembler(
    private val format: UvcPixelFormat,
    private val width: Int,
    private val height: Int,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) {
    private var buf = ByteArray(initialCapacity())
    private var length = 0
    private var lastFid = -1
    private var corrupted = false

    var assembledCount: Long = 0L
        private set
    var droppedErrCount: Long = 0L
        private set
    var droppedIncompleteCount: Long = 0L
        private set
    var droppedOverflowCount: Long = 0L
        private set
    var lastDroppedFrameBytes: Int = 0
        private set

    fun reset() {
        length = 0
        lastFid = -1
        corrupted = false
    }

    /**
     * Feeds one USB payload packet located at `[offset, offset + packetLength)` in [source]
     * and invokes [onCompleteFrame] with `(frameBytes, frameLength)` whenever a valid frame completes.
     */
    fun feedPacket(
        source: ByteBuffer,
        offset: Int,
        packetLength: Int,
        onCompleteFrame: (ByteArray, Int) -> Unit,
    ) {
        if (packetLength < 2) return
        val headerLen = source.get(offset).toInt() and 0xFF
        if (headerLen < 2 || headerLen > packetLength) return

        val headerInfo = source.get(offset + 1).toInt() and 0xFF
        val fid = headerInfo and 0x01
        val eof = (headerInfo and 0x02) != 0
        val err = (headerInfo and 0x40) != 0

        if (lastFid != -1 && fid != lastFid) {
            // Frame ID flipped: flush previous frame (handles cameras that omit EOF on last packet).
            emitIfValid(onCompleteFrame)
            length = 0
            corrupted = false
        }
        lastFid = fid

        if (err) {
            if (!corrupted) droppedErrCount++
            corrupted = true
            length = 0
            return
        }

        val payloadLen = packetLength - headerLen
        if (payloadLen > 0 && !corrupted) {
            if (length + payloadLen > maxFrameBytes) {
                droppedOverflowCount++
                corrupted = true
                length = 0
            } else {
                ensureCapacity(length + payloadLen)
                val savedPos = source.position()
                source.position(offset + headerLen)
                source.get(buf, length, payloadLen)
                source.position(savedPos)
                length += payloadLen
            }
        }

        if (eof) {
            emitIfValid(onCompleteFrame)
            length = 0
            corrupted = false
        }
    }

    /** ByteArray convenience overload for Bulk transfers and JVM unit tests. */
    fun feedPacket(
        source: ByteArray,
        offset: Int = 0,
        packetLength: Int = source.size - offset,
        onCompleteFrame: (ByteArray, Int) -> Unit,
    ) {
        feedPacket(ByteBuffer.wrap(source), offset, packetLength, onCompleteFrame)
    }

    private fun emitIfValid(onCompleteFrame: (ByteArray, Int) -> Unit) {
        if (corrupted || length <= 0) return
        when (format) {
            UvcPixelFormat.MJPEG -> {
                if (isCompleteMjpeg(buf, length)) {
                    assembledCount++
                    onCompleteFrame(buf, length)
                } else {
                    droppedIncompleteCount++
                    lastDroppedFrameBytes = length
                }
            }
            UvcPixelFormat.YUYV -> {
                val expectedBytes = width * height * 2
                if (expectedBytes > 0 && length >= expectedBytes) {
                    assembledCount++
                    onCompleteFrame(buf, expectedBytes)
                } else {
                    droppedIncompleteCount++
                    lastDroppedFrameBytes = length
                }
            }
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (buf.size >= needed) return
        val nextSize = (buf.size * 2).coerceAtLeast(needed).coerceAtMost(maxFrameBytes)
        buf = buf.copyOf(nextSize)
    }

    private fun initialCapacity(): Int = when (format) {
        UvcPixelFormat.YUYV -> (width * height * 2).coerceIn(16_384, maxFrameBytes)
        UvcPixelFormat.MJPEG -> 65_536.coerceAtMost(maxFrameBytes)
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = 2 * 1024 * 1024

        /** Checks that the assembled MJPEG frame starts with SOI (`FF D8`) and ends with EOI (`FF D9`). */
        fun isCompleteMjpeg(data: ByteArray, len: Int): Boolean {
            if (len < 4) return false
            if ((data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) return false
            // Scan backwards a few trailing bytes in case the camera appends 0x00/0xFF padding after EOI.
            val scanFloor = (len - 16).coerceAtLeast(2)
            for (i in (len - 2) downTo scanFloor) {
                if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD9) {
                    return true
                }
            }
            return false
        }
    }
}
