package dev.branowl.uvc

/** Supported UVC video payload encodings. */
enum class UvcPixelFormat {
    MJPEG,
    YUYV,
}

/** USB endpoint transfer mode on a VideoStreaming alternate setting. */
enum class UvcTransferType {
    ISOCHRONOUS,
    BULK,
}

data class UvcFrameDescriptor(
    val formatIndex: Int,
    val frameIndex: Int,
    val format: UvcPixelFormat,
    val width: Int,
    val height: Int,
    val defaultFrameInterval100Ns: Long,
) {
    val defaultFps: Float
        get() = if (defaultFrameInterval100Ns > 0L) 10_000_000f / defaultFrameInterval100Ns else 30f
}

data class UvcStreamingAltSetting(
    val interfaceNumber: Int,
    val altSetting: Int,
    val endpointAddress: Int,
    val transferType: UvcTransferType,
    /** True per-microframe byte capacity including USB 2.0 high-bandwidth multiplier (up to 3x1024 = 3072). */
    val effectiveMaxPacketSize: Int,
)

data class UvcDeviceConfig(
    val bcdUvc: Int,
    val videoControlInterface: Int,
    val videoStreamingInterface: Int,
    val frames: List<UvcFrameDescriptor>,
    val altSettings: List<UvcStreamingAltSetting>,
)

/**
 * Clean-room pure-Kotlin USB Video Class (UVC 1.0 / 1.1 / 1.5) binary descriptor parser.
 *
 * Parses `UsbDeviceConnection.rawDescriptors` strictly within the active USB configuration's
 * `wTotalLength` bounds, guarding against malformed `bLength == 0` entries and supporting both
 * IAD (`0x0B`) and legacy no-IAD UVC 1.0 webcams.
 */
object UvcDescriptorParser {
    private const val DESC_CONFIGURATION = 0x02
    private const val DESC_INTERFACE = 0x04
    private const val DESC_ENDPOINT = 0x05
    private const val DESC_CS_INTERFACE = 0x24

    private const val CLASS_VIDEO = 0x0E
    private const val SUBCLASS_VIDEOCONTROL = 0x01
    private const val SUBCLASS_VIDEOSTREAMING = 0x02

    private const val VC_HEADER = 0x01
    private const val VS_FORMAT_UNCOMPRESSED = 0x04
    private const val VS_FRAME_UNCOMPRESSED = 0x05
    private const val VS_FORMAT_MJPEG = 0x06
    private const val VS_FRAME_MJPEG = 0x07

    // Standard UVC YUY2 GUID: 32595559-0000-0010-8000-00AA00389B71 (little-endian "YUY2" prefix)
    private val GUID_YUY2 = byteArrayOf(
        0x59, 0x55, 0x59, 0x32,
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00,
        0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    /**
     * Parses raw USB descriptors for the specified [activeConfigurationValue] (or the first
     * configuration descriptor if `null`). Returns `null` if no usable VideoStreaming interface
     * with supported MJPEG or YUYV frames is present.
     */
    fun parse(
        rawDescriptors: ByteArray,
        activeConfigurationValue: Int? = null,
    ): UvcDeviceConfig? {
        if (rawDescriptors.size < 9) return null

        // Locate the active configuration block boundaries so multi-config devices never bleed together.
        val (cfgStart, cfgEnd) = findConfigurationBounds(rawDescriptors, activeConfigurationValue)
            ?: return null

        var bcdUvc = 0x0100
        var vcInterface = -1
        var vsInterface = -1
        var currentInterface = -1
        var currentInterfaceClass = -1
        var currentInterfaceSubClass = -1
        var currentAltSetting = 0

        var activeFormatIndex = -1
        var activeFormatKind: UvcPixelFormat? = null

        val frames = mutableListOf<UvcFrameDescriptor>()
        val altSettings = mutableListOf<UvcStreamingAltSetting>()

        var offset = cfgStart
        while (offset + 2 <= cfgEnd) {
            val len = rawDescriptors[offset].toInt() and 0xFF
            if (len < 2 || offset + len > cfgEnd) break
            val type = rawDescriptors[offset + 1].toInt() and 0xFF

            when (type) {
                DESC_INTERFACE -> {
                    if (len >= 9) {
                        val ifaceNum = rawDescriptors[offset + 2].toInt() and 0xFF
                        val alt = rawDescriptors[offset + 3].toInt() and 0xFF
                        val cls = rawDescriptors[offset + 5].toInt() and 0xFF
                        val sub = rawDescriptors[offset + 6].toInt() and 0xFF
                        currentInterface = ifaceNum
                        currentAltSetting = alt
                        currentInterfaceClass = cls
                        currentInterfaceSubClass = sub
                        if (cls == CLASS_VIDEO && sub == SUBCLASS_VIDEOCONTROL && vcInterface < 0) {
                            vcInterface = ifaceNum
                        } else if (cls == CLASS_VIDEO && sub == SUBCLASS_VIDEOSTREAMING && vsInterface < 0) {
                            vsInterface = ifaceNum
                        }
                    }
                }

                DESC_CS_INTERFACE -> {
                    if (len >= 3 && currentInterfaceClass == CLASS_VIDEO) {
                        val subType = rawDescriptors[offset + 2].toInt() and 0xFF
                        if (currentInterfaceSubClass == SUBCLASS_VIDEOCONTROL && subType == VC_HEADER && len >= 5) {
                            bcdUvc = readU16Le(rawDescriptors, offset + 3)
                        } else if (currentInterfaceSubClass == SUBCLASS_VIDEOSTREAMING && currentInterface == vsInterface) {
                            when (subType) {
                                VS_FORMAT_MJPEG -> {
                                    if (len >= 5) {
                                        activeFormatIndex = rawDescriptors[offset + 3].toInt() and 0xFF
                                        activeFormatKind = UvcPixelFormat.MJPEG
                                    }
                                }
                                VS_FORMAT_UNCOMPRESSED -> {
                                    if (len >= 21) {
                                        val fmtIdx = rawDescriptors[offset + 3].toInt() and 0xFF
                                        if (matchesGuid(rawDescriptors, offset + 5, GUID_YUY2)) {
                                            activeFormatIndex = fmtIdx
                                            activeFormatKind = UvcPixelFormat.YUYV
                                        } else {
                                            activeFormatIndex = -1
                                            activeFormatKind = null
                                        }
                                    }
                                }
                                VS_FRAME_MJPEG, VS_FRAME_UNCOMPRESSED -> {
                                    val expectedFormat = if (subType == VS_FRAME_MJPEG) {
                                        UvcPixelFormat.MJPEG
                                    } else {
                                        UvcPixelFormat.YUYV
                                    }
                                    if (len >= 25 && activeFormatIndex > 0 && activeFormatKind == expectedFormat) {
                                        val frameIdx = rawDescriptors[offset + 3].toInt() and 0xFF
                                        val width = readU16Le(rawDescriptors, offset + 5)
                                        val height = readU16Le(rawDescriptors, offset + 7)
                                        val defaultInterval = readU32Le(rawDescriptors, offset + 21)
                                        if (width > 0 && height > 0 && frameIdx > 0) {
                                            frames.add(
                                                UvcFrameDescriptor(
                                                    formatIndex = activeFormatIndex,
                                                    frameIndex = frameIdx,
                                                    format = expectedFormat,
                                                    width = width,
                                                    height = height,
                                                    defaultFrameInterval100Ns = defaultInterval,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                DESC_ENDPOINT -> {
                    if (
                        len >= 7 &&
                        currentInterfaceClass == CLASS_VIDEO &&
                        currentInterfaceSubClass == SUBCLASS_VIDEOSTREAMING &&
                        currentInterface == vsInterface
                    ) {
                        val epAddr = rawDescriptors[offset + 2].toInt() and 0xFF
                        val attrs = rawDescriptors[offset + 3].toInt() and 0x03
                        val isIn = (epAddr and 0x80) != 0
                        val transfer = when (attrs) {
                            0x01 -> UvcTransferType.ISOCHRONOUS
                            0x02 -> UvcTransferType.BULK
                            else -> null
                        }
                        if (isIn && transfer != null) {
                            val rawMaxPkt = readU16Le(rawDescriptors, offset + 4)
                            val effectiveMax = computeEffectiveMaxPacketSize(rawMaxPkt, transfer)
                            if (effectiveMax > 0) {
                                altSettings.add(
                                    UvcStreamingAltSetting(
                                        interfaceNumber = currentInterface,
                                        altSetting = currentAltSetting,
                                        endpointAddress = epAddr,
                                        transferType = transfer,
                                        effectiveMaxPacketSize = effectiveMax,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            offset += len
        }

        if (vsInterface < 0 || frames.isEmpty() || altSettings.isEmpty()) return null
        return UvcDeviceConfig(
            bcdUvc = bcdUvc,
            videoControlInterface = vcInterface.coerceAtLeast(0),
            videoStreamingInterface = vsInterface,
            frames = frames,
            altSettings = altSettings.sortedBy { it.effectiveMaxPacketSize },
        )
    }

    /**
     * Computes true per-microframe byte capacity from USB `wMaxPacketSize`, accounting for
     * USB 2.0 high-bandwidth isochronous bits `12..11` (`+1` transactions per microframe).
     */
    fun computeEffectiveMaxPacketSize(rawMaxPacketSize: Int, transferType: UvcTransferType): Int {
        val base = rawMaxPacketSize and 0x07FF
        if (transferType != UvcTransferType.ISOCHRONOUS) return base
        val multiplier = ((rawMaxPacketSize ushr 11) and 0x03) + 1
        return base * multiplier
    }

    private fun findConfigurationBounds(raw: ByteArray, targetConfigValue: Int?): Pair<Int, Int>? {
        var offset = 0
        var firstCfg: Pair<Int, Int>? = null
        while (offset + 2 <= raw.size) {
            val len = raw[offset].toInt() and 0xFF
            if (len < 2 || offset + len > raw.size) break
            val type = raw[offset + 1].toInt() and 0xFF
            if (type == DESC_CONFIGURATION && len >= 9) {
                val totalLen = readU16Le(raw, offset + 2).coerceAtLeast(len)
                val cfgValue = raw[offset + 5].toInt() and 0xFF
                val end = (offset + totalLen).coerceAtMost(raw.size)
                val bounds = offset to end
                if (firstCfg == null) firstCfg = bounds
                if (targetConfigValue == null || cfgValue == targetConfigValue) {
                    return bounds
                }
                offset = end
                continue
            }
            offset += len
        }
        return firstCfg
    }

    private fun matchesGuid(buf: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset + expected.size > buf.size) return false
        for (i in expected.indices) {
            if (buf[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun readU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
}
