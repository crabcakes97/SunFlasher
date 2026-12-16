// UbootImage.kt — U-Boot image formats for the FEL upload flow,
// implemented from upstream sunxi-tools fel.c / fit_image.c and the
// U-Boot mkimage/FIT formats (clean-room from the wire formats).
//
// A u-boot-sunxi-with-spl.bin is: [SPL | padding | U-Boot image],
// where the U-Boot image is either a legacy mkimage (64-byte
// big-endian header, IH_MAGIC 0x27051956) or a FIT (a flattened
// device tree). sunxi-fel's `uboot` flow: upload+run SPL, then
// upload U-Boot at its load address and reset64 into it.
//
// Pure Kotlin (no Android APIs) so the JVM tests cover it.
package com.cronch.sunflasher

import java.util.zip.CRC32

object UbootImage {

    /** U-Boot proper starts at >= 32 KiB into the combined file. */
    const val SPL_MIN_OFFSET = 0x8000

    const val IH_MAGIC = 0x27051956L
    const val IH_ARCH_ARM = 2
    const val IH_TYPE_FIRMWARE = 5
    const val IH_TYPE_FLATDT = 8
    const val IH_COMP_NONE = 0

    const val FDT_MAGIC = 0xd00dfeedL

    /** DRAM addresses from upstream fel.c (fixed per sunxi FEL). */
    const val UENV_ADDR = 0x43100000L
    const val FIT_LOAD_ADDR = 0x44000000L
    const val SCRIPT_ADDR = 0x43100000L

    class UbootException(message: String) : Exception(message)

    // ---------- big-endian helpers ----------

    fun be32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun crc32(b: ByteArray, off: Int, len: Int): Long {
        val c = CRC32()
        c.update(b, off, len)
        return c.value
    }

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    // ---------- SPL ----------

    data class SplInfo(val splLen: Long, val dtName: String?)

    /** Parse the eGON SPL header + the sunxi "SPL" extension
     *  (dt_name pointer at +0x20 for version >= 2). */
    fun parseSpl(buf: ByteArray): SplInfo {
        if (buf.size < 32) throw UbootException("SPL: file too small")
        val magic = String(buf, 4, 8, Charsets.US_ASCII)
        if (magic != "eGON.BT0") throw UbootException("SPL: eGON header not found")
        val splLen = le32(buf, 16)
        if (splLen > buf.size || splLen % 4L != 0L) {
            throw UbootException("SPL: bad length in eGON header")
        }
        var dtName: String? = null
        if (buf.size >= 0x24 && String(buf, 0x14, 3, Charsets.US_ASCII) == "SPL" &&
            (buf[0x17].toInt() and 0xFF) >= 2
        ) {
            val off = le32(buf, 0x20).toInt()
            if (off > 0 && off < buf.size) {
                var end = off
                while (end < buf.size && buf[end] != 0.toByte()) end++
                dtName = String(buf, off, end - off, Charsets.US_ASCII)
            }
        }
        return SplInfo(splLen, dtName)
    }

    // ---------- legacy mkimage ----------

    data class LegacyImage(
        val dataSize: Long,
        val loadAddr: Long,
        val entry: Long,
        val type: Int,
        val comp: Int,
        val name: String,
    )

    /** Parse + CRC-verify a legacy mkimage header at [off]. */
    fun parseLegacy(buf: ByteArray, off: Int): LegacyImage {
        if (off + 64 > buf.size) throw UbootException("legacy image: header out of bounds")
        if (be32(buf, off) != IH_MAGIC) throw UbootException("legacy image: bad magic")
        // Header CRC is over the 64-byte header with the crc field
        // zeroed.
        val hdr = buf.copyOfRange(off, off + 64)
        val hdrCrc = be32(buf, off + 4)
        hdr[4] = 0; hdr[5] = 0; hdr[6] = 0; hdr[7] = 0
        if (crc32(hdr, 0, 64) != hdrCrc) throw UbootException("legacy image: header CRC mismatch")
        val dataSize = be32(buf, off + 12)
        val dataCrc = be32(buf, off + 24)
        if (off + 64 + dataSize > buf.size) throw UbootException("legacy image: data out of bounds")
        if (crc32(buf, off + 64, dataSize.toInt()) != dataCrc) {
            throw UbootException("legacy image: data CRC mismatch")
        }
        val arch = buf[off + 29].toInt() and 0xFF
        if (arch != IH_ARCH_ARM) throw UbootException("legacy image: arch $arch is not ARM")
        val nameEnd = run {
            var e = off + 32
            while (e < off + 64 && buf[e] != 0.toByte()) e++
            e
        }
        return LegacyImage(
            dataSize = dataSize,
            loadAddr = be32(buf, off + 16),
            entry = be32(buf, off + 20),
            type = buf[off + 30].toInt() and 0xFF,
            comp = buf[off + 31].toInt() and 0xFF,
            name = String(buf, off + 32, nameEnd - (off + 32), Charsets.US_ASCII),
        )
    }

    fun isLegacy(buf: ByteArray, off: Int): Boolean =
        off + 4 <= buf.size && be32(buf, off) == IH_MAGIC

    fun isFdt(buf: ByteArray, off: Int): Boolean =
        off + 4 <= buf.size && be32(buf, off) == FDT_MAGIC

    // ---------- minimal FDT parser ----------

    class FdtNode(val name: String) {
        val props = LinkedHashMap<String, ByteArray>()
        val children = LinkedHashMap<String, FdtNode>()
    }

    fun parseFdt(buf: ByteArray, off: Int): Pair<FdtNode, Int> {
        if (!isFdt(buf, off)) throw UbootException("FDT: bad magic")
        val totalSize = be32(buf, off + 4).toInt()
        val offStruct = be32(buf, off + 8).toInt()
        val offStrings = be32(buf, off + 12).toInt()
        val sizeStruct = be32(buf, off + 36).toInt()
        val sizeStrings = be32(buf, off + 32).toInt()
        if (totalSize <= 0 || off + totalSize > buf.size) throw UbootException("FDT: total size out of bounds")

        fun strAt(nameOff: Int): String {
            val start = off + offStrings + nameOff
            if (start < off || start >= off + offStrings + sizeStrings) {
                throw UbootException("FDT: string offset out of bounds")
            }
            var end = start
            while (end < off + offStrings + sizeStrings && buf[end] != 0.toByte()) end++
            return String(buf, start, end - start, Charsets.UTF_8)
        }

        val end = off + offStruct + sizeStruct
        var pos = off + offStruct
        val stack = ArrayDeque<FdtNode>()
        var root: FdtNode? = null
        while (pos + 4 <= end) {
            val token = be32(buf, pos).toInt()
            pos += 4
            when (token) {
                1 -> { // BEGIN_NODE
                    var e = pos
                    while (e < end && buf[e] != 0.toByte()) e++
                    val name = String(buf, pos, e - pos, Charsets.UTF_8)
                    pos = align4(e + 1)
                    val node = FdtNode(name)
                    if (stack.isEmpty()) {
                        root = node
                    } else {
                        stack.last().children[name] = node
                    }
                    stack.addLast(node)
                }
                2 -> { // END_NODE
                    if (stack.isEmpty()) throw UbootException("FDT: END_NODE without BEGIN_NODE")
                    stack.removeLast()
                }
                3 -> { // PROP
                    if (stack.isEmpty()) throw UbootException("FDT: PROP outside node")
                    val len = be32(buf, pos).toInt()
                    val nameOff = be32(buf, pos + 4).toInt()
                    pos += 8
                    if (len < 0 || pos + len > end) throw UbootException("FDT: prop out of bounds")
                    stack.last().props[strAt(nameOff)] = buf.copyOfRange(pos, pos + len)
                    pos = align4(pos + len)
                }
                4 -> { } // NOP
                9 -> break // END
                else -> throw UbootException("FDT: unknown token $token")
            }
        }
        val r = root ?: throw UbootException("FDT: no root node")
        return r to totalSize
    }

    private fun align4(v: Int): Int = (v + 3) and 3.inv()

    private fun propString(node: FdtNode, name: String): String? {
        val p = node.props[name] ?: return null
        var e = 0
        while (e < p.size && p[e] != 0.toByte()) e++
        return String(p, 0, e, Charsets.UTF_8)
    }

    private fun propStringList(node: FdtNode, name: String): List<String> {
        val p = node.props[name] ?: return emptyList()
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < p.size) {
            if (p[i] == 0.toByte()) {
                out.add(String(p, start, i - start, Charsets.UTF_8))
                start = i + 1
            }
            i++
        }
        return out
    }

    private fun propCell(node: FdtNode, name: String): Long? {
        val p = node.props[name] ?: return null
        if (p.size < 4) return null
        return be32(p, 0)
    }

    // ---------- FIT ----------

    data class FitImage(
        val name: String,
        val description: String?,
        val data: ByteArray?,
        val dataOffset: Long?,
        val dataSize: Long?,
        val load: Long?,
        val entry: Long?,
        val os: String?,
        val arch: String?,
        val compression: String?,
    )

    data class FitConfig(
        val name: String,
        val description: String?,
        val firmware: String?,
        val loadables: List<String>,
        val fdt: String?,
    )

    data class Fit(
        val images: Map<String, FitImage>,
        val configs: Map<String, FitConfig>,
        val defaultConfig: String?,
        val totalSize: Int,
    )

    fun parseFit(root: FdtNode, totalSize: Int): Fit {
        val imagesNode = root.children["images"]
            ?: throw UbootException("FIT: no /images node")
        val images = LinkedHashMap<String, FitImage>()
        for ((name, n) in imagesNode.children) {
            images[name] = FitImage(
                name = name,
                description = propString(n, "description"),
                data = n.props["data"],
                dataOffset = propCell(n, "data-offset"),
                dataSize = propCell(n, "data-size"),
                load = propCell(n, "load"),
                entry = propCell(n, "entry"),
                os = propString(n, "os"),
                arch = propString(n, "arch"),
                compression = propString(n, "compression"),
            )
        }
        val configsNode = root.children["configurations"]
            ?: throw UbootException("FIT: no /configurations node")
        val configs = LinkedHashMap<String, FitConfig>()
        for ((name, n) in configsNode.children) {
            configs[name] = FitConfig(
                name = name,
                description = propString(n, "description"),
                firmware = propString(n, "firmware"),
                loadables = propStringList(n, "loadables"),
                fdt = propString(n, "fdt"),
            )
        }
        return Fit(images, configs, propString(configsNode, "default"), totalSize)
    }

    /** Resolve an image's payload bytes: embedded `data`, or
     *  external data at align4(totalsize) + data-offset. */
    fun fitImageData(fit: Fit, buf: ByteArray, fitOff: Int, img: FitImage): ByteArray {
        img.data?.let { return it }
        val off = img.dataOffset ?: throw UbootException("FIT image '${img.name}': no data or data-offset")
        val size = img.dataSize ?: throw UbootException("FIT image '${img.name}': no data-size")
        val start = fitOff + align4(fit.totalSize) + off.toInt()
        if (start < 0 || start + size > buf.size) {
            throw UbootException("FIT image '${img.name}': external data out of bounds")
        }
        return buf.copyOfRange(start, start + size.toInt())
    }

    data class LoadResult(val entry: Long, val aarch64: Boolean)

    /**
     * sunxi-fel's load_fit_images: upload firmware, loadables and
     * the FDT (appended right after the U-Boot image) and return
     * the entry point. Configuration selection mirrors upstream:
     * dt_name match on description, else "default", else first.
     */
    fun loadFit(
        session: Fel.Session,
        buf: ByteArray,
        fitOff: Int,
        dtName: String?,
        onLog: (String) -> Unit,
    ): LoadResult {
        val (root, totalSize) = parseFdt(buf, fitOff)
        val fit = parseFit(root, totalSize)
        if (fit.images.isEmpty()) throw UbootException("FIT: no images")
        if (fit.configs.isEmpty()) throw UbootException("FIT: no configurations")

        var config: FitConfig? = null
        if (dtName != null) {
            for (c in fit.configs.values) {
                if (c.description == dtName) { config = c; break }
            }
        }
        if (config == null) {
            val def = fit.defaultConfig
            config = if (def != null) fit.configs[def] else fit.configs.values.first()
        }
        val cfg = config ?: throw UbootException("FIT: no usable configuration")
        onLog("FIT: using configuration '${cfg.name}'")

        var entry: Long? = null
        var entryArch: String? = null
        var dtbAddr = 0L

        fun upload(img: FitImage): Long {
            val load = img.load ?: throw UbootException("FIT image '${img.name}': no load address")
            if (img.compression != null && img.compression != "none") {
                throw UbootException("FIT image '${img.name}': compression '${img.compression}' not supported")
            }
            val data = fitImageData(fit, buf, fitOff, img)
            onLog("FIT: uploading '${img.name}' (${data.size} bytes) to 0x${load.toString(16)}")
            session.write(load, data)
            if (img.entry != null) {
                entry = img.entry
                entryArch = img.arch
            }
            return load + data.size
        }

        // 1. firmware (U-Boot proper); 2. loadables (e.g. BL31);
        // 3. FDT appended right after U-Boot.
        val fwName = cfg.firmware ?: throw UbootException("FIT: configuration has no firmware")
        val fw = fit.images[fwName] ?: throw UbootException("FIT: firmware image '$fwName' missing")
        dtbAddr = upload(fw)
        for (ln in cfg.loadables) {
            val img = fit.images[ln] ?: throw UbootException("FIT: loadable '$ln' missing")
            upload(img)
        }
        val fdtName = cfg.fdt
        if (fdtName != null) {
            val fdtImg = fit.images[fdtName]
                ?: throw UbootException("FIT: fdt image '$fdtName' missing")
            if (fdtImg.compression != null && fdtImg.compression != "none") {
                throw UbootException("FIT: fdt compression '${fdtImg.compression}' not supported")
            }
            val data = fitImageData(fit, buf, fitOff, fdtImg)
            onLog("FIT: uploading FDT '${fdtImg.name}' (${data.size} bytes) to 0x${dtbAddr.toString(16)}")
            session.write(dtbAddr, data)
        }
        val e = entry ?: throw UbootException("FIT: no entry point in any uploaded image")
        return LoadResult(e, entryArch == "arm64")
    }

    /**
     * sunxi-fel's aw_fel_write_uboot_image: upload the U-Boot part
     * of a u-boot-sunxi-with-spl.bin (already past the SPL). The
     * U-Boot image is legacy mkimage or a FIT, searched from
     * SPL_MIN_OFFSET. Returns entry + aarch64 flag.
     */
    fun loadUboot(
        session: Fel.Session,
        buf: ByteArray,
        dtName: String?,
        onLog: (String) -> Unit,
    ): LoadResult {
        if (buf.size < SPL_MIN_OFFSET + 64) {
            throw UbootException("U-Boot: file too small for SPL + U-Boot layout")
        }
        val off = SPL_MIN_OFFSET
        if (isLegacy(buf, off)) {
            val img = parseLegacy(buf, off)
            if (img.type != IH_TYPE_FIRMWARE) {
                throw UbootException("U-Boot: legacy image type ${img.type} is not firmware")
            }
            if (img.comp != IH_COMP_NONE) {
                throw UbootException("U-Boot: compressed legacy images not supported")
            }
            onLog("U-Boot: legacy image '${img.name}' load=0x${img.loadAddr.toString(16)} entry=0x${img.entry.toString(16)} size=${img.dataSize}")
            session.write(img.loadAddr, buf, off + 64, img.dataSize.toInt())
            // Some legacy images append a DTB right after the data.
            val dtbOff = off + 64 + img.dataSize.toInt()
            if (isFdt(buf, dtbOff)) {
                val (_, dtbSize) = parseFdt(buf, dtbOff)
                onLog("U-Boot: appended DTB ($dtbSize bytes) -> 0x${(img.loadAddr + img.dataSize).toString(16)}")
                session.write(img.loadAddr + img.dataSize, buf, dtbOff, dtbSize)
            } else if (isLegacy(buf, dtbOff)) {
                val dtb = parseLegacy(buf, dtbOff)
                if (dtb.type == IH_TYPE_FLATDT) {
                    onLog("U-Boot: appended DTB image '${dtb.name}' -> 0x${(img.loadAddr + img.dataSize).toString(16)}")
                    session.write(img.loadAddr + img.dataSize, buf, dtbOff + 64, dtb.dataSize.toInt())
                }
            }
            return LoadResult(img.entry, true)
        }
        if (isFdt(buf, off)) {
            onLog("U-Boot: FIT image at offset 0x${off.toString(16)}")
            return loadFit(session, buf, off, dtName, onLog)
        }
        throw UbootException(
            "U-Boot: no legacy mkimage or FIT found at offset 0x${off.toString(16)} — " +
                "is this a u-boot-sunxi-with-spl.bin?"
        )
    }
}
