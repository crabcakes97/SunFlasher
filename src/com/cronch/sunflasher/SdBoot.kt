// SdBoot.kt — write an Allwinner sdboot image to a removable SD
// card from the phone (1.2.0).
//
// An sdboot image is a whole-card image: boot0 already sits at
// its 8 KB offset inside the file, so the write is raw from
// offset 0 of the card. That makes this the one destructive
// write in SunFlasher, so the guards are hard, no overrides:
//
//  - Only removable whole disks are ever offered: the external
//    SD slot (mmcblk1+) and USB OTG card readers (sdX), and
//    only when sysfs says removable=1 and size > 0.
//  - The internal storage disk is hard-excluded three ways:
//    mmcblk0 by name, whatever disk backs /data (resolved
//    through dm slaves), and anything non-removable.
//  - Mounted partitions on the target are unmounted first; if
//    an unmount fails, the write stops before touching the card.
//  - After writing + fsync, the written region is read back
//    and SHA-256 compared against the image. Mismatch is
//    reported plainly, never hidden.
//
// Everything runs through `su -c` (Fastboot.runSu), same root
// path as the rest of the app.
package com.cronch.sunflasher

import android.content.Context
import java.io.File

object SdBoot {

    data class Card(
        val name: String,       // e.g. "mmcblk1" or "sda"
        val path: String,       // /dev/block/mmcblk1
        val sizeBytes: Long,
        val model: String,
        val kind: String,       // "SD slot" / "USB reader"
    )

    data class Scan(
        val cards: List<Card>,
        val excluded: List<String>,   // "name — reason", for the log
        val internalDisk: String?,    // disk backing /data, if found
    )

    private val WHOLE_DISK = Regex("^(mmcblk\\d+|sd[a-z]+)$")

    /**
     * Whole-disk name for a partition device path, or null when
     * it does not look like one (by-name paths, /dev/root, dm).
     * mmcblk0p12 -> mmcblk0, sda1 -> sda, mmcblk1 -> mmcblk1.
     */
    fun wholeDisk(devPath: String): String? {
        val base = devPath.substringAfterLast('/')
        Regex("^(mmcblk\\d+)p\\d+$").matchEntire(base)?.let { return it.groupValues[1] }
        Regex("^(sd[a-z]+)\\d+$").matchEntire(base)?.let { return it.groupValues[1] }
        if (WHOLE_DISK.matches(base)) return base
        return null
    }

    /**
     * Find writable target cards. One root script dumps sysfs +
     * mounts; all judging happens here so the rules are testable
     * and logged.
     */
    fun scan(onLog: (String) -> Unit): Scan {
        val script = """
            for d in /sys/block/*; do
              n=${'$'}{d##*/}
              case "${'$'}n" in mmcblk[0-9]*|sd[a-z]*) ;; *) continue;; esac
              case "${'$'}n" in *boot*|*rpmb*) continue;; esac
              echo "DEV ${'$'}n ${'$'}(cat ${'$'}d/removable 2>/dev/null) ${'$'}(cat ${'$'}d/size 2>/dev/null) ${'$'}(readlink -f ${'$'}d)"
              m=${'$'}(cat ${'$'}d/device/model 2>/dev/null)
              if [ -z "${'$'}m" ]; then m=${'$'}(cat ${'$'}d/device/name 2>/dev/null); fi
              echo "MODEL ${'$'}n ${'$'}m"
            done
            for d in /sys/block/dm-*; do
              [ -d "${'$'}d/slaves" ] || continue
              echo "SLAVES ${'$'}{d##*/} ${'$'}(ls ${'$'}d/slaves 2>/dev/null)"
            done
            echo "MOUNTS"
            cat /proc/mounts
        """.trimIndent()
        val r = Fastboot.runSu(script, {})
        if (!r.ok && r.output.isBlank()) {
            onLog("card scan: no root or sysfs unreadable (exit ${r.exitCode})")
            return Scan(emptyList(), emptyList(), null)
        }
        return parseScan(r.output, onLog)
    }

    /** Parse the scan dump. Split out so it can be unit-checked. */
    fun parseScan(dump: String, onLog: (String) -> Unit): Scan {
        data class Raw(val name: String, val removable: Boolean, val sizeBytes: Long, val sysPath: String)
        val raw = ArrayList<Raw>()
        val models = HashMap<String, String>()
        val slaves = HashMap<String, List<String>>()
        val mounts = ArrayList<Pair<String, String>>() // source -> mountpoint
        var inMounts = false
        for (line in dump.lines()) {
            val t = line.trim()
            if (t == "MOUNTS") { inMounts = true; continue }
            if (inMounts) {
                val parts = t.split(" ")
                if (parts.size >= 2) mounts += parts[0] to parts[1]
                continue
            }
            when {
                t.startsWith("DEV ") -> {
                    val p = t.split(" ", limit = 5)
                    if (p.size >= 4) {
                        val sectors = p[3].toLongOrNull() ?: 0L
                        raw += Raw(p[1], p[2] == "1", sectors * 512, if (p.size > 4) p[4] else "")
                    }
                }
                t.startsWith("MODEL ") -> {
                    val p = t.split(" ", limit = 3)
                    if (p.size >= 2) models[p[1]] = if (p.size > 2) p[2].trim() else ""
                }
                t.startsWith("SLAVES ") -> {
                    val p = t.split(" ").filter { it.isNotEmpty() }
                    if (p.size >= 2) slaves[p[1]] = p.drop(2)
                }
            }
        }

        // Which disk is internal? Whatever backs /data (and / if
        // it is a block device), resolved through dm slaves.
        fun resolveDisk(source: String): String? {
            wholeDisk(source)?.let { return it }
            val base = source.substringAfterLast('/')
            if (base.startsWith("dm-")) {
                for (slave in slaves[base].orEmpty()) {
                    wholeDisk(slave)?.let { return it }
                    // Slave can itself be a partition name.
                    Regex("^(mmcblk\\d+)p\\d+$").matchEntire(slave)?.let { return it.groupValues[1] }
                    Regex("^(sd[a-z]+)\\d+$").matchEntire(slave)?.let { return it.groupValues[1] }
                }
            }
            return null
        }
        val internal = HashSet<String>()
        var dataDisk: String? = null
        for ((src, mp) in mounts) {
            if (mp == "/data" || mp == "/") {
                resolveDisk(src)?.let {
                    internal += it
                    if (mp == "/data") dataDisk = it
                }
            }
        }
        internal += "mmcblk0" // hard rule, whatever mounts say

        val cards = ArrayList<Card>()
        val excluded = ArrayList<String>()
        for (d in raw) {
            val why = when {
                !WHOLE_DISK.matches(d.name) -> "not a whole disk"
                d.name in internal -> "internal storage"
                !d.removable -> "not removable"
                d.sizeBytes <= 0L -> "no card in slot (size 0)"
                else -> null
            }
            if (why != null) {
                excluded += "${d.name} — $why"
                continue
            }
            val kind = if (d.name.startsWith("mmcblk")) "SD slot" else "USB reader"
            cards += Card(d.name, "/dev/block/${d.name}", d.sizeBytes, models[d.name].orEmpty(), kind)
        }
        for (e in excluded) onLog("card scan: excluded $e")
        if (dataDisk != null) onLog("card scan: internal disk is $dataDisk (backs /data) — never offered")
        for (c in cards) {
            onLog("card found: ${c.path} ${c.sizeBytes} bytes (${c.kind}) ${c.model}".trim())
        }
        if (cards.isEmpty()) onLog("card scan: no removable card found")
        return Scan(cards, excluded, dataDisk)
    }

    /** Mounted partitions of [cardName]: (source, mountpoint). */
    fun mountedPartitions(cardName: String, onLog: (String) -> Unit): List<Pair<String, String>> {
        val r = Fastboot.runSu("cat /proc/mounts", {})
        if (!r.ok) {
            onLog("could not read /proc/mounts (exit ${r.exitCode})")
            return emptyList()
        }
        val out = ArrayList<Pair<String, String>>()
        for (line in r.output.lines()) {
            val p = line.trim().split(" ")
            if (p.size < 2) continue
            if (wholeDisk(p[0]) == cardName) out += p[0] to p[1]
        }
        return out
    }

    /**
     * Unmount every mounted partition on the card. Returns false
     * (and logs why) if any unmount fails — caller must stop.
     */
    fun unmountAll(card: Card, onLog: (String) -> Unit): Boolean {
        val mounts = mountedPartitions(card.name, onLog)
        if (mounts.isEmpty()) {
            onLog("unmount: nothing mounted from ${card.path}")
            return true
        }
        for ((src, mp) in mounts) {
            onLog("unmount: $src at $mp")
            val r = Fastboot.runSu("umount '$mp' 2>&1", { onLog("  $it") })
            if (!r.ok) {
                onLog("unmount FAILED for $mp — stopping before any write. Close apps using the card, or eject it in Settings > Storage, then retry.")
                return false
            }
        }
        // Android's vold may remount behind us; check once more.
        val left = mountedPartitions(card.name, onLog)
        if (left.isNotEmpty()) {
            onLog("unmount: ${left.size} mount(s) came back (${left.joinToString { it.second }}) — stopping. Eject the card in Settings > Storage, then retry.")
            return false
        }
        onLog("unmount: card is clear")
        return true
    }

    /**
     * Stream [image] raw onto [card] from offset 0 via su dd,
     * fsync included. onProgress(written, total) fires as chunks
     * go out. Returns bytes written; throws with a plain message
     * on failure (card may be half-written — caller says so).
     */
    fun writeImage(
        image: File,
        card: Card,
        onLog: (String) -> Unit,
        onProgress: (Long, Long) -> Unit,
    ): Long {
        val total = image.length()
        onLog("write: ${image.name} ($total bytes) -> ${card.path} (${card.sizeBytes} bytes, ${card.kind})")
        val proc = try {
            ProcessBuilder("su", "-c", "dd of='${card.path}' bs=1048576 conv=fsync")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            throw Exception("could not start root dd: ${e.message}")
        }
        // Drain dd's output so its pipe never blocks the write.
        val ddOut = StringBuilder()
        val drainer = Thread {
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(ddOut) { ddOut.append(line).append('\n') }
                }
            } catch (_: Exception) {}
        }
        drainer.isDaemon = true
        drainer.start()

        var written = 0L
        try {
            image.inputStream().use { input ->
                val out = proc.outputStream
                val buf = ByteArray(1048576)
                while (true) {
                    var filled = 0
                    while (filled < buf.size) {
                        val n = input.read(buf, filled, buf.size - filled)
                        if (n < 0) break
                        filled += n
                    }
                    if (filled == 0) break
                    out.write(buf, 0, filled)
                    written += filled
                    onProgress(written, total)
                    if (filled < buf.size) break
                }
                out.flush()
                out.close()
            }
        } catch (e: Exception) {
            try { proc.destroyForcibly() } catch (_: Exception) {}
            throw Exception("write broke at $written of $total bytes: ${e.message}")
        }
        val code = proc.waitFor()
        drainer.join(2000)
        val ddText = synchronized(ddOut) { ddOut.toString().trim() }
        if (ddText.isNotEmpty()) for (line in ddText.lines()) onLog("dd: $line")
        if (code != 0) {
            throw Exception("dd failed (exit $code) after $written of $total bytes")
        }
        if (written != total) {
            throw Exception("short write: $written of $total bytes")
        }
        // conv=fsync already flushed dd's writes; sync once more
        // so nothing lingers in the page cache before verify.
        Fastboot.runSu("sync", {})
        onLog("write: done, $written bytes, fsynced")
        return written
    }

    /**
     * Read back the first image-length bytes of the card and
     * compare SHA-256 with the image. True only on exact match.
     */
    fun verify(ctx: Context, image: File, card: Card, onLog: (String) -> Unit): Boolean {
        val total = image.length()
        val expected = Fastboot.sha256(image)
        onLog("verify: image sha256=$expected")
        onLog("verify: reading back $total bytes from ${card.path}")
        var actual: String? = null
        val r = Fastboot.runSu("head -c $total '${card.path}' | sha256sum", {})
        val token = r.output.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (r.ok && token.matches(Regex("[0-9a-f]{64}"))) {
            actual = token
        } else {
            // Fallback: dd the region to cache and hash it here.
            onLog("verify: sha256sum route failed (exit ${r.exitCode}), reading back to a file instead")
            val tmp = File(ctx.cacheDir, "sdboot-verify-${System.currentTimeMillis()}.bin")
            try {
                val full = total / 1048576
                val rem = total % 1048576
                var cmd = "dd if='${card.path}' of='${tmp.absolutePath}' bs=1048576 count=$full 2>/dev/null"
                if (rem > 0) {
                    cmd += " && dd if='${card.path}' of='${tmp.absolutePath}' bs=1 skip=${full * 1048576} count=$rem seek=${full * 1048576} conv=notrunc 2>/dev/null"
                }
                val dr = Fastboot.runSu(cmd, { onLog(it) })
                if (dr.ok && tmp.exists() && tmp.length() == total) {
                    actual = Fastboot.sha256(tmp)
                } else {
                    onLog("verify: readback failed (exit ${dr.exitCode}, got ${if (tmp.exists()) tmp.length() else -1} of $total bytes)")
                }
            } finally {
                tmp.delete()
            }
        }
        if (actual == null) {
            onLog("verify: FAILED to read the card back — treat the card as unverified")
            return false
        }
        onLog("verify: card   sha256=$actual")
        val match = actual == expected
        onLog(if (match) "verify: MATCH — card holds the image byte for byte" else "verify: MISMATCH — card does NOT match the image. Re-run the write.")
        return match
    }
}
