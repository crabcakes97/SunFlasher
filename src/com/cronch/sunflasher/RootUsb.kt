// RootUsb.kt — Kotlin side of the rootusb helper (src/native/rootusb.c,
// same helper Moto Flasher ships). The helper runs as root, opens a
// /dev/bus/usb/BBB/DDD node, and speaks a length-prefixed framing
// protocol over stdin/stdout:
//
//   Request:  [opcode:1][length:4 BE][payload]
//   Response: [status:1 'K'|'E'][length:4 BE][payload]
//   'V' version:          -> K + version string
//   'C' claim interface:  payload = u32 BE interface number
//   'W' bulk out:         payload = ep(1) + data -> K + u32 BE written
//   'R' bulk in:          payload = ep(1) + u32 BE len + u32 BE timeout
//                         -> K + data (0 bytes on timeout, not an error)
//   'T' control transfer: payload = reqType(1) + request(1) + value(2 BE)
//                         + index(2 BE) + length(4 BE) + timeout(4 BE) + data
//                         -> K + u32 BE count + data (IN only)
//   'X' close:            no response; the helper exits
//
// Why root: Android's UsbManager permission is granted per device
// instance, and a device that re-enumerates (FEL entry, reboot loops)
// becomes a NEW device each time, so the grant never sticks. Root +
// usbfs talks to the node directly, no dialog. The app still opens
// without root; USB transfers are the part that needs it.
package com.cronch.sunflasher

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream

object RootUsb {

    const val VID_ALLWINNER = 0x1F3A
    const val PID_FEL = 0xEFE8

    private fun binDir(ctx: Context): File = File(ctx.filesDir, "bin")
    fun binFile(ctx: Context): File = File(binDir(ctx), "rootusb")

    fun isInstalled(ctx: Context): Boolean {
        val bin = binFile(ctx)
        return bin.exists() && bin.canExecute()
    }

    /**
     * Extract assets/rootusb into files/bin/. Returns error or null.
     * 1.1.1: temp name + rename, never in-place truncate — a live
     * rootusb session runs from this binary and an in-place write
     * would fail with ETXTBSY.
     */
    fun install(ctx: Context): String? {
        return try {
            binDir(ctx).mkdirs()
            val out = binFile(ctx)
            val tmp = File(out.parentFile, out.name + ".new")
            ctx.assets.open("rootusb").use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(out)) {
                out.delete()
                check(tmp.renameTo(out)) { "rename failed for ${out.name}" }
            }
            binFile(ctx).setExecutable(true, false)
            null
        } catch (e: Exception) {
            "rootusb install failed: ${e.message}"
        }
    }

    /** One USB device as seen by the host. */
    data class UsbDev(
        val node: String,          // /dev/bus/usb/BBB/DDD
        val vid: Int,
        val pid: Int,
        val product: String?,
        val manufacturer: String?,
        val interfaceCount: Int,
        val bulkInEp: Int,         // -1 when unknown
        val bulkOutEp: Int,        // -1 when unknown
        val interfaceNumber: Int,  // interface carrying the bulk pair
    )

    /**
     * List USB devices via UsbManager (works without root and without
     * per-device permission — permission is only needed to open one).
     * [onlyVid]/[onlyPid] filter when non-null.
     */
    fun listDevices(ctx: Context, onlyVid: Int? = null, onlyPid: Int? = null): List<UsbDev> {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        val out = ArrayList<UsbDev>()
        for ((_, dev) in mgr.deviceList) {
            if (onlyVid != null && dev.vendorId != onlyVid) continue
            if (onlyPid != null && dev.productId != onlyPid) continue
            var inEp = -1
            var outEp = -1
            var ifaceNum = 0
            for (i in 0 until dev.interfaceCount) {
                val iface = dev.getInterface(i)
                var hasIn = false
                var hasOut = false
                var tmpIn = -1
                var tmpOut = -1
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) {
                        hasIn = true; tmpIn = ep.address
                    } else {
                        hasOut = true; tmpOut = ep.address
                    }
                }
                if (hasIn && hasOut) {
                    inEp = tmpIn; outEp = tmpOut; ifaceNum = iface.id
                    break
                }
            }
            out += UsbDev(
                node = dev.deviceName,
                vid = dev.vendorId,
                pid = dev.productId,
                product = try { dev.productName } catch (_: Exception) { null },
                manufacturer = try { dev.manufacturerName } catch (_: Exception) { null },
                interfaceCount = dev.interfaceCount,
                bulkInEp = inEp,
                bulkOutEp = outEp,
                interfaceNumber = ifaceNum,
            )
        }
        return out
    }

    /**
     * Sysfs scan through the root shell — the kernel's own view, used
     * as a cross-check and to find the /dev/bus/usb node when
     * UsbManager is empty. Returns raw lines "vid pid busnum devnum".
     */
    fun sysfsScan(onLine: (String) -> Unit): List<String> {
        val cmd = "for d in /sys/bus/usb/devices/*/idVendor; do " +
            "p=\${d%/idVendor}; " +
            "echo \"\$(cat \$d 2>/dev/null) \$(cat \$p/idProduct 2>/dev/null) " +
            "\$(cat \$p/busnum 2>/dev/null) \$(cat \$p/devnum 2>/dev/null) " +
            "\$(cat \$p/product 2>/dev/null)\"; done"
        val r = Fastboot.runSu(cmd, onLine)
        return r.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun nodePath(busnum: Int, devnum: Int): String =
        "/dev/bus/usb/%03d/%03d".format(busnum, devnum)

    class RootUsbException(message: String) : Exception(message)

    /**
     * One live rootusb session against one device node. All calls are
     * blocking; run them off the UI thread. [onLog] receives helper
     * stderr lines and transport notes.
     */
    class Session private constructor(
        private val proc: Process,
        private val stdin: OutputStream,
        private val stdout: InputStream,
        val node: String,
        private val onLog: (String) -> Unit,
    ) {
        @Volatile
        private var closed = false

        companion object {
            /** Open [node] with the helper running as root. */
            fun open(ctx: Context, node: String, onLog: (String) -> Unit): Session {
                val bin = binFile(ctx)
                val cmd = "'${bin.absolutePath}' '$node'"
                onLog("rootusb: su -c $cmd")
                val proc = ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(false)
                    .start()
                // Drain stderr to the log so the pipe never blocks.
                Thread {
                    try {
                        BufferedReader(InputStreamReader(proc.errorStream)).use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                onLog("rootusb stderr: $line")
                            }
                        }
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true; start() }
                return Session(proc, proc.outputStream, proc.inputStream, node, onLog)
            }
        }

        private fun writeFrame(op: Char, payload: ByteArray) {
            val hdr = ByteArray(5)
            hdr[0] = op.code.toByte()
            val len = payload.size
            hdr[1] = (len ushr 24).toByte()
            hdr[2] = (len ushr 16).toByte()
            hdr[3] = (len ushr 8).toByte()
            hdr[4] = len.toByte()
            stdin.write(hdr)
            if (len > 0) stdin.write(payload)
            stdin.flush()
        }

        private fun readExact(buf: ByteArray, off: Int, len: Int) {
            var got = 0
            while (got < len) {
                val n = stdout.read(buf, off + got, len - got)
                if (n < 0) throw RootUsbException("rootusb closed the pipe (helper died?)")
                got += n
            }
        }

        /** Send one framed request, return the response payload. */
        @Synchronized
        fun request(op: Char, payload: ByteArray = ByteArray(0)): ByteArray {
            check(!closed) { "rootusb session is closed" }
            writeFrame(op, payload)
            val hdr = ByteArray(5)
            readExact(hdr, 0, 5)
            val status = hdr[0].toInt().toChar()
            val len = ((hdr[1].toInt() and 0xFF) shl 24) or
                ((hdr[2].toInt() and 0xFF) shl 16) or
                ((hdr[3].toInt() and 0xFF) shl 8) or
                (hdr[4].toInt() and 0xFF)
            require(len in 0..(1024 * 1024)) { "rootusb response length $len is not sane" }
            val body = ByteArray(len)
            if (len > 0) readExact(body, 0, len)
            if (status == 'E') {
                throw RootUsbException(String(body, Charsets.UTF_8))
            }
            if (status != 'K') {
                throw RootUsbException("rootusb bad status byte 0x${status.code.toString(16)}")
            }
            return body
        }

        /** Helper version string, e.g. "rootusb 1.1.18". */
        fun version(): String = String(request('V'), Charsets.UTF_8)

        /** Claim one interface (helper disconnects kernel drivers first). */
        fun claim(interfaceNumber: Int) {
            val payload = ByteArray(4)
            payload[0] = (interfaceNumber ushr 24).toByte()
            payload[1] = (interfaceNumber ushr 16).toByte()
            payload[2] = (interfaceNumber ushr 8).toByte()
            payload[3] = interfaceNumber.toByte()
            request('C', payload)
        }

        /** Bulk OUT. Returns bytes written. */
        fun bulkOut(ep: Int, data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
            val payload = ByteArray(1 + length)
            payload[0] = ep.toByte()
            System.arraycopy(data, offset, payload, 1, length)
            val resp = request('W', payload)
            require(resp.size == 4) { "bulk out response ${resp.size} bytes, want 4" }
            return ((resp[0].toInt() and 0xFF) shl 24) or
                ((resp[1].toInt() and 0xFF) shl 16) or
                ((resp[2].toInt() and 0xFF) shl 8) or
                (resp[3].toInt() and 0xFF)
        }

        /** Bulk IN. Returns the bytes read (empty array on timeout). */
        fun bulkIn(ep: Int, length: Int, timeoutMs: Int): ByteArray {
            val payload = ByteArray(9)
            payload[0] = ep.toByte()
            payload[1] = (length ushr 24).toByte()
            payload[2] = (length ushr 16).toByte()
            payload[3] = (length ushr 8).toByte()
            payload[4] = length.toByte()
            payload[5] = (timeoutMs ushr 24).toByte()
            payload[6] = (timeoutMs ushr 16).toByte()
            payload[7] = (timeoutMs ushr 8).toByte()
            payload[8] = timeoutMs.toByte()
            return request('R', payload)
        }

        /** Control transfer. Returns (count, data). */
        fun control(
            reqType: Int, request: Int, value: Int, index: Int,
            length: Int, timeoutMs: Int, data: ByteArray = ByteArray(0),
        ): Pair<Int, ByteArray> {
            val payload = ByteArray(12 + data.size)
            payload[0] = reqType.toByte()
            payload[1] = request.toByte()
            payload[2] = (value ushr 8).toByte()
            payload[3] = value.toByte()
            payload[4] = (index ushr 8).toByte()
            payload[5] = index.toByte()
            // Wire-format quirk (rootusb.c do_control): the helper
            // reads wlen = BE32(payload+6) and timeout = BE32(payload+8)
            // — the two fields OVERLAP by 2 bytes (bytes 8..9 are both
            // wlen's low half and timeout's high half). So wlen goes at
            // 6..9 and only timeout's low 16 bits fit at 10..11; the
            // effective timeout is ((wlen & 0xFFFF) << 16) |
            // (timeoutMs & 0xFFFF). Transfers that answer return at
            // once, so the inflated timeout only matters on a stall.
            payload[6] = (length ushr 24).toByte()
            payload[7] = (length ushr 16).toByte()
            payload[8] = (length ushr 8).toByte()
            payload[9] = length.toByte()
            payload[10] = (timeoutMs ushr 8).toByte()
            payload[11] = timeoutMs.toByte()
            System.arraycopy(data, 0, payload, 12, data.size)
            val resp = request('T', payload)
            require(resp.size >= 4) { "control response ${resp.size} bytes, want >= 4" }
            val count = ((resp[0].toInt() and 0xFF) shl 24) or
                ((resp[1].toInt() and 0xFF) shl 16) or
                ((resp[2].toInt() and 0xFF) shl 8) or
                (resp[3].toInt() and 0xFF)
            val body = if (resp.size > 4) resp.copyOfRange(4, resp.size) else ByteArray(0)
            return count to body
        }

        fun close() {
            if (closed) return
            closed = true
            try {
                writeFrame('X', ByteArray(0))
            } catch (_: Exception) {
            }
            try { stdin.close() } catch (_: Exception) {}
            try { proc.destroy() } catch (_: Exception) {}
        }
    }
}
