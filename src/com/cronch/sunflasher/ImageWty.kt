// ImageWty.kt — parser + extractor for Allwinner LiveSuit /
// PhoenixSuit firmware packages (the ".img" files PhoenixSuit
// flashes). Format facts (from the open-source awimage and
// imagewty-tool implementations):
//
//   [global header 1024 bytes][file header x N, 1024 bytes each]
//   [file data ...]
//
// Global header: magic "IMAGEWTY", then u32 LE fields. Two layouts:
//   v1 (header_version 0x100): num_files at offset 56.
//   v3 (header_version 0x300 / 0x400 / 0x403): file_header_length at
//      offset 32, num_files at offset 60.
// File headers start at offset 1024, each file_header_length bytes.
//   v3 file header: filename_length @0, header_size @4,
//      maintype[8] @8, subtype[16] @16, unknown0 @32,
//      filename[256] @36, stored_length @292, pad1 @296,
//      original_length @300, pad2 @304, offset @308.
//   v1 file header: filename_length @0, header_size @4,
//      maintype[8] @8, subtype[16] @16, unknown @32,
//      stored_length @36, original_length @40, offset @44,
//      unknown @48, filename[256] @52.
// File data sits at the absolute `offset`; extraction copies
// original_length bytes (stored_length is the padded slot size).
//
// Old LiveSuit-era images are RC6-encrypted: if the magic is not
// readable, the first 1024 bytes decrypt with a fixed key ending in
// 'i', the file headers with a key ending in 'm', and each file's
// stored bytes with a key ending in 'g' (32-byte keys, the rest of
// the key bytes are 0x00 / 0x01 / 0x02). PhoenixSuit-era images
// (A31+, incl. A133) are plaintext. A second Twofish layer exists on
// some encrypted non-.fex files in the oldest images; it is NOT
// implemented here (the reference awimage ships it disabled too).
package com.cronch.sunflasher

import java.io.File
import java.io.RandomAccessFile

object ImageWty {

    const val MAGIC = "IMAGEWTY"
    private const val GLOBAL_HEADER_SIZE = 1024
    private const val DEFAULT_FILE_HEADER_LEN = 1024

    data class Entry(
        val index: Int,
        val filename: String,
        val maintype: String,
        val subtype: String,
        val storedLength: Long,
        val originalLength: Long,
        val offset: Long,
    )

    data class Image(
        val headerVersion: Int,
        val headerSize: Long,
        val baseRam: Long,
        val formatVersion: Long,
        val totalImageSize: Long,
        val fileHeaderLength: Int,
        val usbProductId: Long,
        val usbVendorId: Long,
        val hardwareId: Long,
        val firmwareId: Long,
        val encrypted: Boolean,
        val entries: List<Entry>,
    )

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun cstr(b: ByteArray, off: Int, len: Int): String {
        var end = off
        val limit = minOf(off + len, b.size)
        while (end < limit && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.US_ASCII).trim()
    }

    private fun rc6Key(fill: Int, last: Char): ByteArray {
        val key = ByteArray(32) { fill.toByte() }
        key[31] = last.code.toByte()
        return key
    }

    /** True when the file starts with the IMAGEWTY magic (plain or
     *  after RC6-decrypting the first block region). */
    fun looksLikeImageWty(file: File): Boolean {
        if (!file.exists() || file.length() < GLOBAL_HEADER_SIZE) return false
        val head = ByteArray(1024)
        RandomAccessFile(file, "r").use { it.readFully(head) }
        if (String(head, 0, 8, Charsets.US_ASCII) == MAGIC) return true
        val copy = head.copyOf()
        Rc6.decryptInPlace(rc6Key(0x00, 'i'), copy, 0, 1024)
        return String(copy, 0, 8, Charsets.US_ASCII) == MAGIC
    }

    /** True when the file is an Android sparse image (0xed26ff3a). */
    fun looksLikeSparse(file: File): Boolean {
        if (!file.exists() || file.length() < 4) return false
        val head = ByteArray(4)
        RandomAccessFile(file, "r").use { it.readFully(head) }
        return head[0] == 0x3a.toByte() && head[1] == 0xff.toByte() &&
            head[2] == 0x26.toByte() && head[3] == 0xed.toByte()
    }

    /**
     * Parse [file]. Returns the image, or throws IllegalArgumentException
     * with a plain-words reason. Every step is logged through [onLog].
     * For encrypted images the header regions are decrypted in memory
     * only — the file on disk is never modified; extraction decrypts
     * file contents on the fly.
     */
    fun parse(file: File, onLog: (String) -> Unit): Image {
        val size = file.length()
        require(size >= GLOBAL_HEADER_SIZE) { "file too small ($size bytes) — not an IMAGEWTY package" }
        val raf = RandomAccessFile(file, "r")
        try {
            val global = ByteArray(GLOBAL_HEADER_SIZE)
            raf.readFully(global)
            var encrypted = false
            if (String(global, 0, 8, Charsets.US_ASCII) != MAGIC) {
                Rc6.decryptInPlace(rc6Key(0x00, 'i'), global, 0, GLOBAL_HEADER_SIZE)
                require(String(global, 0, 8, Charsets.US_ASCII) == MAGIC) {
                    "no IMAGEWTY magic (plain or RC6-decrypted) — not a LiveSuit/PhoenixSuit package"
                }
                encrypted = true
                onLog("IMAGEWTY: RC6-encrypted image (LiveSuit-era), decrypting headers in memory")
            }
            val headerVersion = u32le(global, 8).toInt()
            val headerSize = u32le(global, 12)
            val baseRam = u32le(global, 16)
            val formatVersion = u32le(global, 20)
            val totalImageSize = u32le(global, 24)
            val isV1 = headerVersion == 0x100
            val fileHeaderLength: Int
            val usbProductId: Long
            val usbVendorId: Long
            val hardwareId: Long
            val firmwareId: Long
            val numFiles: Int
            if (isV1) {
                fileHeaderLength = DEFAULT_FILE_HEADER_LEN
                usbProductId = u32le(global, 32)
                usbVendorId = u32le(global, 36)
                hardwareId = u32le(global, 40)
                firmwareId = u32le(global, 44)
                numFiles = u32le(global, 56).toInt()
            } else {
                val fhl = u32le(global, 32).toInt()
                fileHeaderLength = if (fhl in 312..65536) fhl else DEFAULT_FILE_HEADER_LEN
                usbProductId = u32le(global, 36)
                usbVendorId = u32le(global, 40)
                hardwareId = u32le(global, 44)
                firmwareId = u32le(global, 48)
                numFiles = u32le(global, 60).toInt()
            }
            onLog(
                "IMAGEWTY: header_version=0x${headerVersion.toString(16)} files=$numFiles " +
                    "file_header_len=$fileHeaderLength image_size=$totalImageSize " +
                    "usb=${usbVendorId.toString(16)}:${usbProductId.toString(16)} " +
                    "hw=0x${hardwareId.toString(16)} fw=0x${firmwareId.toString(16)} encrypted=$encrypted"
            )
            require(numFiles in 1..10000) { "file count $numFiles is not sane — header is corrupt or a newer format" }
            val tableBytes = numFiles.toLong() * fileHeaderLength
            require(GLOBAL_HEADER_SIZE + tableBytes <= size) {
                "file header table ($tableBytes bytes) runs past the end of the file ($size bytes)"
            }
            val table = ByteArray(tableBytes.toInt())
            raf.seek(GLOBAL_HEADER_SIZE.toLong())
            raf.readFully(table)
            if (encrypted) {
                Rc6.decryptInPlace(rc6Key(0x01, 'm'), table, 0, table.size)
            }
            val entries = ArrayList<Entry>(numFiles)
            for (i in 0 until numFiles) {
                val base = i * fileHeaderLength
                val maintype = cstr(table, base + 8, 8)
                val subtype = cstr(table, base + 16, 16)
                val filename: String
                val stored: Long
                val original: Long
                val offset: Long
                if (isV1) {
                    stored = u32le(table, base + 36)
                    original = u32le(table, base + 40)
                    offset = u32le(table, base + 44)
                    filename = cstr(table, base + 52, 256)
                } else {
                    filename = cstr(table, base + 36, 256)
                    stored = u32le(table, base + 292)
                    original = u32le(table, base + 300)
                    offset = u32le(table, base + 308)
                }
                entries += Entry(i, filename, maintype, subtype, stored, original, offset)
                onLog("  [$i] $filename  type=$maintype/$subtype  size=$original stored=$stored @0x${offset.toString(16)}")
            }
            return Image(
                headerVersion = headerVersion,
                headerSize = headerSize,
                baseRam = baseRam,
                formatVersion = formatVersion,
                totalImageSize = totalImageSize,
                fileHeaderLength = fileHeaderLength,
                usbProductId = usbProductId,
                usbVendorId = usbVendorId,
                hardwareId = hardwareId,
                firmwareId = firmwareId,
                encrypted = encrypted,
                entries = entries,
            )
        } finally {
            raf.close()
        }
    }

    /**
     * Extract [entry] from [imageFile] into [outFile] (original_length
     * bytes; RC6-decrypted on the fly for encrypted images). Returns
     * the number of bytes written. Throws on a bad range.
     */
    fun extract(imageFile: File, image: Image, entry: Entry, outFile: File, onLog: (String) -> Unit): Long {
        val size = imageFile.length()
        require(entry.offset >= 0 && entry.offset + entry.storedLength <= size) {
            "${entry.filename}: data range 0x${entry.offset.toString(16)}+${entry.storedLength} " +
                "runs past the end of the image ($size bytes)"
        }
        require(entry.originalLength <= entry.storedLength) {
            "${entry.filename}: original_length ${entry.originalLength} > stored_length ${entry.storedLength}"
        }
        outFile.parentFile?.mkdirs()
        RandomAccessFile(imageFile, "r").use { raf ->
            raf.seek(entry.offset)
            outFile.outputStream().use { out ->
                if (!image.encrypted) {
                    copyExact(raf, out, entry.originalLength)
                } else {
                    // Decrypt the whole stored slot, then write the
                    // original-length prefix (decryption is blockwise,
                    // so a partial last block still decrypts right).
                    val stored = entry.storedLength
                    require(stored <= 512L * 1024 * 1024) {
                        "${entry.filename}: stored slot $stored too large to decrypt in memory"
                    }
                    val buf = ByteArray(stored.toInt())
                    raf.readFully(buf)
                    Rc6.decryptInPlace(rc6Key(0x02, 'g'), buf, 0, buf.size)
                    out.write(buf, 0, entry.originalLength.toInt())
                }
            }
        }
        onLog("extracted ${entry.filename} -> ${outFile.absolutePath} (${outFile.length()} bytes)")
        return outFile.length()
    }

    private fun copyExact(raf: RandomAccessFile, out: java.io.OutputStream, length: Long) {
        val buf = ByteArray(65536)
        var remaining = length
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = raf.read(buf, 0, want)
            require(n > 0) { "short read: wanted $length bytes, got ${length - remaining}" }
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    /** Safe flat file name for an entry (no paths, no surprises). */
    fun safeName(entry: Entry): String {
        var name = entry.filename.substringAfterLast('/').substringAfterLast('\\')
        name = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (name.isBlank() || name == "." || name == "..") name = "entry_${entry.index}.bin"
        return name
    }
}
