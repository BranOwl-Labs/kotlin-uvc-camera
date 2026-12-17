package dev.branowl.uvc

/** Minimal control-transfer bridge (decoupled from Android `UsbDeviceConnection` for JVM unit testing). */
fun interface UvcControlChannel {
    fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int
}

data class UvcNegotiatedStream(
    val frame: UvcFrameDescriptor,
    val altSetting: UvcStreamingAltSetting,
    val maxVideoFrameSize: Long,
    val maxPayloadTransferSize: Int,
)

/**
 * Clean-room UVC 1.0 / 1.1 / 1.5 `VS_PROBE_CONTROL` & `VS_COMMIT_CONTROL` negotiator.
 *
 * Must be invoked while `altSetting == 0` on the VideoStreaming interface BEFORE activating
 * any non-zero Isochronous alternate setting.
 */
object UvcControlNegotiator {
    private const val REQ_TYPE_SET_CLASS_IFACE = 0x21
    private const val REQ_TYPE_GET_CLASS_IFACE = 0xA1
    private const val UVC_SET_CUR = 0x01
    private const val UVC_GET_CUR = 0x81
    private const val VS_PROBE_CONTROL = 0x0100
    private const val VS_COMMIT_CONTROL = 0x0200
    private const val CONTROL_TIMEOUT_MS = 1000
    private const val MAX_SAFE_FALLBACK_ISO_PKT = 3072

    fun negotiate(
        channel: UvcControlChannel,
        config: UvcDeviceConfig,
        desiredFrame: UvcFrameDescriptor,
    ): UvcNegotiatedStream? {
        val preferredLen = when {
            config.bcdUvc >= 0x0150 -> 48
            config.bcdUvc >= 0x0110 -> 34
            else -> 26
        }
        val candidateLens = buildList {
            add(preferredLen)
            if (34 !in this) add(34)
            if (26 !in this) add(26)
        }

        for (probeLen in candidateLens) {
            val negotiated = tryNegotiateWithLength(channel, config, desiredFrame, probeLen)
            if (negotiated != null) return negotiated
        }
        return null
    }

    private fun tryNegotiateWithLength(
        channel: UvcControlChannel,
        config: UvcDeviceConfig,
        frame: UvcFrameDescriptor,
        probeLen: Int,
    ): UvcNegotiatedStream? {
        val buf = ByteArray(probeLen)
        val vsIf = config.videoStreamingInterface

        // 1. Seed defaults from camera if supported (ignore failure on cameras that require SET_CUR first).
        channel.controlTransfer(
            REQ_TYPE_GET_CLASS_IFACE,
            UVC_GET_CUR,
            VS_PROBE_CONTROL,
            vsIf,
            buf,
            probeLen,
            CONTROL_TIMEOUT_MS,
        )

        // 2. Write desired bmHint (dwFrameInterval = bit 0), formatIndex, frameIndex, frameInterval.
        writeU16Le(buf, 0, 0x0001)
        buf[2] = frame.formatIndex.toByte()
        buf[3] = frame.frameIndex.toByte()
        writeU32Le(buf, 4, frame.defaultFrameInterval100Ns.coerceAtLeast(333_333L))

        val setProbeRc = channel.controlTransfer(
            REQ_TYPE_SET_CLASS_IFACE,
            UVC_SET_CUR,
            VS_PROBE_CONTROL,
            vsIf,
            buf,
            probeLen,
            CONTROL_TIMEOUT_MS,
        )
        if (setProbeRc < 0) return null

        val getProbeRc = channel.controlTransfer(
            REQ_TYPE_GET_CLASS_IFACE,
            UVC_GET_CUR,
            VS_PROBE_CONTROL,
            vsIf,
            buf,
            probeLen,
            CONTROL_TIMEOUT_MS,
        )
        if (getProbeRc < 26) return null

        // 3. Commit the negotiated parameters while still on altSetting == 0.
        val commitRc = channel.controlTransfer(
            REQ_TYPE_SET_CLASS_IFACE,
            UVC_SET_CUR,
            VS_COMMIT_CONTROL,
            vsIf,
            buf,
            probeLen,
            CONTROL_TIMEOUT_MS,
        )
        if (commitRc < 0) return null

        val maxVideoFrameSize = readU32Le(buf, 18)
        val maxPayloadTransferSize = readU32Le(buf, 22).toInt().coerceAtLeast(0)
        val selectedAlt = selectAltSetting(config.altSettings, maxPayloadTransferSize) ?: return null

        return UvcNegotiatedStream(
            frame = frame,
            altSetting = selectedAlt,
            maxVideoFrameSize = maxVideoFrameSize,
            maxPayloadTransferSize = maxPayloadTransferSize,
        )
    }

    /**
     * Picks the smallest alternate setting able to carry [requiredPayloadBytes], with a graceful
     * fallback for cameras that return bogus `dwMaxPayloadTransferSize` (0 or > max alt setting).
     */
    fun selectAltSetting(
        altSettings: List<UvcStreamingAltSetting>,
        requiredPayloadBytes: Int,
    ): UvcStreamingAltSetting? {
        if (altSettings.isEmpty()) return null
        val sorted = altSettings.sortedBy { it.effectiveMaxPacketSize }

        // Bulk cameras typically expose a single altSetting (0) with a bulk endpoint.
        val bulkOnly = sorted.firstOrNull { it.transferType == UvcTransferType.BULK }
        val isoAlts = sorted.filter { it.transferType == UvcTransferType.ISOCHRONOUS }
        if (isoAlts.isEmpty()) return bulkOnly

        if (requiredPayloadBytes > 0) {
            isoAlts.firstOrNull { it.effectiveMaxPacketSize >= requiredPayloadBytes }?.let { return it }
        }
        // Fallback for cameras reporting 0 or bogus huge dwMaxPayloadTransferSize:
        return isoAlts.lastOrNull { it.effectiveMaxPacketSize <= MAX_SAFE_FALLBACK_ISO_PKT }
            ?: isoAlts.last()
    }

    private fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeU32Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun readU32Le(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
}
