// Fel.kt — Allwinner FEL protocol (BROM download mode), implemented
// from the protocol facts in sunxi-tools fel_lib.c / fel.c /
// soc_info.c (GPL-2.0; this is a clean-room reimplementation of the
// wire format and flows, not copied code).
//
// Two layers over USB bulk endpoints:
//   AWUC (USB layer): 32-byte packed LE header
//     { "AWUC"[8], length u32, unknown1 u32 = 0x0c000000,
//       request u16 (READ=0x11 / WRITE=0x12), length2 u32, pad[10] }
//     WRITE: header -> payload -> 13-byte "AWUS" ack.
//     READ:  header -> payload -> 13-byte "AWUS" ack.
//   FEL (BROM layer): 16-byte request { request, address, length,
//     pad } LE, sent as an AWUC WRITE payload, then the data phase,
//     then an 8-byte status reply.
//     VERSION=0x001, WRITE=0x101, EXEC=0x102, READ=0x103.
//   Version reply is 32 bytes: "AWUSBFEX", soc_id u32 LE (decoded as
//   (raw >> 8) & 0xFFFF), unknown_0a, protocol u16, two flag bytes,
//   scratchpad u32, pad[2].
//
// FEL and EFEX (the RAM U-Boot PhoenixSuit bootstraps) both
// enumerate as 1f3a:efe8 — the version probe is what tells them
// apart: a FEL BROM answers AWUSBFEX, EFEX does not speak FEL.
//
// Chunking: the A133 BROM runs USB at 408 MHz; hardware reports say
// big single uploads time out while 64 KiB chunks work, so FEL
// reads/writes here move in 64 KiB chunks with a 10 s timeout.
//
// v2 adds the SPL/U-Boot upload flow (sunxi-fel `spl`/`uboot`):
//   - secure-boot workaround (H6 monitor / SMC), checked via SID
//   - readl/writel + CP15 register access via scratch code blobs
//   - MMU backup/disable/restore around the SPL run
//   - SPL upload with the BROM stack swap dance (per-SoC
//     swap_buffers) executed through the fel-to-spl thunk, with
//     eGON header + checksum validation and eGON.FEL readback
//   - reset64 (RVBAR + RMR warm reset into AArch64)
//   - watchdog reset
// Per-SoC SRAM config is from upstream sunxi-tools soc_info.c
// (fetched 2026-11-29, incl. the merged A133 entry: spl 0x20000,
// scratch 0x21000, thunk 0x40400/0x200, swap {0x21000->0x40000,
// 0x400}, SRAM 148 KiB, SID 0x03006000, RVBAR 0x08100040,
// SECURE_BOOT_MONITOR_H6).
package com.cronch.sunflasher

object Fel {

    const val AW_USB_READ = 0x11
    const val AW_USB_WRITE = 0x12
    const val FEL_VERSION = 0x001
    const val FEL_WRITE = 0x101
    const val FEL_EXEC = 0x102
    const val FEL_READ = 0x103

    const val CHUNK = 64 * 1024
    const val TIMEOUT_MS = 10_000

    // Secure-boot workaround selectors (soc_info.c enum).
    const val SEC_BOOT_NONE = 0
    const val SEC_BOOT_SMC = 1
    const val SEC_BOOT_MONITOR_H6 = 2

    /** One BROM stack region the SPL upload must move aside:
     *  bytes the SPL would place at [buf1] go to [buf2] instead,
     *  and the thunk swaps them back around the SPL run. */
    data class SwapBuffer(val buf1: Long, val buf2: Long, val size: Long)

    /** Per-SoC FEL config. Null fields = not extracted from upstream. */
    data class SocInfo(
        val socId: Int,
        val name: String,
        val splAddr: Long? = null,
        val scratchAddr: Long? = null,
        val thunkAddr: Long? = null,
        val thunkSize: Long? = null,
        val swapBuffers: List<SwapBuffer> = emptyList(),
        val sramSize: Long? = null,
        val sidBase: Long? = null,
        val secBootWa: Int = SEC_BOOT_NONE,
        val secMemAddr: Long? = null,
        val rvbarReg: Long? = null,
        val rvbarRegAlt: Long? = null,
        val verReg: Long? = null,
        val watchdogReg: Long? = null,
        val watchdogVal: Long? = null,
        val needsL2en: Boolean = false,
        val mmuTtAddr: Long? = null,
        val icacheFix: Boolean = false,
    ) {
        /** True when the SPL upload flow has everything it needs. */
        val canUploadSpl: Boolean
            get() = splAddr != null && scratchAddr != null && thunkAddr != null &&
                thunkSize != null && sramSize != null
    }

    // Decoded SoC IDs (raw version field >> 8) & 0xFFFF.
    // Full FEL config for the 64-bit family + A133, from upstream
    // soc_info.c; names only for the rest.
    val SOCS: Map<Int, SocInfo> = listOf(
        SocInfo(0x1623, "A10"),
        SocInfo(0x1625, "A13"),           // also A10s, R8
        SocInfo(0x1651, "A20"),
        SocInfo(0x1650, "A23"),
        SocInfo(0x1633, "A31"),
        SocInfo(0x1667, "A33"),           // also R16
        SocInfo(
            0x1689, "A64", 0x10000, 0x11000, 0x31200, 0x200,
            listOf(
                SwapBuffer(0x11C00, 0x31400, 0x0400),
                SwapBuffer(0x15C00, 0x31800, 0x1400),
                SwapBuffer(0x17C00, 0x32c00, 0x0400),
            ),
            140 * 1024, 0x01C14000, SEC_BOOT_SMC, 0x40004, 0x017000A0,
            watchdogReg = 0x01C20Cb8, watchdogVal = 1,
        ),
        SocInfo(0x1639, "A80"),
        SocInfo(0x1663, "F1C100s"),
        SocInfo(0x1673, "A83T"),
        SocInfo(0x1680, "H3"),            // also H2+
        SocInfo(0x1681, "V3s"),
        SocInfo(0x1699, "B288"),
        SocInfo(0x1708, "T7"),
        SocInfo(
            0x1718, "H5", 0x10000, 0x11000, 0x31200, 0x200,
            listOf(
                SwapBuffer(0x11C00, 0x31400, 0x0400),
                SwapBuffer(0x15C00, 0x31800, 0x1400),
                SwapBuffer(0x17C00, 0x32c00, 0x0400),
            ),
            140 * 1024, 0x01C14000, SEC_BOOT_SMC, 0x40004, 0x017000A0,
            watchdogReg = 0x01C20Cb8, watchdogVal = 1,
        ),
        SocInfo(0x1701, "R40"),
        SocInfo(
            0x1719, "A63", 0x20000, 0x21000, 0x42200, 0x200,
            listOf(
                SwapBuffer(0x21C00, 0x42400, 0x0400),
                SwapBuffer(0x25C00, 0x42800, 0x1400),
                SwapBuffer(0x27C00, 0x43c00, 0x0400),
            ),
            144 * 1024, 0x03006000, SEC_BOOT_NONE, null, 0x09010040,
            watchdogReg = 0x030090b8, watchdogVal = 1,
        ),
        SocInfo(
            0x1728, "H6", 0x20000, 0x21000, 0x42200, 0x200,
            listOf(
                SwapBuffer(0x21C00, 0x42400, 0x0400),
                SwapBuffer(0x25C00, 0x42800, 0x1400),
                SwapBuffer(0x27C00, 0x43c00, 0x0400),
            ),
            144 * 1024, 0x03006000, SEC_BOOT_SMC, 0x100004, 0x09010040,
            watchdogReg = 0x030090b8, watchdogVal = 1,
        ),
        SocInfo(0x1816, "V536"),
        SocInfo(0x1817, "V831"),
        SocInfo(
            0x1823, "H616", 0x20000, 0x21000, 0x53a00, 0x200,
            listOf(SwapBuffer(0x21000, 0x52a00, 0x1000)),
            207 * 1024, 0x03006000, SEC_BOOT_MONITOR_H6, null, 0x09010040,
            rvbarRegAlt = 0x08100040, verReg = 0x03000024,
            watchdogReg = 0x030090b8, watchdogVal = 1,
        ), // also H618/H313
        SocInfo(
            0x1851, "R329", 0x100000, 0x101000, 0x13ba00, 0x200,
            listOf(SwapBuffer(0x101000, 0x13bc00, 0x0400)),
            1856 * 1024, 0x03006000, SEC_BOOT_NONE, null, 0x08100040,
            watchdogReg = 0x030090b8, watchdogVal = 1, mmuTtAddr = 0x130000,
        ),
        SocInfo(
            0x1886, "V853", 0x20000, 0x21000, 0x3a200, 0x200,
            listOf(SwapBuffer(0x21000, 0x38000, 0x1000)),
            132 * 1024, 0x03006000, SEC_BOOT_NONE, null, null,
            watchdogReg = 0x020500b8, watchdogVal = 0x16aa0001, icacheFix = true,
        ),
        SocInfo(0x1859, "R528"),          // D1/D1s/T113-S3 family
        SocInfo(0x1721, "V5"),
        SocInfo(
            0x1890, "A523", 0x44000, 0x45000, 0x40000, 0x200,
            listOf(SwapBuffer(0x45000, 0x40200, 0x0400)),
            96 * 1024, 0x03006000, SEC_BOOT_NONE, null, 0x08000040,
            watchdogReg = 0x02050008, watchdogVal = 0x16aa0001, icacheFix = true,
        ),
        SocInfo(
            0x1855, "A133", 0x20000, 0x21000, 0x40400, 0x200,
            listOf(SwapBuffer(0x21000, 0x40000, 0x400)),
            148 * 1024, 0x03006000, SEC_BOOT_MONITOR_H6, null, 0x08100040,
            watchdogReg = 0x030090b8, watchdogVal = 1,
        ), // sun50iw10
    ).associateBy { it.socId }

    fun socName(socId: Int): String = SOCS[socId]?.name ?: "unknown (0x${socId.toString(16)})"

    data class Version(
        val signature: String,
        val socIdRaw: Long,
        val socId: Int,
        val socName: String,
        val unknown0a: Long,
        val protocol: Int,
        val flag12: Int,
        val flag13: Int,
        val scratchpad: Long,
        val pad0: Long,
        val pad1: Long,
    ) {
        override fun toString(): String =
            "$signature soc=${"%08x".format(socId)}($socName) ${"%08x".format(unknown0a)} " +
                "ver=${"%04x".format(protocol)} ${"%02x".format(flag12)} ${"%02x".format(flag13)} " +
                "scratchpad=${"%08x".format(scratchpad)} ${"%08x".format(pad0)} ${"%08x".format(pad1)}"
    }

    class FelException(message: String) : Exception(message)

    /** Byte transport under FEL. RootUsb.Session is the real one;
     *  tests use a mock. bulkIn returns empty on timeout. */
    interface Transport {
        fun bulkOut(data: ByteArray, offset: Int, length: Int)
        fun bulkIn(length: Int, timeoutMs: Int): ByteArray
    }

    class RootUsbTransport(
        private val session: RootUsb.Session,
        private val epIn: Int,
        private val epOut: Int,
    ) : Transport {
        override fun bulkOut(data: ByteArray, offset: Int, length: Int) {
            var sent = 0
            while (sent < length) {
                val n = session.bulkOut(epOut, data, offset + sent, length - sent)
                if (n <= 0) throw FelException("bulk OUT wrote 0 bytes at $sent/$length")
                sent += n
            }
        }

        override fun bulkIn(length: Int, timeoutMs: Int): ByteArray =
            session.bulkIn(epIn, length, timeoutMs)
    }

    // fel-to-spl thunk (sunxi-tools thunks/fel-to-spl-thunk.S,
    // assembled with NDK clang 19, linked at 0; 276 bytes).
    // Appended after it at runtime: spl_addr u32, then the swap
    // table (buf1, buf2, size triples + zero terminator).
    private val THUNK_WORDS = longArrayOf(
        0xea000015L, 0xffffffffL, 0xffffffffL, 0xffffffffL,
        0xffffffffL, 0xffffffffL, 0xffffffffL, 0xffffffffL,
        0xffffffffL, 0xe320f000L, 0xe28f40e8L, 0xe4940004L,
        0xe4941004L, 0xe4946004L, 0xe3560000L, 0x012fff1eL,
        0xe5902000L, 0xe5913000L, 0xe2566004L, 0xe4812004L,
        0xe4803004L, 0x1afffff9L, 0xeafffff3L, 0xe59f80b0L,
        0xe24f0044L, 0xe520d004L, 0xe1a0d000L, 0xe10f2000L,
        0xe92d4004L, 0xe38220c0L, 0xe121f002L, 0xee112f10L,
        0xe3120004L, 0x03120a01L, 0x1a000013L, 0xebffffe5L,
        0xe59f706cL, 0xe1a00008L, 0xe5905010L, 0xe4902004L,
        0xe2555004L, 0xe0877002L, 0x1afffffbL, 0xe598200cL,
        0xe0577082L, 0x1a00000bL, 0xe59f2048L, 0xe5882008L,
        0xee072f9aL, 0xee102f10L, 0xe202280fL, 0xe3520806L,
        0xce072f95L, 0xe12fff38L, 0xea000004L, 0xe59f2028L,
        0xe5882008L, 0xea000002L, 0xe59f2020L, 0xe5882008L,
        0xebffffccL, 0xe8bd4004L, 0xe121f002L, 0xe59dd000L,
        0xe12fff1eL, 0x5f0a6c39L, 0x4c45462eL, 0x3f3f3f2eL,
        0x4441422eL,
    )

    private const val DRAM_BASE = 0x40000000L
    private const val DRAM_SIZE = 0x80000000L
    private const val SPL_CHECKSUM_SEED = 0x5F0A6C39L

    /**
     * One FEL session. All calls block; run off the UI thread.
     * [onLog] gets a verbose line for every transfer.
     */
    class Session(
        private val transport: Transport,
        private val onLog: (String) -> Unit,
    ) {
        /** SoC config, set by [version] (or [setSoc] in tests). */
        var soc: SocInfo? = null
            private set

        private var icacheHacked = false
        private var secureBootHandled = false

        fun setSoc(s: SocInfo?) {
            soc = s
        }

        private fun requireSoc(): SocInfo =
            soc ?: throw FelException("SoC unknown — run the version probe first")

        private fun requireScratch(): Long =
            requireSoc().scratchAddr
                ?: throw FelException("no scratch_addr for ${requireSoc().name} in the SoC table")

        private fun le32(v: Long): ByteArray = byteArrayOf(
            v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte(),
        )

        private fun rdLe32(b: ByteArray, off: Int): Long =
            (b[off].toLong() and 0xFF) or
                ((b[off + 1].toLong() and 0xFF) shl 8) or
                ((b[off + 2].toLong() and 0xFF) shl 16) or
                ((b[off + 3].toLong() and 0xFF) shl 24)

        private fun wordsToBytes(words: LongArray): ByteArray {
            val out = ByteArray(words.size * 4)
            for (i in words.indices) le32(words[i]).copyInto(out, i * 4)
            return out
        }

        private fun hexPreview(data: ByteArray, offset: Int, length: Int, max: Int = 16): String {
            val n = minOf(length, max)
            val sb = StringBuilder()
            for (i in 0 until n) sb.append("%02x ".format(data[offset + i]))
            if (length > max) sb.append("...")
            return sb.toString().trim()
        }

        private fun sendUsbRequest(type: Int, length: Int) {
            val req = ByteArray(32)
            "AWUC".toByteArray(Charsets.US_ASCII).copyInto(req, 0)
            le32(length.toLong()).copyInto(req, 8)
            le32(0x0c000000L).copyInto(req, 12)
            req[16] = type.toByte()
            req[17] = (type ushr 8).toByte()
            le32(length.toLong()).copyInto(req, 18)
            onLog("AWUC -> ${if (type == AW_USB_WRITE) "WRITE" else "READ"} len=$length [${hexPreview(req, 0, 32, 22)}]")
            transport.bulkOut(req, 0, req.size)
        }

        private fun readUsbResponse() {
            val resp = readExact(13, TIMEOUT_MS)
            val sig = String(resp, 0, 4, Charsets.US_ASCII)
            onLog("AWUS ack <- [${hexPreview(resp, 0, 13, 13)}]")
            if (sig != "AWUS") {
                throw FelException("bad AWUS ack: '${sig}' [${hexPreview(resp, 0, 13, 13)}] — not a FEL device? (EFEX shares 1f3a:efe8 and does not answer FEL)")
            }
        }

        private fun readExact(length: Int, timeoutMs: Int): ByteArray {
            val out = ByteArray(length)
            var got = 0
            while (got < length) {
                val chunk = transport.bulkIn(length - got, timeoutMs)
                if (chunk.isEmpty()) {
                    throw FelException("bulk IN timed out after $got/$length bytes (${timeoutMs}ms)")
                }
                System.arraycopy(chunk, 0, out, got, chunk.size)
                got += chunk.size
            }
            return out
        }

        /** AWUC WRITE: header, payload, ack. */
        fun usbWrite(data: ByteArray, offset: Int, length: Int) {
            sendUsbRequest(AW_USB_WRITE, length)
            onLog("AWUC payload -> $length bytes [${hexPreview(data, offset, length)}]")
            transport.bulkOut(data, offset, length)
            readUsbResponse()
        }

        /** AWUC READ: header, payload, ack. */
        fun usbRead(length: Int): ByteArray {
            sendUsbRequest(AW_USB_READ, length)
            val data = readExact(length, TIMEOUT_MS)
            onLog("AWUC payload <- $length bytes [${hexPreview(data, 0, length)}]")
            readUsbResponse()
            return data
        }

        private fun sendFelRequest(type: Int, address: Long, length: Long) {
            val req = ByteArray(16)
            le32(type.toLong()).copyInto(req, 0)
            le32(address).copyInto(req, 4)
            le32(length).copyInto(req, 8)
            onLog(
                "FEL -> ${when (type) {
                    FEL_VERSION -> "VERSION"; FEL_WRITE -> "WRITE"; FEL_EXEC -> "EXEC"; FEL_READ -> "READ"; else -> "0x${type.toString(16)}"
                }} addr=0x${address.toString(16)} len=$length"
            )
            usbWrite(req, 0, req.size)
        }

        private fun readFelStatus() {
            val status = usbRead(8)
            onLog("FEL status <- [${hexPreview(status, 0, 8, 8)}]")
        }

        /** AW_FEL_VERSION: who is on the other end. Also pins [soc]. */
        fun version(): Version {
            sendFelRequest(FEL_VERSION, 0, 0)
            val buf = usbRead(32)
            readFelStatus()
            val signature = String(buf, 0, 8, Charsets.US_ASCII)
            val socRaw = rdLe32(buf, 8)
            val socId = ((socRaw ushr 8) and 0xFFFF).toInt()
            val v = Version(
                signature = signature,
                socIdRaw = socRaw,
                socId = socId,
                socName = socName(socId),
                unknown0a = rdLe32(buf, 12),
                protocol = (buf[16].toInt() and 0xFF) or ((buf[17].toInt() and 0xFF) shl 8),
                flag12 = buf[18].toInt() and 0xFF,
                flag13 = buf[19].toInt() and 0xFF,
                scratchpad = rdLe32(buf, 20),
                pad0 = rdLe32(buf, 24),
                pad1 = rdLe32(buf, 28),
            )
            onLog("FEL version: $v (raw soc_id=0x${socRaw.toString(16)})")
            if (signature != "AWUSBFEX") {
                throw FelException("version signature '$signature' is not AWUSBFEX — device is not in FEL (EFEX?)")
            }
            soc = SOCS[socId]
            if (soc == null) onLog("FEL: no SoC config for id 0x${socId.toString(16)} — SPL upload unavailable")
            return v
        }

        /** FEL READ: device memory -> host, in 64 KiB chunks. */
        fun read(address: Long, length: Int): ByteArray {
            require(length >= 0) { "negative length" }
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = minOf(CHUNK, length - done)
                sendFelRequest(FEL_READ, address + done, n.toLong())
                val data = usbRead(n)
                readFelStatus()
                System.arraycopy(data, 0, out, done, n)
                done += n
                onLog("FEL read progress: $done/$length")
            }
            return out
        }

        /** FEL WRITE: host -> device memory, in 64 KiB chunks. */
        fun write(address: Long, data: ByteArray, offset: Int = 0, length: Int = data.size) {
            // Some SoCs (V853/A523) need the I-cache off before the
            // first write, else freshly written code may not run.
            val s = soc
            if (s != null && s.icacheFix && !icacheHacked) {
                disableIcache()
                icacheHacked = true
            }
            var done = 0
            while (done < length) {
                val n = minOf(CHUNK, length - done)
                sendFelRequest(FEL_WRITE, address + done, n.toLong())
                usbWrite(data, offset + done, n)
                readFelStatus()
                done += n
                onLog("FEL write progress: $done/$length")
            }
        }

        /** Write raw without the icache-fix pre-step (the fix itself
         *  uses this, like upstream's aw_fel_write_raw). */
        private fun writeRaw(address: Long, data: ByteArray) {
            var done = 0
            while (done < data.size) {
                val n = minOf(CHUNK, data.size - done)
                sendFelRequest(FEL_WRITE, address + done, n.toLong())
                usbWrite(data, done, n)
                readFelStatus()
                done += n
            }
        }

        /** FEL EXEC: run code at [address]. The BROM may not answer
         *  the status read if the code takes over the CPU — callers
         *  treat a status timeout after EXEC as "code is running". */
        fun exec(address: Long) {
            sendFelRequest(FEL_EXEC, address, 0)
            readFelStatus()
        }

        // ---- scratch-code helpers (readl/writel/CP15) ----

        private fun execScratch(code: LongArray, what: String) {
            val scratch = requireScratch()
            onLog("FEL scratch: $what (${code.size * 4} bytes @ 0x${scratch.toString(16)})")
            write(scratch, wordsToBytes(code))
            exec(scratch)
        }

        private fun disableIcache() {
            val code = longArrayOf(
                0xee110f10L, // mrc 15, 0, r0, cr1, cr0, {0} ; SCTLR
                0xe3c00a01L, // bic r0, r0, #0x1000
                0xee010f10L, // mcr 15, 0, r0, cr1, cr0, {0} ; SCTLR
                0xee070f15L, // mcr 15, 0, r0, cr7, cr5, {0} ; ICIALLU
                0xf57ff06fL, // isb sy
                0xe12fff1eL, // bx lr
            )
            val scratch = requireScratch()
            writeRaw(scratch, wordsToBytes(code))
            exec(scratch)
            onLog("FEL: I-cache disabled (icache_fix SoC)")
        }

        private fun enableL2Cache() {
            execScratch(
                longArrayOf(
                    0xee112f30L, // mrc 15, 0, r2, cr1, cr0, {1}
                    0xe3822002L, // orr r2, r2, #2
                    0xee012f30L, // mcr 15, 0, r2, cr1, cr0, {1}
                    0xe12fff1eL, // bx lr
                ), "enable L2 cache",
            )
        }

        /** readl: one 32-bit MMIO read via scratch code. */
        fun readl(addr: Long): Long = readlN(addr, 1)[0]

        /** readl_n: [count] sequential 32-bit reads from [addr]. */
        fun readlN(addr: Long, count: Int): LongArray {
            require(count in 1..244) { "readlN count $count out of range" }
            val maxWords = 0x100 - 12
            val code = longArrayOf(
                0xe59f0020L, // ldr r0, [pc, #32]
                0xe28f1024L, // add r1, pc, #36
                0xe59f201cL, // ldr r2, [pc, #28]
                0xe3520000L + maxWords, // cmp r2, #maxWords
                0xc3a02000L + maxWords, // movgt r2, #maxWords
                0xe2522001L, // subs r2, r2, #1
                0x412fff1eL, // bxmi lr
                0xe4903004L, // ldr r3, [r0], #4
                0xe4813004L, // str r3, [r1], #4
                0xeafffffaL, // b read_loop
                addr,
                count.toLong(),
            )
            val scratch = requireScratch()
            execScratch(code, "readl_n 0x${addr.toString(16)} x$count")
            val raw = read(scratch + 48, count * 4)
            val out = LongArray(count)
            for (i in 0 until count) out[i] = rdLe32(raw, i * 4)
            onLog("readl 0x${addr.toString(16)} = ${out.joinToString(", ") { "0x" + it.toString(16) }}")
            return out
        }

        /** writel: one 32-bit MMIO write via scratch code. */
        fun writel(addr: Long, value: Long) = writelN(addr, longArrayOf(value))

        /** writel_n: [values] to sequential addresses from [addr]. */
        fun writelN(addr: Long, values: LongArray) {
            require(values.size in 1..244) { "writelN count ${values.size} out of range" }
            val maxWords = 0x100 - 12
            val code = LongArray(12 + values.size)
            val head = longArrayOf(
                0xe59f0020L, // ldr r0, [pc, #32]
                0xe28f1024L, // add r1, pc, #36
                0xe59f201cL, // ldr r2, [pc, #28]
                0xe3520000L + maxWords, // cmp r2, #maxWords
                0xc3a02000L + maxWords, // movgt r2, #maxWords
                0xe2522001L, // subs r2, r2, #1
                0x412fff1eL, // bxmi lr
                0xe4913004L, // ldr r3, [r1], #4
                0xe4803004L, // str r3, [r0], #4
                0xeafffffaL, // b write_loop
                addr,
                values.size.toLong(),
            )
            head.copyInto(code)
            values.copyInto(code, 12)
            execScratch(code, "writel_n 0x${addr.toString(16)} x${values.size}")
            onLog("writel 0x${addr.toString(16)} = ${values.joinToString(", ") { "0x" + it.toString(16) }}")
        }

        /** Read a CP15 register via scratch code (mrc). */
        fun readCpReg(coproc: Int, opc1: Int, crn: Int, crm: Int, opc2: Int): Long {
            val opcode = 0xEE000000L or (1L shl 20) or (1L shl 4) or
                ((opc1 and 0x7).toLong() shl 21) or ((crn and 0xF).toLong() shl 16) or
                ((coproc and 0xF).toLong() shl 8) or ((opc2 and 0x7).toLong() shl 5) or
                (crm and 0xF).toLong()
            val scratch = requireScratch()
            execScratch(
                longArrayOf(
                    opcode,      // mrc coproc, opc1, r0, crn, crm, opc2
                    0xe58f0000L, // str r0, [pc]
                    0xe12fff1eL, // bx lr
                ), "mrc p$coproc,$opc1,c$crn,c$crm,$opc2",
            )
            val raw = read(scratch + 12, 4)
            return rdLe32(raw, 0)
        }

        /** Write a CP15 register via scratch code (mcr). */
        fun writeCpReg(coproc: Int, opc1: Int, crn: Int, crm: Int, opc2: Int, value: Long) {
            val opcode = 0xEE000000L or (1L shl 4) or
                ((opc1 and 0x7).toLong() shl 21) or ((crn and 0xF).toLong() shl 16) or
                ((coproc and 0xF).toLong() shl 8) or ((opc2 and 0x7).toLong() shl 5) or
                (crm and 0xF).toLong()
            execScratch(
                longArrayOf(
                    0xe59f000cL, // ldr r0, [pc, #12]
                    opcode,      // mcr coproc, opc1, r0, crn, crm, opc2
                    0xf57ff04fL, // dsb sy
                    0xf57ff06fL, // isb sy
                    0xe12fff1eL, // bx lr
                    value,
                ), "mcr p$coproc,$opc1,c$crn,c$crm,$opc2 = 0x${value.toString(16)}",
            )
        }

        private fun getSctlr(): Long = readCpReg(15, 0, 1, 0, 0)
        private fun getTtbr0(): Long = readCpReg(15, 0, 2, 0, 0)
        private fun getTtbcr(): Long = readCpReg(15, 0, 2, 0, 2)
        private fun getDacr(): Long = readCpReg(15, 0, 3, 0, 0)
        private fun setTtbr0(v: Long) = writeCpReg(15, 0, 2, 0, 0, v)
        private fun setTtbcr(v: Long) = writeCpReg(15, 0, 2, 0, 2, v)
        private fun setDacr(v: Long) = writeCpReg(15, 0, 3, 0, 0, v)

        /** BROM stack pointers (informational, logged). Returns
         *  (sp_irq, sp). */
        fun getStackInfo(): Pair<Long, Long> {
            val scratch = requireScratch()
            execScratch(
                longArrayOf(
                    0xe10f0000L, // mrs r0, CPSR
                    0xe3c0101fL, // bic r1, r0, #31
                    0xe3811012L, // orr r1, r1, #18
                    0xe121f001L, // msr CPSR_c, r1
                    0xe1a0100dL, // mov r1, sp
                    0xe121f000L, // msr CPSR_c, r0
                    0xe58f1004L, // str r1, [pc, #4]
                    0xe58fd004L, // str sp, [pc, #4]
                    0xe12fff1eL, // bx lr
                ), "get stack info",
            )
            val raw = read(scratch + 0x24, 8)
            val spIrq = rdLe32(raw, 0)
            val sp = rdLe32(raw, 4)
            onLog("stack pointers: sp_irq=0x${spIrq.toString(16)}, sp=0x${sp.toString(16)}")
            return spIrq to sp
        }

        // ---- secure boot workaround ----

        /**
         * If the SoC booted with secure boot on, FEL runs in
         * non-secure state and some registers are off-limits.
         * Upstream breaks out per-SoC (SMC or the H6 monitor
         * trick). No-op when secure boot is off. Safe to call
         * once per session; called automatically by [uploadSpl].
         */
        fun handleSecureBoot() {
            if (secureBootHandled) return
            secureBootHandled = true
            val s = requireSoc()
            when (s.secBootWa) {
                SEC_BOOT_NONE -> onLog("secure boot: no workaround for ${s.name}")
                SEC_BOOT_SMC -> {
                    val secMem = s.secMemAddr
                        ?: throw FelException("no sec_mem_addr for ${s.name}")
                    val raw = read(secMem, 4)
                    if (rdLe32(raw, 0) != 0L) {
                        onLog("secure boot: already in secure state")
                        return
                    }
                    onLog("secure boot: applying SMC workaround")
                    execScratch(
                        longArrayOf(0xe1600070L, 0xe12fff1eL), // smc #0; bx lr
                        "secure boot SMC",
                    )
                }
                SEC_BOOT_MONITOR_H6 -> {
                    val sid = s.sidBase
                        ?: throw FelException("no sid_base for ${s.name}")
                    // SID+0xa0 is the "secure boot register".
                    if (readl(sid + 0xa0) == 0L) {
                        onLog("secure boot: off (SID secure-boot bit clear)")
                        return
                    }
                    // LCJS efuse reads non-zero only from secure state.
                    if (readl(sid + 0x248) != 0L) {
                        onLog("secure boot: workaround already applied")
                        return
                    }
                    onLog("secure boot: applying H6 monitor workaround")
                    // A133 BROM clears SRAM (incl. monitor vectors)
                    // entering non-secure state; MVBAR still points
                    // there. Plant "mov pc, lr" at MVBAR+0x8 so the
                    // SMC returns straight to the caller.
                    write(0x300c8, le32(0xe1a0f00eL))
                    val monCode = longArrayOf(
                        0xe1600070L, // smc #0
                        0xe3a02403L, // mov r2, #0x3000000
                        0xe3822a22L, // orr r2, r2, #0x22000 (GICC base)
                        0xe5920000L, // ldr r0, [r2] (GICC_CTLR)
                        0xe3800006L, // orr r0, r0, #0x6 (ACKCTL+Grp1En)
                        0xe5820000L, // str r0, [r2]
                        0xe3a00000L, // mov r0, #0 (.NS=0)
                        0xee010f11L, // mcr 15, 0, r0, c1, c1, 0 (SCR)
                        0xe10f0000L, // mrs r0, CPSR
                        0xe3c0001fL, // bic r0, r0, #0x1f
                        0xe3800013L, // orr r0, r0, #0x13 (SVC)
                        0xe121f000L, // msr CPSR_c, r0
                        0xe12fff1eL, // bx lr
                    )
                    val scratch = requireScratch()
                    write(scratch, wordsToBytes(monCode))
                    exec(scratch)
                    onLog("secure boot: monitor workaround done")
                }
                else -> onLog("secure boot: unknown workaround ${s.secBootWa}, skipping")
            }
        }

        // ---- MMU backup / disable / restore ----

        /**
         * If the BROM left the MMU on, back up its translation
         * table and turn MMU+I-cache+branch prediction off so the
         * SPL sees a flat map. Returns the table (4096 words) or
         * null when the MMU was already off.
         */
        fun backupAndDisableMmu(): LongArray? {
            val sctlr = getSctlr()
            val masked = sctlr and (((0x3L shl 22) or (0x7L shl 11) or (1L shl 6) or 1L).inv())
            if (masked != 0x00050038L) {
                throw FelException("unexpected SCTLR 0x${sctlr.toString(16)} — BROM config differs from upstream assumptions")
            }
            if (sctlr and 1L == 0L) {
                onLog("MMU is not enabled by BROM")
                return null
            }
            val dacr = getDacr()
            if (dacr != 0x55555555L) throw FelException("unexpected DACR 0x${dacr.toString(16)}")
            val ttbcr = getTtbcr()
            if (ttbcr != 0L) throw FelException("unexpected TTBCR 0x${ttbcr.toString(16)}")
            val ttbr0 = getTtbr0()
            if (ttbr0 and 0x3FFFL != 0L) throw FelException("unexpected TTBR0 0x${ttbr0.toString(16)}")

            onLog("reading MMU translation table from 0x${ttbr0.toString(16)}")
            val raw = read(ttbr0, 16 * 1024)
            val tt = LongArray(4096)
            for (i in 0 until 4096) tt[i] = rdLe32(raw, i * 4)
            for (i in 0 until 4096) {
                if (((tt[i] ushr 1) and 1L) != 1L || ((tt[i] ushr 18) and 1L) != 0L) {
                    throw FelException("MMU: entry $i is not a section descriptor")
                }
                if ((tt[i] ushr 20) != i.toLong()) {
                    throw FelException("MMU: entry $i is not a direct mapping")
                }
            }
            onLog("disabling I-cache, MMU and branch prediction")
            execScratch(
                longArrayOf(
                    0xee110f10L, // mrc 15, 0, r0, cr1, cr0, {0}
                    0xe3c00001L, // bic r0, r0, #1
                    0xe3c00b06L, // bic r0, r0, #0x1800
                    0xee010f10L, // mcr 15, 0, r0, cr1, cr0, {0}
                    0xe12fff1eL, // bx lr
                ), "disable MMU",
            )
            return tt
        }

        /** Re-enable the MMU with the backed-up table (DRAM set
         *  write-combine, BROM section cached — upstream behavior). */
        fun restoreAndEnableMmu(tt: LongArray) {
            val ttbr0 = getTtbr0()
            onLog("setting write-combine mapping for DRAM")
            val dramFirst = (DRAM_BASE ushr 20).toInt()
            val dramLast = ((DRAM_BASE + DRAM_SIZE) ushr 20).toInt()
            for (i in dramFirst until dramLast) {
                tt[i] = tt[i] and (((7L shl 12) or (1L shl 3) or (1L shl 2)).inv())
                tt[i] = tt[i] or (1L shl 12) // TEXCB 00100
            }
            onLog("setting cached mapping for BROM")
            tt[0xFFF] = tt[0xFFF] and (((7L shl 12) or (1L shl 3) or (1L shl 2)).inv())
            tt[0xFFF] = tt[0xFFF] or (1L shl 12) or (1L shl 3) or (1L shl 2) // TEXCB 00111
            onLog("writing back MMU translation table to 0x${ttbr0.toString(16)}")
            write(ttbr0, wordsToBytes(tt))
            onLog("enabling I-cache, MMU and branch prediction")
            execScratch(
                longArrayOf(
                    0xe3a00000L, // mov r0, #0
                    0xee080f17L, // mcr 15, 0, r0, cr8, cr7, {0} (TLBIALL)
                    0xee070f15L, // mcr 15, 0, r0, cr7, cr5, {0} (ICIALLU)
                    0xee070fd5L, // mcr 15, 0, r0, cr7, cr5, {6} (BPIALL)
                    0xf57ff04fL, // dsb sy
                    0xf57ff06fL, // isb sy
                    0xee110f10L, // mrc 15, 0, r0, cr1, cr0, {0}
                    0xe3800001L, // orr r0, r0, #1
                    0xe3800b06L, // orr r0, r0, #0x1800
                    0xee010f10L, // mcr 15, 0, r0, cr1, cr0, {0}
                    0xe12fff1eL, // bx lr
                ), "enable MMU",
            )
        }

        private fun generateMmuTable(): LongArray {
            val tt = LongArray(4096)
            for (i in 0 until 4096) tt[i] = 0x00000DE2L or (i.toLong() shl 20)
            tt[0x000] = tt[0x000] or 0x1000L
            tt[0xFFF] = tt[0xFFF] or 0x1000L
            return tt
        }

        // ---- SPL upload ----

        /**
         * Validate an eGON SPL header (magic + length + checksum).
         * Returns spl_len (the SRAM-resident part size).
         */
        fun checkSplHeader(buf: ByteArray): Long {
            if (buf.size < 32) throw FelException("SPL: file too small (${buf.size} bytes)")
            val magic = String(buf, 4, 8, Charsets.US_ASCII)
            if (magic != "eGON.BT0") throw FelException("SPL: eGON header not found (got '$magic')")
            val splLen = rdLe32(buf, 16)
            if (splLen > buf.size || splLen % 4L != 0L) {
                throw FelException("SPL: bad length in eGON header ($splLen)")
            }
            var checksum = (2L * rdLe32(buf, 12) - SPL_CHECKSUM_SEED) and 0xFFFFFFFFL
            var i = 0L
            while (i < splLen / 4) {
                checksum = (checksum - rdLe32(buf, (i * 4).toInt())) and 0xFFFFFFFFL
                i++
            }
            if (checksum != 0L) throw FelException("SPL: checksum check failed")
            onLog("SPL header ok: spl_len=$splLen")
            return splLen
        }

        /**
         * Upload + execute an SPL (sunxi-fel `spl`): validates the
         * eGON header, writes the SPL to spl_addr with BROM stack
         * regions redirected to their swap buffers, runs it via
         * the thunk (which swaps the stacks back around the SPL
         * call), and verifies the SPL returned to FEL (signature
         * becomes eGON.FEL). DRAM is usable afterwards. Returns
         * spl_len. Throws FelException on any failure.
         */
        fun uploadSpl(buf: ByteArray): Long {
            val s = requireSoc()
            if (!s.canUploadSpl) {
                throw FelException(
                    "SPL upload needs full SoC config (spl/scratch/thunk/sram) — ${s.name} has " +
                        "spl=${s.splAddr?.let { "0x" + it.toString(16) } ?: "?"}, " +
                        "scratch=${s.scratchAddr?.let { "0x" + it.toString(16) } ?: "?"}, " +
                        "thunk=${s.thunkAddr?.let { "0x" + it.toString(16) } ?: "?"}"
                )
            }
            val splAddr = s.splAddr!!
            val thunkAddr = s.thunkAddr!!
            val thunkSizeMax = s.thunkSize!!
            val sramSize = s.sramSize!!

            handleSecureBoot()
            val splLen = checkSplHeader(buf)

            // Size limit: SRAM, first swap-backup region, thunk.
            var splLenLimit = sramSize
            for (sb in s.swapBuffers) {
                if (sb.buf2 >= splAddr && sb.buf2 < splAddr + splLenLimit) {
                    splLenLimit = sb.buf2 - splAddr
                }
            }
            if (thunkAddr - splAddr < splLenLimit) splLenLimit = thunkAddr - splAddr
            if (splLen > splLenLimit) {
                throw FelException("SPL: too large (need $splLen, have $splLenLimit)")
            }

            if (s.needsL2en) {
                onLog("enabling the L2 cache")
                enableL2Cache()
            }
            getStackInfo()

            var tt = backupAndDisableMmu()
            if (tt == null && s.mmuTtAddr != null) {
                val ttAddr = s.mmuTtAddr!!
                if (ttAddr and 0x3FFFL != 0L) throw FelException("SPL: mmu_tt_addr must be 16K aligned")
                onLog("generating new MMU translation table at 0x${ttAddr.toString(16)}")
                setDacr(0x55555555L)
                setTtbcr(0L)
                setTtbr0(ttAddr)
                tt = generateMmuTable()
            }

            // Write the SPL, redirecting the parts that would land
            // on BROM stack regions to their backup buffers.
            var remaining = splLen.toInt()
            var srcOff = 0
            var curAddr = splAddr
            for (sb in s.swapBuffers) {
                if (remaining > 0 && curAddr < sb.buf1) {
                    var n = (sb.buf1 - curAddr).toInt()
                    if (n > remaining) n = remaining
                    write(curAddr, buf, srcOff, n)
                    curAddr += n; srcOff += n; remaining -= n
                }
                if (remaining > 0 && curAddr == sb.buf1) {
                    var n = sb.size.toInt()
                    if (n > remaining) n = remaining
                    onLog("SPL: redirecting 0x${sb.buf1.toString(16)} chunk ($n bytes) to backup 0x${sb.buf2.toString(16)}")
                    write(sb.buf2, buf, srcOff, n)
                    curAddr += n; srcOff += n; remaining -= n
                }
            }
            if (remaining > 0) write(curAddr, buf, srcOff, remaining)

            // Build + run the thunk: code + spl_addr + swap table.
            val thunkWords = LongArray(THUNK_WORDS.size + 1 + (s.swapBuffers.size + 1) * 3)
            THUNK_WORDS.copyInto(thunkWords)
            var idx = THUNK_WORDS.size
            thunkWords[idx++] = splAddr
            for (sb in s.swapBuffers) {
                thunkWords[idx++] = sb.buf1
                thunkWords[idx++] = sb.buf2
                thunkWords[idx++] = sb.size
            }
            thunkWords[idx++] = 0; thunkWords[idx++] = 0; thunkWords[idx++] = 0
            val thunkBytes = wordsToBytes(thunkWords)
            if (thunkBytes.size > thunkSizeMax) {
                throw FelException("SPL: bad thunk size (need ${thunkBytes.size}, have $thunkSizeMax)")
            }
            onLog("executing the SPL via thunk @ 0x${thunkAddr.toString(16)}")
            write(thunkAddr, thunkBytes)
            exec(thunkAddr)
            onLog("SPL exec returned")

            // Upstream sleeps 250 ms here (works around an
            // unidentified race), then checks the signature.
            Thread.sleep(250)
            val sigRaw = read(splAddr + 4, 8)
            val sig = String(sigRaw, Charsets.US_ASCII)
            if (sig != "eGON.FEL") {
                throw FelException(
                    "SPL: failure code '$sig' (want eGON.FEL; eGON.BAD = checksum, eGON.??? = cache on)"
                )
            }
            onLog("SPL ok: DRAM is up, back in FEL")

            if (tt != null) restoreAndEnableMmu(tt)
            return splLen
        }

        /**
         * Pass boot info to U-Boot via the sunxi SPL header fields
         * (script address + uEnv length at spl_addr+0x18), when the
         * SPL in SRAM is a sunxi SPL. No-op otherwise.
         */
        fun passFelInfo(scriptAddr: Long, uEnvLen: Long) {
            val s = requireSoc()
            val splAddr = s.splAddr ?: return
            val sigRaw = read(splAddr + 0x14, 4)
            if (String(sigRaw, 0, 3, Charsets.US_ASCII) != "SPL") {
                onLog("passFelInfo: no sunxi SPL signature, skipping")
                return
            }
            val ver = sigRaw[3].toInt() and 0xFF
            if (ver < 1 || ver > 31) {
                onLog("passFelInfo: SPL version $ver unsupported, skipping")
                return
            }
            onLog("passing boot info via sunxi SPL: script=0x${scriptAddr.toString(16)}, uEnv len=$uEnvLen")
            val transfer = ByteArray(8)
            le32(scriptAddr).copyInto(transfer, 0)
            le32(uEnvLen).copyInto(transfer, 4)
            write(splAddr + 0x18, transfer)
        }

        /**
         * reset64: store [entry] in RVBAR and request an AArch64
         * warm reset (RMR). The device leaves FEL and starts
         * executing at [entry] in AArch64 — the FEL session is
         * over after this.
         */
        fun reset64(entry: Long) {
            val s = requireSoc()
            var rvbar = s.rvbarReg
                ?: throw FelException("reset64: no RVBAR register known for ${s.name}")
            val alt = s.rvbarRegAlt
            val verReg = s.verReg
            if (alt != null && verReg != null) {
                val v = readl(verReg)
                if (v and 0xFFL != 0L) rvbar = alt
            }
            val rmrMode = (1L shl 1) or 1L // RR + AA64
            val code = longArrayOf(
                0xe59f0028L, // ldr r0, [rvbar_reg]
                0xe59f1028L, // ldr r1, [entry_point]
                0xe5801000L, // str r1, [r0]
                0xf57ff04fL, // dsb sy
                0xf57ff06fL, // isb sy
                0xe59f101cL, // ldr r1, [rmr_mode]
                0xee1c0f50L, // mrc 15, 0, r0, cr12, cr0, {2} (RMR)
                0xe1800001L, // orr r0, r0, r1
                0xee0c0f50L, // mcr 15, 0, r0, cr12, cr0, {2}
                0xf57ff06fL, // isb sy
                0xe320f003L, // wfi
                0xeafffffdL, // b loop
                rvbar,
                entry,
                rmrMode,
            )
            onLog("reset64: entry 0x${entry.toString(16)} -> RVBAR 0x${rvbar.toString(16)}, RMR warm reset")
            val scratch = requireScratch()
            write(scratch, wordsToBytes(code))
            // The status read may never come back (CPU reset) —
            // exec() throwing here is expected and fine.
            try {
                exec(scratch)
            } catch (e: FelException) {
                onLog("reset64: no FEL status back (${e.message}) — expected, CPU is resetting")
            }
        }

        /** Watchdog reset: reboot out of FEL without a power cycle. */
        fun wdReset() {
            val s = requireSoc()
            val reg = s.watchdogReg
                ?: throw FelException("wdreset: no watchdog info for ${s.name}")
            val value = s.watchdogVal ?: 1L
            onLog("wdreset: writel 0x${reg.toString(16)} = 0x${value.toString(16)}")
            writel(reg, value)
            onLog("watchdog reset requested")
        }
    }
}
