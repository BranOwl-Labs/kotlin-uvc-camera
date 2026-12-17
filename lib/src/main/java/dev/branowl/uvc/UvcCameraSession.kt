package dev.branowl.uvc

import android.graphics.Bitmap
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Process
import dev.branowl.usb.iso.UsbIsoInStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * Pure-Kotlin Android USB UVC camera streaming session powered by `dev.branowl:android-usb-iso`.
 *
 * Uses a 2-thread producer/consumer pipeline:
 *  - Thread 1 (urgent priority): reads ISO batches (or Bulk transfers), strips UVC headers,
 *    and publishes complete frames into a 1-slot conflating mailbox (`< 0.2 ms`), ensuring
 *    JPEG decoding never starves the 16 ms Linux xHCI ISO URB ring.
 *  - Thread 2 (decoder): decodes the latest complete frame (MJPEG + missing-DHT fix or YUYV)
 *    into `ARGB_8888` [Bitmap]s and invokes `onFrame`.
 */
class UvcCameraSession(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val preferredResolutions: List<Pair<Int, Int>> = DEFAULT_PREFERRED_RESOLUTIONS,
    private val preferredFormats: List<UvcPixelFormat> = listOf(UvcPixelFormat.MJPEG, UvcPixelFormat.YUYV),
    private val onFrame: (Bitmap) -> Unit,
    private val onError: (Throwable) -> Unit = {},
) : Closeable {

    private data class LatestFrameBox(
        val bytes: ByteArray,
        val length: Int,
        val format: UvcPixelFormat,
        val width: Int,
        val height: Int,
    )

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val latestFrame = AtomicReference<LatestFrameBox?>(null)

    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var claimedVsInterface: UsbInterface? = null
    @Volatile private var isoStream: UsbIsoInStream? = null
    @Volatile private var readerThread: Thread? = null
    @Volatile private var decoderThread: Thread? = null
    @Volatile var activeNegotiatedStream: UvcNegotiatedStream? = null
        private set

    @Throws(IOException::class)
    fun start(): UvcNegotiatedStream {
        if (closed.get() || !running.compareAndSet(false, true)) {
            throw IOException("UvcCameraSession already started or closed")
        }

        val conn = usbManager.openDevice(device)
            ?: throw IOException("UsbManager.openDevice() returned null (missing permission?)")
        connection = conn

        try {
            val rawDesc = conn.rawDescriptors
                ?: throw IOException("USB device returned null rawDescriptors")
            val activeCfgVal = if (device.configurationCount > 0) device.getConfiguration(0).id else null
            val config = UvcDescriptorParser.parse(rawDesc, activeCfgVal)
                ?: throw IOException("No supported UVC MJPEG/YUYV VideoStreaming interface found")

            val vsAlt0 = findUsbInterface(device, config.videoStreamingInterface, altSetting = 0)
                ?: findUsbInterface(device, config.videoStreamingInterface, altSetting = null)
                ?: throw IOException("VideoStreaming interface ${config.videoStreamingInterface} not found")

            if (!conn.claimInterface(vsAlt0, true)) {
                throw IOException("Failed to claim VideoStreaming interface ${vsAlt0.id}")
            }
            claimedVsInterface = vsAlt0

            val controlChannel = UvcControlChannel { reqType, req, value, index, buf, len, timeout ->
                conn.controlTransfer(reqType, req, value, index, buf, len, timeout)
            }

            val candidates = rankCandidateFrames(config.frames)
            var startedStream: UvcNegotiatedStream? = null
            var startedIso: UsbIsoInStream? = null
            var lastFailure: Throwable? = null

            for (candidate in candidates) {
                val negotiated = UvcControlNegotiator.negotiate(controlChannel, config, candidate) ?: continue
                if (negotiated.altSetting.transferType == UvcTransferType.ISOCHRONOUS) {
                    val stream = UsbIsoInStream(
                        fd = conn.fileDescriptor,
                        interfaceNumber = negotiated.altSetting.interfaceNumber,
                        altSetting = negotiated.altSetting.altSetting,
                        endpointAddress = negotiated.altSetting.endpointAddress,
                        maxPacketSize = negotiated.altSetting.effectiveMaxPacketSize,
                    )
                    try {
                        stream.start()
                        startedIso = stream
                        startedStream = negotiated
                        break
                    } catch (e: IOException) {
                        stream.close()
                        lastFailure = e
                        // Try next smaller resolution/format on ENOSPC or bandwidth rejection.
                    }
                } else {
                    // Bulk UVC endpoint: no UsbIsoInStream needed!
                    startedStream = negotiated
                    break
                }
            }

            val chosen = startedStream
                ?: throw IOException("Failed to start UVC stream for any supported format", lastFailure)
            isoStream = startedIso
            activeNegotiatedStream = chosen

            val decThread = thread(name = "uvc-decoder", isDaemon = true) {
                runDecoderLoop()
            }
            decoderThread = decThread

            readerThread = thread(name = "uvc-reader", isDaemon = true) {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                runReaderLoop(conn, chosen, startedIso, decThread)
            }

            return chosen
        } catch (t: Throwable) {
            close()
            if (t is IOException) throw t
            throw IOException(t.message ?: "Failed to start UvcCameraSession", t)
        }
    }

    private fun runReaderLoop(
        conn: UsbDeviceConnection,
        negotiated: UvcNegotiatedStream,
        iso: UsbIsoInStream?,
        decThread: Thread,
    ) {
        val assembler = UvcFrameAssembler(
            format = negotiated.frame.format,
            width = negotiated.frame.width,
            height = negotiated.frame.height,
        )
        val publishFrame: (ByteArray, Int) -> Unit = { bytes, len ->
            // Copy exact frame bytes into conflated 1-slot mailbox so reader never stalls.
            latestFrame.set(
                LatestFrameBox(
                    bytes = bytes.copyOf(len),
                    length = len,
                    format = negotiated.frame.format,
                    width = negotiated.frame.width,
                    height = negotiated.frame.height,
                ),
            )
            LockSupport.unpark(decThread)
        }

        try {
            if (iso != null) {
                val maxPkt = negotiated.altSetting.effectiveMaxPacketSize
                val dataBuf = ByteBuffer.allocateDirect(maxPkt * UsbIsoInStream.DEFAULT_PACKETS_PER_URB)
                val meta = IntArray(UsbIsoInStream.DEFAULT_PACKETS_PER_URB * 2)
                while (running.get()) {
                    val count = iso.readBatch(dataBuf, meta, timeoutMs = 250)
                    if (count < 0) break
                    for (i in 0 until count) {
                        val off = meta[i * 2]
                        val len = meta[i * 2 + 1]
                        assembler.feedPacket(dataBuf, off, len, publishFrame)
                    }
                }
            } else {
                val bulkEp = findBulkInEndpoint(device, negotiated.altSetting)
                    ?: throw IOException("Bulk IN endpoint 0x${negotiated.altSetting.endpointAddress.toString(16)} not found")
                val bulkBuf = ByteArray((negotiated.maxPayloadTransferSize.coerceAtLeast(16_384)).coerceAtMost(65_536))
                while (running.get()) {
                    val read = conn.bulkTransfer(bulkEp, bulkBuf, bulkBuf.size, 250)
                    if (read > 0) {
                        assembler.feedPacket(bulkBuf, 0, read, publishFrame)
                    } else if (read < 0 && !running.get()) {
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) onError(t)
        } finally {
            LockSupport.unpark(decThread)
        }
    }

    private fun runDecoderLoop() {
        var reusablePixels: IntArray? = null
        while (running.get()) {
            val box = latestFrame.getAndSet(null)
            if (box == null) {
                LockSupport.parkNanos(50_000_000L) // 50 ms wake check
                continue
            }
            try {
                val bmp = when (box.format) {
                    UvcPixelFormat.MJPEG -> UvcFrameDecoder.decodeMjpegToBitmap(box.bytes, box.length)
                    UvcPixelFormat.YUYV -> {
                        val needed = box.width * box.height
                        if (reusablePixels == null || reusablePixels.size < needed) {
                            reusablePixels = IntArray(needed)
                        }
                        UvcFrameDecoder.decodeYuyvToBitmap(box.bytes, box.width, box.height, reusablePixels)
                    }
                }
                if (bmp != null && running.get()) {
                    onFrame(bmp)
                }
            } catch (t: Throwable) {
                if (running.get()) onError(t)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)

        // 1. Close native ISO stream first (wakes poll() via eventfd, reaps URBs, resets alt=0).
        val iso = isoStream
        isoStream = null
        try {
            iso?.close()
        } catch (_: Throwable) {
        }

        // 2. Wake & join reader/decoder threads briefly so nothing touches UsbDeviceConnection afterward.
        decoderThread?.let { LockSupport.unpark(it) }
        val current = Thread.currentThread()
        readerThread?.let { t -> if (t != current) runCatching { t.join(500) } }
        decoderThread?.let { t -> if (t != current) runCatching { t.join(500) } }
        readerThread = null
        decoderThread = null
        latestFrame.set(null)

        // 3. Release USB interface and close connection.
        val conn = connection
        val iface = claimedVsInterface
        connection = null
        claimedVsInterface = null
        if (conn != null) {
            if (iface != null) runCatching { conn.releaseInterface(iface) }
            runCatching { conn.close() }
        }
    }

    private fun rankCandidateFrames(frames: List<UvcFrameDescriptor>): List<UvcFrameDescriptor> {
        val result = mutableListOf<UvcFrameDescriptor>()
        for (fmt in preferredFormats) {
            for ((w, h) in preferredResolutions) {
                frames.firstOrNull { it.format == fmt && it.width == w && it.height == h }
                    ?.let { if (it !in result) result.add(it) }
            }
        }
        // Append remaining supported frames sorted near 640x480 first.
        frames
            .filter { it !in result }
            .sortedWith(
                compareBy<UvcFrameDescriptor>(
                    { preferredFormats.indexOf(it.format).let { idx -> if (idx < 0) 99 else idx } },
                    { kotlin.math.abs(it.width * it.height - 640 * 480) },
                ),
            )
            .forEach { result.add(it) }
        return result
    }

    private fun findUsbInterface(device: UsbDevice, id: Int, altSetting: Int?): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.id == id && (altSetting == null || iface.alternateSetting == altSetting)) {
                return iface
            }
        }
        return null
    }

    private fun findBulkInEndpoint(device: UsbDevice, alt: UvcStreamingAltSetting): UsbEndpoint? {
        val iface = findUsbInterface(device, alt.interfaceNumber, alt.altSetting)
            ?: findUsbInterface(device, alt.interfaceNumber, null)
            ?: return null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.address == alt.endpointAddress && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                return ep
            }
        }
        return null
    }

    companion object {
        val DEFAULT_PREFERRED_RESOLUTIONS: List<Pair<Int, Int>> = listOf(
            640 to 480,
            320 to 240,
            800 to 600,
            1280 to 720,
        )

        /** Returns true if [device] exposes a USB Video Class (`0x0E`) device or interface. */
        fun isUvcDevice(device: UsbDevice): Boolean {
            if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                    return true
                }
            }
            return false
        }

        fun findFirstUvcDevice(usbManager: UsbManager): UsbDevice? =
            usbManager.deviceList.values.firstOrNull { isUvcDevice(it) }
    }
}
