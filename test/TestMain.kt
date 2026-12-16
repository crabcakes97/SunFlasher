// TestMain.kt — JVM tests for SunFlasher's pure-logic layers:
// RC6 (standard vector + roundtrips), ImageWty (imagewty-tool
// fixtures + synthesized plain-v3 / RC6-encrypted-v1 images),
// Fel (mock transport implementing the device side of AWUC/FEL,
// incl. scratch-blob + thunk emulation for the SPL upload flow),
// UbootImage (legacy mkimage + FIT), Gpt.
// Run: see test/run_tests.sh
package com.cronch.sunflasher

import java.io.File
import java.util.zip.CRC32
import kotlin.random.Random

private var failures = 0

private fun check(cond: Boolean, what: String) {
    if (cond) println("ok: $what") else {
        println("FAIL: $what")
        failures++
    }
}

private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

private fun le32(b: ByteArray, off: Int): Long =
    (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8) or
        ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)

private fun putLe32(b: ByteArray, off: Int, v: Long) {
    b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
    b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
}

private fun putLe64(b: ByteArray, off: Int, v: Long) {
    putLe32(b, off, v); putLe32(b, off + 4, v ushr 32)
}

private fun putBe32(b: ByteArray, off: Int, v: Long) {
    b[off] = (v ushr 24).toByte(); b[off + 1] = (v ushr 16).toByte()
    b[off + 2] = (v ushr 8).toByte(); b[off + 3] = v.toByte()
}

// ---------- RC6 ----------

private fun testRc6() {
    // Standard vector: RC6-32/20/16, zero key, zero plaintext.
    val key = ByteArray(16)
    val block = ByteArray(16)
    val s = Rc6.expandKey(key)
    Rc6.encryptBlock(s, block, 0)
    check(hex(block) == "8fc3a53656b1f778c129df4e9848a41e", "RC6 zero vector encrypt")
    Rc6.decryptBlock(s, block, 0)
    check(block.all { it == 0.toByte() }, "RC6 zero vector decrypt")

    // Roundtrips with the three IMAGEWTY keys (256-bit).
    for ((fill, last) in listOf(0x00 to 'i', 0x01 to 'm', 0x02 to 'g')) {
        val k = ByteArray(32) { fill.toByte() }
        k[31] = last.code.toByte()
        val data = Random(42).nextBytes(4096)
        val copy = data.copyOf()
        Rc6.encryptInPlace(k, copy, 0, copy.size)
        check(!copy.contentEquals(data), "RC6 encrypt changes data (key '$last')")
        Rc6.decryptInPlace(k, copy, 0, copy.size)
        check(copy.contentEquals(data), "RC6 roundtrip (key '$last')")
    }
}

// ---------- ImageWty ----------

private fun extractTo(imageFile: File, image: ImageWty.Image, entry: ImageWty.Entry): ByteArray {
    val out = File.createTempFile("sunflasher-test", ".bin")
    out.deleteOnExit()
    ImageWty.extract(imageFile, image, entry, out) {}
    return out.readBytes()
}

private fun testFixtures(dir: File) {
    // imagewty-tool synthetic demos: 6 entries, known payloads.
    val expectedReadme = "IMAGEWTY synthetic demo. Not bootable; do not flash to a device.\n" +
        "Contains two editable demo.fex entries, their checksums, and an empty file.\n" +
        "All payloads were created for this project; no vendor firmware is included.\n"
    val payloadA = "IMAGEWTY demo payload A.\nEdit this text, then repack the dump.\n"
    val payloadB = "IMAGEWTY demo payload B.\nSame archive name, different content.\n"
    for (name in listOf("demo-v3.img", "demo-v4.img")) {
        val f = File(dir, name)
        check(ImageWty.looksLikeImageWty(f), "$name: looksLikeImageWty")
        val img = ImageWty.parse(f) {}
        check(img.entries.size == 6, "$name: 6 entries (got ${img.entries.size})")
        check(!img.encrypted, "$name: plaintext")
        val names = img.entries.map { it.filename }
        check(
            names == listOf("README.txt", "demo.fex", "Vdemo.fex", "demo.fex", "Vdemo.fex", "empty.fex"),
            "$name: entry names ($names)",
        )
        val readme = extractTo(f, img, img.entries[0])
        check(String(readme, Charsets.US_ASCII) == expectedReadme, "$name: README payload")
        val a = extractTo(f, img, img.entries[1])
        check(String(a, Charsets.US_ASCII) == payloadA, "$name: demo.fex A payload")
        val b = extractTo(f, img, img.entries[3])
        check(String(b, Charsets.US_ASCII) == payloadB, "$name: demo.fex B payload")
        val empty = extractTo(f, img, img.entries[5])
        check(empty.isEmpty(), "$name: empty.fex is empty")
    }
}

private fun testSynthetic(dir: File) {
    for ((name, expectEncrypted) in listOf("plain-v3.img" to false, "enc-v1.img" to true)) {
        val f = File(dir, name)
        check(ImageWty.looksLikeImageWty(f), "$name: looksLikeImageWty")
        val img = ImageWty.parse(f) {}
        check(img.encrypted == expectEncrypted, "$name: encrypted=$expectEncrypted")
        check(img.entries.size == 4, "$name: 4 entries")
        check(img.hardwareId == 0x1855L, "$name: hardware id 0x1855")
        check(img.usbVendorId == 0x1F3AL && img.usbProductId == 0xEFE8L, "$name: usb ids")
        for (entry in img.entries) {
            val expected = File(dir, "expected-${entry.filename}").readBytes()
            val got = extractTo(f, img, entry)
            check(got.contentEquals(expected), "$name: ${entry.filename} bytes match (${got.size} vs ${expected.size})")
        }
    }
    // Sparse + garbage rejection.
    val sparse = File.createTempFile("sparse", ".img")
    sparse.writeBytes(byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte()) + ByteArray(2048))
    check(ImageWty.looksLikeSparse(sparse), "sparse magic detected")
    check(!ImageWty.looksLikeImageWty(sparse), "sparse is not IMAGEWTY")
    val junk = File.createTempFile("junk", ".img")
    junk.writeBytes(Random(7).nextBytes(4096))
    check(!ImageWty.looksLikeImageWty(junk), "junk is not IMAGEWTY")
}

// ---------- FEL (mock device) ----------

/** Device side of AWUC/FEL: parses AWUC headers, answers FEL
 *  requests from fake memory (1 MiB flat + sparse 4 KiB pages for
 *  DRAM addresses), and emulates the scratch-code blobs and the
 *  fel-to-spl thunk the SPL upload flow executes. */
private class MockFelDevice : Fel.Transport {
    val memory = ByteArray(1024 * 1024) { (it * 7 + 3).toByte() }
    private val pages = HashMap<Long, ByteArray>()
    var execAddr: Long = -1
    var writeCount = 0
    var rvbarWritten: Long = -1
    var resetEntry: Long = -1
    var resetMode: Long = -1
    var mmuDisabled = false
    private var pendingRead: ByteArray? = null
    private var pendingFel: Triple<Int, Long, Long>? = null // type, addr, len
    private var expectingFelPayload = false

    fun readMem(addr: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var i = 0
        while (i < len) {
            val a = addr + i
            if (a < memory.size) {
                val n = minOf(len - i, (memory.size - a).toInt())
                System.arraycopy(memory, a.toInt(), out, i, n)
                i += n
            } else {
                val page = pages[a ushr 12]
                val off = (a and 0xFFF).toInt()
                val n = minOf(len - i, 4096 - off)
                if (page != null) System.arraycopy(page, off, out, i, n)
                i += n
            }
        }
        return out
    }

    fun writeMem(addr: Long, data: ByteArray, off: Int = 0, len: Int = data.size) {
        var i = 0
        while (i < len) {
            val a = addr + i
            if (a < memory.size) {
                val n = minOf(len - i, (memory.size - a).toInt())
                System.arraycopy(data, off + i, memory, a.toInt(), n)
                i += n
            } else {
                val page = pages.getOrPut(a ushr 12) { ByteArray(4096) }
                val poff = (a and 0xFFF).toInt()
                val n = minOf(len - i, 4096 - poff)
                System.arraycopy(data, off + i, page, poff, n)
                i += n
            }
        }
    }

    private fun rdWord(addr: Long): Long = le32(readMem(addr, 4), 0)

    private fun wrWord(addr: Long, v: Long) {
        val b = ByteArray(4)
        putLe32(b, 0, v)
        writeMem(addr, b)
    }

    override fun bulkOut(data: ByteArray, offset: Int, length: Int) {
        val slice = data.copyOfRange(offset, offset + length)
        if (length == 32 && String(slice, 0, 4, Charsets.US_ASCII) == "AWUC") {
            val len = le32(slice, 8).toInt()
            val req = (slice[16].toInt() and 0xFF) or ((slice[17].toInt() and 0xFF) shl 8)
            if (req == Fel.AW_USB_WRITE) {
                expectingFelPayload = len == 16 || pendingFel?.first == Fel.FEL_WRITE
                pendingRead = ack()
            } else if (req == Fel.AW_USB_READ) {
                pendingRead = buildReadResponse(len) + ack()
            }
            return
        }
        // Payload of an AWUC WRITE.
        if (expectingFelPayload && length == 16 && pendingFel == null) {
            pendingFel = Triple(le32(slice, 0).toInt(), le32(slice, 4), le32(slice, 8))
            expectingFelPayload = false
        } else if (pendingFel?.first == Fel.FEL_WRITE) {
            writeMem(pendingFel!!.second, slice)
            writeCount++
            pendingFel = null
        }
    }

    private fun ack(): ByteArray {
        val a = ByteArray(13)
        "AWUS".toByteArray(Charsets.US_ASCII).copyInto(a, 0)
        return a
    }

    private fun buildReadResponse(len: Int): ByteArray {
        val fel = pendingFel
        if (fel == null) return ByteArray(len)
        return when (fel.first) {
            Fel.FEL_VERSION -> {
                pendingFel = null
                val v = ByteArray(32)
                "AWUSBFEX".toByteArray(Charsets.US_ASCII).copyInto(v, 0)
                putLe32(v, 8, 0x00185500L)      // soc_id raw -> 0x1855 A133
                putLe32(v, 12, 1)
                v[16] = 1; v[17] = 0            // protocol 1
                v[18] = 0x44; v[19] = 0x08
                putLe32(v, 20, 0x42200L)        // scratchpad (A133 hardware report)
                v
            }
            Fel.FEL_READ -> {
                val addr = fel.second
                pendingFel = null
                readMem(addr, len)
            }
            Fel.FEL_EXEC -> {
                execAddr = fel.second
                pendingFel = null
                emulateExec(fel.second)
                ByteArray(len) // status
            }
            else -> {
                pendingFel = null
                ByteArray(len) // status
            }
        }
    }

    /** Emulate the scratch blobs + thunk by their first words. */
    private fun emulateExec(addr: Long) {
        val w0 = rdWord(addr)
        when {
            w0 == 0xea000015L -> emulateThunk(addr)
            w0 == 0xe59f0020L -> { // readl_n / writel_n
                val w7 = rdWord(addr + 28)
                val target = rdWord(addr + 40)
                val count = rdWord(addr + 44).toInt()
                when (w7) {
                    0xe4903004L -> writeMem(addr + 48, readMem(target, count * 4))
                    0xe4913004L -> writeMem(target, readMem(addr + 48, count * 4))
                }
            }
            rdWord(addr + 4) == 0xe58f0000L -> { // mrc blob
                val crn = ((w0 ushr 16) and 0xF).toInt()
                val crm = (w0 and 0xF).toInt()
                val opc2 = ((w0 ushr 5) and 0x7).toInt()
                val value = when {
                    crn == 1 && crm == 0 && opc2 == 0 -> 0x00050038L // SCTLR, MMU off
                    crn == 2 && crm == 0 && opc2 == 0 -> 0x30000L    // TTBR0
                    crn == 3 && crm == 0 && opc2 == 0 -> 0x55555555L // DACR
                    else -> 0L
                }
                wrWord(addr + 12, value)
            }
            w0 == 0xe10f0000L -> { // stack info blob
                wrWord(addr + 0x24, 0x21F00L)
                wrWord(addr + 0x28, 0x21F80L)
            }
            w0 == 0xee110f10L && rdWord(addr + 4) == 0xe3c00001L -> mmuDisabled = true
            w0 == 0xe59f0028L -> { // reset64 blob
                rvbarWritten = rdWord(addr + 48)
                resetEntry = rdWord(addr + 52)
                resetMode = rdWord(addr + 56)
            }
            // smc / monitor / mcr / icache / L2 / enable-MMU: no-op
            else -> { }
        }
    }

    private fun emulateThunk(thunkAddr: Long) {
        val splAddr = rdWord(thunkAddr + 276)
        val swaps = mutableListOf<Triple<Long, Long, Long>>()
        var i = 0
        while (true) {
            val base = thunkAddr + 280 + i * 12
            val buf1 = rdWord(base)
            val buf2 = rdWord(base + 4)
            val size = rdWord(base + 8)
            if (buf1 == 0L && buf2 == 0L && size == 0L) break
            swaps.add(Triple(buf1, buf2, size))
            i++
        }
        fun swapAll() {
            for ((b1, b2, sz) in swaps) {
                val tmp = readMem(b1, sz.toInt())
                writeMem(b1, readMem(b2, sz.toInt()))
                writeMem(b2, tmp)
            }
        }
        swapAll()
        // "SPL ran and returned to FEL": signature becomes eGON.FEL.
        writeMem(splAddr + 4, "eGON.FEL".toByteArray(Charsets.US_ASCII))
        swapAll()
    }

    override fun bulkIn(length: Int, timeoutMs: Int): ByteArray {
        val p = pendingRead ?: return ByteArray(0)
        val n = minOf(length, p.size)
        val out = p.copyOfRange(0, n)
        pendingRead = if (n < p.size) p.copyOfRange(n, p.size) else null
        return out
    }
}

private fun testFel() {
    val device = MockFelDevice()
    val session = Fel.Session(device) {}
    val v = session.version()
    check(v.signature == "AWUSBFEX", "FEL version signature")
    check(v.socId == 0x1855, "FEL soc id 0x1855 (got 0x${v.socId.toString(16)})")
    check(v.socName == "A133", "FEL soc name A133 (got ${v.socName})")
    check(v.scratchpad == 0x42200L, "FEL scratchpad 0x42200")

    val data = session.read(0x1000, 300)
    check(data.contentEquals(device.memory.copyOfRange(0x1000, 0x1000 + 300)), "FEL read matches memory")

    val payload = Random(9).nextBytes(200)
    session.write(0x20000, payload)
    check(device.memory.copyOfRange(0x20000, 0x20000 + 200).contentEquals(payload), "FEL write landed in memory")

    // Chunked write > 64 KiB: three FEL WRITE ops.
    val big = Random(11).nextBytes(150 * 1024)
    val before = device.writeCount
    session.write(0x30000, big)
    check(device.writeCount - before == 3, "FEL 150KiB write chunked into 3 (got ${device.writeCount - before})")
    check(device.memory.copyOfRange(0x30000, 0x30000 + big.size).contentEquals(big), "FEL chunked write bytes")

    session.exec(0x20000)
    check(device.execAddr == 0x20000L, "FEL exec address")

    // SoC table spot checks.
    check(Fel.SOCS[0x1855]?.splAddr == 0x20000L, "A133 spl_addr 0x20000")
    check(Fel.SOCS[0x1855]?.scratchAddr == 0x21000L, "A133 scratch_addr 0x21000")
    check(Fel.SOCS[0x1855]?.thunkAddr == 0x40400L, "A133 thunk_addr 0x40400")
    check(Fel.SOCS[0x1855]?.canUploadSpl == true, "A133 canUploadSpl")
    check(Fel.SOCS[0x1623]?.canUploadSpl == false, "A10 cannot upload SPL (name only)")
    check(Fel.SOCS[0x1823]?.name == "H616", "H616 in table")
    check(Fel.socName(0x9999).startsWith("unknown"), "unknown SoC labeled")
}

// ---------- SPL / U-Boot image builders ----------

/** Synthetic eGON SPL inside a 32 KiB-padded combined image. */
private fun buildSpl(splLen: Int): ByteArray {
    val buf = ByteArray(0x8000)
    putLe32(buf, 0, 0xEA00000EL) // jump
    "eGON.BT0".toByteArray(Charsets.US_ASCII).copyInto(buf, 4)
    putLe32(buf, 16, splLen.toLong())
    "SPL".toByteArray(Charsets.US_ASCII).copyInto(buf, 0x14)
    buf[0x17] = 2 // sunxi SPL version
    val dtOff = 0x40
    "sun50i-a133-test".toByteArray(Charsets.US_ASCII).copyInto(buf, dtOff)
    putLe32(buf, 0x20, dtOff.toLong())
    for (i in 0x80 until splLen) buf[i] = (i * 13 + 7).toByte()
    var sum = 0L
    var i = 0
    while (i < splLen / 4) {
        if (i != 3) sum = (sum + le32(buf, i * 4)) and 0xFFFFFFFFL
        i++
    }
    putLe32(buf, 12, (0x5F0A6C39L + sum) and 0xFFFFFFFFL)
    return buf
}

private fun crc32(b: ByteArray, off: Int, len: Int): Long {
    val c = CRC32()
    c.update(b, off, len)
    return c.value
}

private fun buildLegacy(data: ByteArray, load: Long, entry: Long, name: String): ByteArray {
    val hdr = ByteArray(64)
    putBe32(hdr, 0, 0x27051956L)
    putBe32(hdr, 12, data.size.toLong())
    putBe32(hdr, 16, load)
    putBe32(hdr, 20, entry)
    putBe32(hdr, 24, crc32(data, 0, data.size))
    hdr[28] = 5 // os
    hdr[29] = 2 // arch ARM
    hdr[30] = 5 // type firmware
    hdr[31] = 0 // comp none
    name.toByteArray(Charsets.US_ASCII).copyInto(hdr, 32)
    putBe32(hdr, 4, crc32(hdr, 0, 64)) // crc field still zero here
    return hdr + data
}

/** Minimal FDT writer for FIT tests. */
private class FdtBuilder {
    private val strBlock = ArrayList<Byte>()
    private val strOffs = HashMap<String, Int>()
    private val struct = ArrayList<Byte>()

    private fun intern(s: String): Int = strOffs.getOrPut(s) {
        val off = strBlock.size
        for (c in s.toByteArray(Charsets.UTF_8)) strBlock.add(c)
        strBlock.add(0)
        off
    }

    private fun be32(v: Long) {
        struct.add((v ushr 24).toByte()); struct.add((v ushr 16).toByte())
        struct.add((v ushr 8).toByte()); struct.add(v.toByte())
    }

    private fun align() { while (struct.size % 4 != 0) struct.add(0) }

    fun beginNode(name: String) {
        be32(1)
        for (c in name.toByteArray(Charsets.UTF_8)) struct.add(c)
        struct.add(0)
        align()
    }

    fun endNode() { be32(2) }

    fun prop(name: String, value: ByteArray) {
        be32(3); be32(value.size.toLong()); be32(intern(name).toLong())
        for (c in value) struct.add(c)
        align()
    }

    fun propStr(name: String, value: String) =
        prop(name, value.toByteArray(Charsets.UTF_8) + byteArrayOf(0))

    fun propCell(name: String, value: Long) {
        val b = ByteArray(4)
        putBe32(b, 0, value)
        prop(name, b)
    }

    fun finish(): ByteArray {
        be32(9)
        val structOff = 40
        val stringsOff = structOff + struct.size
        val total = stringsOff + strBlock.size
        val out = ByteArray(total)
        putBe32(out, 0, 0xd00dfeedL)
        putBe32(out, 4, total.toLong())
        putBe32(out, 8, structOff.toLong())
        putBe32(out, 12, stringsOff.toLong())
        putBe32(out, 16, 40)
        putBe32(out, 20, 17)
        putBe32(out, 24, 16)
        putBe32(out, 32, strBlock.size.toLong())
        putBe32(out, 36, struct.size.toLong())
        struct.toByteArray().copyInto(out, structOff)
        strBlock.toByteArray().copyInto(out, stringsOff)
        return out
    }
}

private fun testSplUpload() {
    val splLen = 0x2000 // crosses the A133 swap region at 0x21000
    val image = buildSpl(splLen)

    // Header validation.
    val device0 = MockFelDevice()
    val session0 = Fel.Session(device0) {}
    session0.setSoc(Fel.SOCS[0x1855])
    check(session0.checkSplHeader(image) == splLen.toLong(), "SPL header check passes")
    val bad = image.copyOf()
    bad[0x100] = (bad[0x100] + 1).toByte()
    var threw = false
    try { session0.checkSplHeader(bad) } catch (_: Fel.FelException) { threw = true }
    check(threw, "SPL bad checksum rejected")

    // dt_name extraction.
    val info = UbootImage.parseSpl(image)
    check(info.splLen == splLen.toLong(), "parseSpl spl_len")
    check(info.dtName == "sun50i-a133-test", "parseSpl dt_name (got ${info.dtName})")

    // Full upload against the mock (secure-boot off path, MMU off).
    val device = MockFelDevice()
    val session = Fel.Session(device) {}
    session.version() // pins A133
    val got = session.uploadSpl(image)
    check(got == splLen.toLong(), "uploadSpl returns spl_len")

    // Thunk structure in memory at 0x40400.
    check(le32(device.readMem(0x40400, 4), 0) == 0xea000015L, "thunk first word is branch")
    check(le32(device.readMem(0x40400 + 276, 4), 0) == 0x20000L, "thunk spl_addr")
    check(le32(device.readMem(0x40400 + 280, 4), 0) == 0x21000L, "thunk swap buf1")
    check(le32(device.readMem(0x40400 + 284, 4), 0) == 0x40000L, "thunk swap buf2")
    check(le32(device.readMem(0x40400 + 288, 4), 0) == 0x400L, "thunk swap size")
    check(le32(device.readMem(0x40400 + 292, 4), 0) == 0L, "thunk swap terminator")

    // SPL bytes landed at their true addresses, signature flipped
    // to eGON.FEL by the "run". The chunk that crossed the BROM
    // stack region (0x21000) was redirected to 0x40000 and the
    // thunk swapped it back after the run — so the stack region
    // holds its original bytes again and the SPL chunk sits at
    // 0x40000.
    val landed = device.readMem(0x20000, splLen)
    val expected = image.copyOfRange(0, splLen)
    "eGON.FEL".toByteArray(Charsets.US_ASCII).copyInto(expected, 4)
    device.memory.copyOfRange(0x21000, 0x21400).copyInto(expected, 0x1000)
    check(landed.contentEquals(expected), "SPL bytes at 0x20000, stack region restored")
    check(
        device.readMem(0x40000, 0x400).contentEquals(image.copyOfRange(0x1000, 0x1400)),
        "redirected SPL chunk at 0x40000",
    )

    // passFelInfo writes script addr + len at spl+0x18.
    session.passFelInfo(0x43100000L, 20)
    check(le32(device.readMem(0x20018, 4), 0) == 0x43100000L, "passFelInfo script addr")
    check(le32(device.readMem(0x2001C, 4), 0) == 20L, "passFelInfo uEnv len")

    // reset64 records RVBAR/entry/mode in the mock.
    session.reset64(0x4A000000L)
    check(device.rvbarWritten == 0x08100040L, "reset64 RVBAR (got 0x${device.rvbarWritten.toString(16)})")
    check(device.resetEntry == 0x4A000000L, "reset64 entry")
    check(device.resetMode == 3L, "reset64 RMR mode (RR|AA64)")

    // SoC without full config refuses.
    val session2 = Fel.Session(MockFelDevice()) {}
    session2.setSoc(Fel.SOCS[0x1623]) // A10, name only
    var threw2 = false
    try { session2.uploadSpl(image) } catch (_: Fel.FelException) { threw2 = true }
    check(threw2, "uploadSpl refuses SoC without config")
}

private fun testUbootLegacy() {
    val ubootData = Random(3).nextBytes(5000)
    val combined = buildSpl(0x800) + buildLegacy(ubootData, 0x4A000000L, 0x4A000000L, "U-Boot test")
    // buildSpl is 0x8000 bytes, so the legacy image sits at 0x8000.
    check(UbootImage.isLegacy(combined, 0x8000), "legacy image detected at 0x8000")
    val img = UbootImage.parseLegacy(combined, 0x8000)
    check(img.loadAddr == 0x4A000000L && img.entry == 0x4A000000L, "legacy load/entry")
    check(img.dataSize == ubootData.size.toLong(), "legacy data size")
    check(img.name == "U-Boot test", "legacy name (got '${img.name}')")

    val device = MockFelDevice()
    val session = Fel.Session(device) {}
    session.setSoc(Fel.SOCS[0x1855])
    val res = UbootImage.loadUboot(session, combined, "sun50i-a133-test") {}
    check(res.entry == 0x4A000000L, "loadUboot legacy entry")
    check(res.aarch64, "loadUboot legacy aarch64")
    check(device.readMem(0x4A000000L, ubootData.size).contentEquals(ubootData), "legacy data uploaded to DRAM")
}

private fun testUbootFit() {
    val ubootData = Random(5).nextBytes(3000)
    val dtbData = ByteArray(512) { (it * 3 + 1).toByte() }
    val b = FdtBuilder()
    b.beginNode("")
    b.beginNode("images")
    b.beginNode("uboot")
    b.propStr("description", "U-Boot")
    b.prop("data", ubootData)
    b.propStr("type", "firmware")
    b.propStr("arch", "arm64")
    b.propStr("os", "u-boot")
    b.propStr("compression", "none")
    b.propCell("load", 0x4A000000L)
    b.propCell("entry", 0x4A000000L)
    b.endNode()
    b.beginNode("fdt")
    b.propStr("description", "DTB")
    b.prop("data", dtbData)
    b.propStr("type", "flat_dt")
    b.propStr("arch", "arm64")
    b.propStr("compression", "none")
    b.endNode()
    b.endNode() // images
    b.beginNode("configurations")
    b.propStr("default", "conf")
    b.beginNode("conf")
    b.propStr("description", "sun50i-a133-test")
    b.propStr("firmware", "uboot")
    b.propStr("fdt", "fdt")
    b.endNode()
    b.endNode() // configurations
    b.endNode() // root
    val fit = b.finish()
    val combined = buildSpl(0x800) + fit
    check(UbootImage.isFdt(combined, 0x8000), "FIT detected at 0x8000")

    val (root, totalSize) = UbootImage.parseFdt(combined, 0x8000)
    val parsed = UbootImage.parseFit(root, totalSize)
    check(parsed.images.size == 2, "FIT images count")
    check(parsed.configs.size == 1, "FIT configs count")
    check(parsed.defaultConfig == "conf", "FIT default config")

    val device = MockFelDevice()
    val session = Fel.Session(device) {}
    session.setSoc(Fel.SOCS[0x1855])
    val res = UbootImage.loadUboot(session, combined, "sun50i-a133-test") {}
    check(res.entry == 0x4A000000L, "loadUboot FIT entry")
    check(res.aarch64, "loadUboot FIT aarch64")
    check(device.readMem(0x4A000000L, ubootData.size).contentEquals(ubootData), "FIT firmware uploaded")
    check(
        device.readMem(0x4A000000L + ubootData.size, dtbData.size).contentEquals(dtbData),
        "FIT FDT appended after U-Boot",
    )
}

// ---------- GPT ----------

private fun testGpt() {
    val sector = 512
    val img = ByteArray(sector * 34)
    val hdrOff = sector
    "EFI PART".toByteArray(Charsets.US_ASCII).copyInto(img, hdrOff)
    putLe64(img, hdrOff + 72, 2)
    putLe32(img, hdrOff + 80, 128)
    putLe32(img, hdrOff + 84, 128)
    fun entry(idx: Int, name: String, first: Long, last: Long, fill: Int) {
        val off = sector * 2 + idx * 128
        for (i in 0 until 16) img[off + i] = (fill + i).toByte()
        putLe64(img, off + 32, first)
        putLe64(img, off + 40, last)
        for ((i, c) in name.withIndex()) {
            img[off + 56 + i * 2] = c.code.toByte()
            img[off + 56 + i * 2 + 1] = (c.code ushr 8).toByte()
        }
    }
    entry(0, "boot", 2048, 67583, 1)
    entry(1, "rootfs", 67584, 200000, 17)
    entry(2, "super", 200001, 400000, 33)

    val parts = Gpt.parse({ off, len -> img.copyOfRange(off.toInt(), off.toInt() + len) })
    check(parts.size == 3, "GPT partition count (got ${parts.size})")
    check(parts[0].name == "boot", "GPT boot name")
    check(parts[0].firstLba == 2048L && parts[0].lastLba == 67583L, "GPT boot LBAs")
    check(parts[0].sizeBytes == (67583L - 2048 + 1) * 512, "GPT boot size")
    check(parts[1].name == "rootfs", "GPT rootfs name")
    check(parts[2].name == "super", "GPT super name")
    check(parts[0].typeGuid == "04030201-0605-0807-0a09-0b0c0d0e0f10", "GPT type guid (got ${parts[0].typeGuid})")

    var threw = false
    try {
        Gpt.parse({ off, len -> ByteArray(len) })
    } catch (_: Gpt.GptException) { threw = true }
    check(threw, "GPT rejects zeroed image")
}

// ---------- FelScan ----------

private fun testFelScan() {
    fun dev(node: String, vid: Int, pid: Int) = FelScan.Dev(node, vid, pid, "prod", "mfr")

    // Device appears on the 3rd poll: found, stops, onFound once.
    run {
        var polls = 0
        var clock = 0L
        var foundCalls = 0
        var foundDevs: List<FelScan.Dev> = emptyList()
        val outcome = FelScan.poll(
            listFel = {
                polls++
                if (polls >= 3) listOf(dev("/dev/bus/usb/001/002", 0x1F3A, 0xEFE8)) else emptyList()
            },
            listAll = { emptyList() },
            timeoutMs = 10_000,
            pollMs = 700,
            nowMs = { clock },
            sleep = { clock += it },
            onFound = { foundCalls++; foundDevs = it },
        )
        check(outcome == FelScan.Outcome.FOUND, "scan: found on 3rd poll")
        check(polls == 3, "scan: stopped at found poll (polls=$polls)")
        check(foundCalls == 1 && foundDevs.size == 1, "scan: onFound once with 1 device")
    }

    // Timeout: no device ever, clock runs past the deadline.
    run {
        var clock = 0L
        var ticks = 0
        var lastRemaining = -1L
        val outcome = FelScan.poll(
            listFel = { emptyList() },
            listAll = { emptyList() },
            timeoutMs = 2_100,
            pollMs = 700,
            nowMs = { clock },
            sleep = { clock += it },
            onTick = { _, remaining -> ticks++; lastRemaining = remaining },
        )
        check(outcome == FelScan.Outcome.TIMEOUT, "scan: timeout outcome")
        check(clock >= 2_100, "scan: ran to deadline (clock=$clock)")
        check(ticks >= 3, "scan: ticked each poll (ticks=$ticks)")
        check(lastRemaining == 0L, "scan: remaining clamps to 0 at deadline")
    }

    // Cancellation mid-scan.
    run {
        var clock = 0L
        var polls = 0
        val outcome = FelScan.poll(
            listFel = { polls++; emptyList() },
            listAll = { emptyList() },
            timeoutMs = 60_000,
            pollMs = 700,
            nowMs = { clock },
            sleep = { clock += it },
            isCancelled = { polls >= 2 },
        )
        check(outcome == FelScan.Outcome.CANCELLED, "scan: cancelled outcome")
        check(polls == 2, "scan: stopped right after cancel (polls=$polls)")
    }

    // Change-only device logging: same list every poll logs once;
    // a new device logs when it appears; leave + return logs again.
    run {
        var clock = 0L
        var round = 0
        val seen = mutableListOf<String>()
        val a = dev("/dev/bus/usb/001/003", 0x18D1, 0x4EE7)
        val b = dev("/dev/bus/usb/001/004", 0x1F3A, 0x1010)
        val outcome = FelScan.poll(
            listFel = { emptyList() },
            listAll = {
                round++
                when (round) {
                    1 -> listOf(a)
                    2 -> listOf(a)          // same: no new log
                    3 -> listOf(a, b)       // b appears: log b
                    4 -> listOf(b)          // a leaves: no log
                    else -> listOf(a, b)    // a returns: log a again
                }
            },
            timeoutMs = 2_800,
            pollMs = 700,
            nowMs = { clock },
            sleep = { clock += it },
            onDeviceSeen = { seen += it.key },
        )
        check(outcome == FelScan.Outcome.TIMEOUT, "scan: change-log run ends on timeout")
        check(
            seen == listOf(a.key, b.key, a.key),
            "scan: change-only logging (seen=$seen)",
        )
    }

    // A lister that throws does not kill the loop.
    run {
        var clock = 0L
        var calls = 0
        val outcome = FelScan.poll(
            listFel = {
                calls++
                if (calls == 1) throw RuntimeException("usb gone")
                listOf(dev("/dev/bus/usb/002/002", 0x1F3A, 0xEFE8))
            },
            listAll = { throw RuntimeException("usb gone") },
            timeoutMs = 10_000,
            pollMs = 700,
            nowMs = { clock },
            sleep = { clock += it },
        )
        check(outcome == FelScan.Outcome.FOUND, "scan: survives lister exceptions")
    }
}

fun main(args: Array<String>) {
    val dir = File(args.getOrElse(0) { "test/testdata" })
    println("== RC6 ==")
    testRc6()
    println("== ImageWty fixtures ==")
    testFixtures(dir)
    println("== ImageWty synthetic ==")
    testSynthetic(dir)
    println("== FEL ==")
    testFel()
    println("== SPL upload ==")
    testSplUpload()
    println("== U-Boot legacy ==")
    testUbootLegacy()
    println("== U-Boot FIT ==")
    testUbootFit()
    println("== GPT ==")
    testGpt()
    println("== FelScan ==")
    testFelScan()
    if (failures == 0) {
        println("ALL TESTS PASSED")
    } else {
        println("$failures TEST(S) FAILED")
        kotlin.system.exitProcess(1)
    }
}
