// Gpt.kt — GUID Partition Table parser (UEFI spec) over a byte
// reader callback. Pure Kotlin, JVM-testable. Used to list the
// partitions on the UMS-exported eMMC after the FEL U-Boot boot.
package com.cronch.sunflasher

object Gpt {

    class GptException(message: String) : Exception(message)

    data class Partition(
        val index: Int,
        val name: String,
        val typeGuid: String,
        val firstLba: Long,
        val lastLba: Long,
        val attrs: Long,
        val sizeBytes: Long,
    )

    /** [read] returns exactly [len] bytes at byte offset [off]. */
    fun parse(
        read: (off: Long, len: Int) -> ByteArray,
        sectorSize: Int = 512,
    ): List<Partition> {
        val header = read(sectorSize.toLong(), 92)
        val sig = String(header, 0, 8, Charsets.US_ASCII)
        if (sig != "EFI PART") {
            throw GptException("GPT: header signature '$sig' is not 'EFI PART' (LBA1)")
        }
        val entryLba = le64(header, 72)
        val numEntries = le32(header, 80).toInt()
        val entrySize = le32(header, 84).toInt()
        if (numEntries <= 0 || numEntries > 1024) throw GptException("GPT: bad entry count $numEntries")
        if (entrySize < 128 || entrySize > 1024) throw GptException("GPT: bad entry size $entrySize")

        val tableBytes = read(entryLba * sectorSize, numEntries * entrySize)
        val out = ArrayList<Partition>()
        for (i in 0 until numEntries) {
            val off = i * entrySize
            if (isAllZero(tableBytes, off, 16)) continue // unused entry
            val typeGuid = guidString(tableBytes, off)
            val firstLba = le64(tableBytes, off + 32)
            val lastLba = le64(tableBytes, off + 40)
            val attrs = le64(tableBytes, off + 48)
            val name = utf16Le(tableBytes, off + 56, 72)
            if (lastLba < firstLba) continue
            out.add(
                Partition(
                    index = i,
                    name = name,
                    typeGuid = typeGuid,
                    firstLba = firstLba,
                    lastLba = lastLba,
                    attrs = attrs,
                    sizeBytes = (lastLba - firstLba + 1) * sectorSize,
                )
            )
        }
        if (out.isEmpty()) throw GptException("GPT: no partitions found")
        return out
    }

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun le64(b: ByteArray, off: Int): Long =
        le32(b, off) or (le32(b, off + 4) shl 32)

    private fun isAllZero(b: ByteArray, off: Int, len: Int): Boolean {
        for (i in 0 until len) if (b[off + i] != 0.toByte()) return false
        return true
    }

    /** GUID as stored: first three fields little-endian. */
    fun guidString(b: ByteArray, off: Int): String {
        fun h(v: Long, w: Int): String = "%0${w}x".format(v)
        return "${h(le32(b, off), 8)}-${h(le32(b, off + 4) and 0xFFFF, 4)}-" +
            "${h(le32(b, off + 6) and 0xFFFF, 4)}-" +
            "${h((b[off + 8].toLong() and 0xFF) or ((b[off + 9].toLong() and 0xFF) shl 8), 4)}-" +
            (10 until 16).joinToString("") { "%02x".format(b[off + it]) }
    }

    private fun utf16Le(b: ByteArray, off: Int, len: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < len) {
            val ch = (b[off + i].toInt() and 0xFF) or ((b[off + i + 1].toInt() and 0xFF) shl 8)
            if (ch == 0) break
            sb.append(ch.toChar())
            i += 2
        }
        return sb.toString()
    }
}
