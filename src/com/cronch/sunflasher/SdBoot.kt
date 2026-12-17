// SdBoot.kt — write an Allwinner sdboot image to an SD card
// from the phone (1.2.0; detection reworked in 1.2.1 and 1.2.2).
//
// An sdboot image is a whole-card image: boot0 already sits at
// its 8 KB offset inside the file, so the write is raw from
// offset 0 of the card. That makes this the one destructive
// write in SunFlasher, so the guards are hard, no overrides:
//
//  - Internal storage is identified positively and never
//    offered: the disk backing /data or / (resolved through dm
//    slaves), and the disk /dev/block/by-name/userdata (etc.)
//    points at. That works on eMMC phones (internal mmcblk0,
//    card mmcblk1) AND UFS phones (internal sda, card mmcblk0 —
//    1.2.1 hard-excluded mmcblk0 by name, which hid the card
//    completely on UFS Motorolas).
//  - sdX disks are only offered when they sit on the USB bus
//    (sysfs path) or Android has them mounted as a removable
//    volume — UFS internal LUNs are sda/sdb/sdc too, and they
//    must never look like a USB reader.
//  - A card carrying Android partitions (boot, system, ...)
//    still lists when internal storage is positively known to
//    be a different disk: rewriting an sdboot card is the whole
//    point. It gets a warning instead of an exclusion. Only
//    when internal storage cannot be identified at all do
//    partition names / the mmcblk0 name fall back to excluding
//    (blind scan = offer nothing questionable).
//  - Detection merges independent sources — /sys/block,
//    /proc/partitions, sm list-volumes, /dev/block/vold,
//    by-name, /proc/mounts — all read through the root shell.
//    If any source shows a non-internal disk with size, it
//    lists. The sysfs removable flag is shown, never gating.
//  - Every scan builds a plain-text report (root uid, sources,
//    every disk + verdict) shown in the tab with a Copy button.
//    The report is never empty: even a dead su says what it
//    returned. Root failure is the headline, never "no card".
//  - Mounted partitions on the target are unmounted first; if
//    an unmount fails, the write stops before touching the card.
//  - After writing + fsync, the written region is read back
//    and SHA-256 compared against the image. Mismatch is
//    reported plainly, never hidden.
//
// Everything runs through `su -c` (Fastboot.runSu), same root
// path as the rest of the app, with a timeout so a pending
// root-grant prompt cannot hang the scan forever.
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
        val removable: Boolean, // sysfs flag as reported (often 0)
        val mountedAt: String?, // Android volume mountpoint, if mounted
        val warning: String? = null, // e.g. Android partitions on card
    )

    /** One block device the scan saw, listed or not, and why. */
    data class Seen(
        val name: String,
        val sizeBytes: Long,
        val removable: Boolean,
        val verdict: String,    // "listed" or the exclusion reason
    )

    data class Scan(
        val cards: List<Card>,
        val excluded: List<String>,   // "name — reason", for the log
        val internalDisk: String?,    // disk backing /data, if found
        val rootOk: Boolean = true,   // false = scan ran without root
        val seen: List<Seen> = emptyList(),
        val report: String = "",      // full copyable scan report
        val suError: String? = null,  // set when su itself failed
    )

    private val WHOLE_DISK = Regex("^(mmcblk\\d+|sd[a-z]+)$")

    // Partition names that only exist on internal Android storage
    // (or on a card somebody wrote an Android/sdboot image to —
    // which is why these warn instead of excluding when internal
    // storage is positively identified as a different disk).
    private val INTERNAL_PARTNAMES = setOf(
        "userdata", "system", "vendor", "super", "metadata",
        "product", "odm", "boot", "init_boot", "vendor_boot",
        "vbmeta", "dtbo", "recovery", "cache", "persist",
        "modem", "efs", "sec_efs", "keydata", "keyrefuge",
    )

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

    private fun fmtSize(n: Long): String = when {
        n >= 1024L * 1024 * 1024 -> "%.2f GB".format(n / (1024.0 * 1024 * 1024))
        n >= 1024L * 1024 -> "%.1f MB".format(n / (1024.0 * 1024))
        n > 0 -> "$n B"
        else -> "0 B"
    }

    /**
     * Find writable target cards. One root script dumps every
     * source; all judging happens here so the rules are testable
     * and logged. Fields are labeled (removable=, sectors=) with
     * "?" defaults so a failed cat can never shift fields and
     * turn a real card into "size 0" (1.2.1 parse bug).
     */
    fun scan(onLog: (String) -> Unit): Scan {
        val script = """
            echo "UID ${'$'}(id -u 2>/dev/null)"
            echo "IDOUT ${'$'}(id 2>&1)"
            echo "SUVER ${'$'}(su -v 2>/dev/null)"
            echo "PHONE ${'$'}(getprop ro.product.model 2>/dev/null) ${'$'}(getprop ro.build.version.release 2>/dev/null)"
            for d in /sys/block/*; do
              n=${'$'}{d##*/}
              case "${'$'}n" in mmcblk[0-9]*|sd[a-z]*) ;; *) continue;; esac
              case "${'$'}n" in *boot*|*rpmb*) continue;; esac
              r=${'$'}(cat ${'$'}d/removable 2>/dev/null)
              s=${'$'}(cat ${'$'}d/size 2>/dev/null)
              p=${'$'}(readlink -f ${'$'}d 2>/dev/null)
              echo "DEV ${'$'}n removable=${'$'}{r:-?} sectors=${'$'}{s:-?} path=${'$'}{p:-?}"
              m=${'$'}(cat ${'$'}d/device/model 2>/dev/null)
              if [ -z "${'$'}m" ]; then m=${'$'}(cat ${'$'}d/device/name 2>/dev/null); fi
              echo "MODEL ${'$'}n ${'$'}m"
              for pp in ${'$'}d/${'$'}n*; do
                [ -f "${'$'}pp/uevent" ] || continue
                pn=${'$'}(sed -n 's/^PARTNAME=//p' "${'$'}pp/uevent" 2>/dev/null)
                [ -n "${'$'}pn" ] && echo "PART ${'$'}n ${'$'}pn"
              done
            done
            for d in /sys/block/dm-*; do
              [ -d "${'$'}d/slaves" ] || continue
              echo "SLAVES ${'$'}{d##*/} ${'$'}(ls ${'$'}d/slaves 2>/dev/null)"
            done
            for bn in userdata super system boot; do
              t=${'$'}(readlink -f /dev/block/by-name/${'$'}bn 2>/dev/null)
              if [ -z "${'$'}t" ]; then t=${'$'}(readlink -f /dev/block/bootdevice/by-name/${'$'}bn 2>/dev/null); fi
              echo "BYNAME ${'$'}bn ${'$'}t"
            done
            for v in /dev/block/vold/*; do
              [ -e "${'$'}v" ] || continue
              echo "VOLD ${'$'}{v##*/} ${'$'}(readlink -f ${'$'}v 2>/dev/null)"
            done
            echo "DEVBLOCK ${'$'}(ls /dev/block 2>/dev/null | grep -E '^(mmcblk|sd)' | tr '\n' ' ')"
            echo "PARTITIONS"
            cat /proc/partitions 2>/dev/null
            echo "VOLUMES"
            sm list-volumes all 2>&1
            echo "MOUNTS"
            cat /proc/mounts 2>/dev/null
            echo "END"
        """.trimIndent()
        val r = Fastboot.runSu(script, {}, timeoutMs = 25_000)
        if (!r.output.contains("UID ")) {
            // su itself failed: denied, timed out on a grant
            // prompt, no su binary... Say that, with evidence.
            val snippet = r.output.trim().take(400).ifEmpty { "(no output at all)" }
            val err = "root shell failed (exit ${r.exitCode}): $snippet"
            onLog("card scan: $err")
            val report = buildString {
                appendLine("SunFlasher card scan report")
                appendLine("ROOT FAILED — the scan never ran.")
                appendLine(err)
                appendLine("Grant SunFlasher root in Magisk/KernelSU, then Find cards again.")
                appendLine("This does not mean no card is inserted.")
            }.trim()
            return Scan(emptyList(), emptyList(), null, rootOk = false, report = report, suError = err)
        }
        return parseScan(r.output, onLog)
    }

    /** Parse the scan dump. Split out so it can be unit-checked. */
    fun parseScan(dump: String, onLog: (String) -> Unit): Scan {
        class Raw(val name: String) {
            var removable: Boolean = false
            var sizeBytes: Long = 0
            var sysPath: String = ""
            var model: String = ""
            var fromSysfs: Boolean = false
            var fromPartitions: Boolean = false
        }
        val disks = LinkedHashMap<String, Raw>()
        fun disk(name: String): Raw = disks.getOrPut(name) { Raw(name) }
        val slaves = HashMap<String, List<String>>()
        val partNames = HashMap<String, MutableSet<String>>()
        val byName = HashMap<String, String>()          // userdata -> /dev/block/mmcblk0p77
        val vold = HashMap<String, String>()            // public:179,65 -> /dev/block/mmcblk1p1
        val mounts = ArrayList<Pair<String, String>>()  // source -> mountpoint
        val volumes = ArrayList<String>()               // raw sm lines
        var uid: String? = null
        var idOut = ""
        var suVer = ""
        var phone = ""
        var devBlock = ""
        var section = ""
        for (line in dump.lines()) {
            val t = line.trim()
            when (t) {
                "PARTITIONS", "VOLUMES", "MOUNTS" -> { section = t; continue }
                "END" -> { section = ""; continue }
            }
            // Labeled lines break out of any section (dump order
            // has varied across versions; never swallow them).
            if (section.isNotEmpty() && listOf(
                    "UID ", "IDOUT ", "SUVER ", "PHONE ", "DEV ", "MODEL ",
                    "PART ", "SLAVES ", "BYNAME ", "VOLD ", "DEVBLOCK ",
                ).any { t.startsWith(it) }
            ) section = ""
            when (section) {
                "PARTITIONS" -> {
                    // major minor #blocks name — #blocks is KiB.
                    val p = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    if (p.size >= 4 && WHOLE_DISK.matches(p[3])) {
                        val bytes = (p[2].toLongOrNull() ?: 0L) * 1024
                        val d = disk(p[3])
                        d.fromPartitions = true
                        // Rescue a sysfs size misread (0/garbage).
                        if (bytes > d.sizeBytes) d.sizeBytes = bytes
                    }
                    continue
                }
                "VOLUMES" -> { if (t.isNotEmpty()) volumes += t; continue }
                "MOUNTS" -> {
                    val parts = t.split(" ")
                    if (parts.size >= 2) mounts += parts[0] to parts[1]
                    continue
                }
            }
            when {
                t.startsWith("UID ") -> uid = t.removePrefix("UID ").trim()
                t.startsWith("IDOUT ") -> idOut = t.removePrefix("IDOUT ").trim()
                t.startsWith("SUVER ") -> suVer = t.removePrefix("SUVER ").trim()
                t.startsWith("PHONE ") -> phone = t.removePrefix("PHONE ").trim()
                t.startsWith("DEVBLOCK ") -> devBlock = t.removePrefix("DEVBLOCK ").trim()
                t.startsWith("PART ") -> {
                    val p = t.split(" ", limit = 3)
                    if (p.size >= 3) partNames.getOrPut(p[1]) { HashSet() } += p[2].trim().lowercase()
                }
                t.startsWith("DEV ") -> {
                    val p = t.split(" ").filter { it.isNotEmpty() }
                    if (p.size >= 2) {
                        val d = disk(p[1])
                        d.fromSysfs = true
                        if (p.size >= 3 && p[2].contains('=')) {
                            // Labeled format (1.2.2+).
                            for (tok in p.drop(2)) {
                                val kv = tok.split("=", limit = 2)
                                if (kv.size < 2) continue
                                when (kv[0]) {
                                    "removable" -> d.removable = kv[1] == "1"
                                    "sectors" -> {
                                        val bytes = (kv[1].toLongOrNull() ?: 0L) * 512
                                        if (bytes > 0) d.sizeBytes = bytes
                                    }
                                    "path" -> if (kv[1] != "?") d.sysPath = kv[1]
                                }
                            }
                        } else if (p.size >= 4) {
                            // Legacy positional format (pre-1.2.2 dumps).
                            d.removable = p[2] == "1"
                            val bytes = (p[3].toLongOrNull() ?: 0L) * 512
                            if (bytes > 0) d.sizeBytes = bytes
                            if (p.size > 4) d.sysPath = p[4]
                        }
                    }
                }
                t.startsWith("MODEL ") -> {
                    val p = t.split(" ", limit = 3)
                    if (p.size >= 2) disk(p[1]).model = if (p.size > 2) p[2].trim() else ""
                }
                t.startsWith("SLAVES ") -> {
                    val p = t.split(" ").filter { it.isNotEmpty() }
                    if (p.size >= 2) slaves[p[1]] = p.drop(2)
                }
                t.startsWith("BYNAME ") -> {
                    val p = t.split(" ").filter { it.isNotEmpty() }
                    // readlink -f can echo a nonexistent path back;
                    // only real partition targets count as evidence.
                    if (p.size >= 3 && wholeDisk(p[2]) != null) byName[p[1]] = p[2]
                }
                t.startsWith("VOLD ") -> {
                    val p = t.split(" ").filter { it.isNotEmpty() }
                    if (p.size >= 3) vold[p[1]] = p[2]
                }
            }
        }

        // Which disk is internal? Positively: whatever backs
        // /data or / (through dm slaves), and whatever by-name
        // userdata/super/system/boot resolve to.
        fun resolveDisk(source: String): String? {
            wholeDisk(source)?.let { return it }
            val base = source.substringAfterLast('/')
            if (base.startsWith("dm-")) {
                for (slave in slaves[base].orEmpty()) {
                    wholeDisk(slave)?.let { return it }
                }
            }
            return null
        }
        val internalHard = HashSet<String>()
        var dataDisk: String? = null
        for ((src, mp) in mounts) {
            if (mp == "/data" || mp == "/") {
                resolveDisk(src)?.let {
                    internalHard += it
                    if (mp == "/data") dataDisk = it
                }
            }
        }
        val byNameDisks = HashSet<String>()
        for ((_, target) in byName) wholeDisk(target)?.let { byNameDisks += it }
        internalHard += byNameDisks
        val internalKnown = internalHard.isNotEmpty()

        // Android-mounted removable volumes: proof a card is in.
        // Sources: /proc/mounts, vold symlinks + sm volumes.
        val mountedAt = HashMap<String, String>()
        for ((src, mp) in mounts) {
            if (mp.startsWith("/storage/") || mp.startsWith("/mnt/media_rw/")) {
                wholeDisk(src)?.let { mountedAt.putIfAbsent(it, mp) }
            }
        }
        for (v in volumes) {
            // "public:179,65 mounted 1234-5678"
            val p = v.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (p.size >= 3 && p[0].startsWith("public:") && p[1] == "mounted") {
                val target = vold[p[0]] ?: continue
                wholeDisk(target)?.let { mountedAt.putIfAbsent(it, "/storage/${p[2]}") }
            }
        }

        val rootOk = uid == "0"
        if (!rootOk) onLog("card scan: ran as uid=${uid ?: "?"} (${idOut}), not root — results may be incomplete")

        val cards = ArrayList<Card>()
        val excluded = ArrayList<String>()
        val seen = ArrayList<Seen>()
        val reportDisks = ArrayList<String>()
        for (d in disks.values) {
            val name = d.name
            val partHit = (partNames[name].orEmpty() intersect INTERNAL_PARTNAMES).sorted()
            val onUsb = d.sysPath.contains("/usb", ignoreCase = true)
            val isSd = name.startsWith("sd")
            val why = when {
                !WHOLE_DISK.matches(name) -> "not a whole disk"
                name in internalHard ->
                    "internal storage (${if (name == dataDisk) "backs /data" else "by-name partitions live here"}) — never offered"
                isSd && d.sysPath.isNotEmpty() && !onUsb ->
                    "internal bus (UFS/SCSI), not a USB reader — never offered"
                isSd && d.sysPath.isEmpty() && name !in mountedAt ->
                    "could not verify this sd disk is USB (no sysfs path, not mounted) — not offered"
                d.sizeBytes <= 0L -> "no card in slot (size 0)"
                !internalKnown && name == "mmcblk0" ->
                    "could not verify this isn't internal storage (no /data or by-name answer) — not offered"
                name == "mmcblk0" && byName.isEmpty() ->
                    // Adoptable-storage trap: /data on the card makes
                    // internal eMMC look like "the other disk". mmcblk0
                    // only lists when by-name was read and none of it
                    // points here (UFS phone: by-name -> sda, card is
                    // mmcblk0, clear to list).
                    "mmcblk0 with no by-name answer — could be internal eMMC, not offered"
                !internalKnown && partHit.isNotEmpty() ->
                    "carries Android partitions (${partHit.joinToString()}) and internal storage could not be identified — not offered"
                else -> null
            }
            val warning = if (why == null && partHit.isNotEmpty()) {
                "has Android partitions (${partHit.joinToString()}) — looks like a boot/sdboot card, writing erases them"
            } else null
            seen += Seen(name, d.sizeBytes, d.removable, why ?: "listed")
            val srcs = listOfNotNull(
                if (d.fromSysfs) "sysfs" else null,
                if (d.fromPartitions) "partitions" else null,
            ).joinToString("+")
            reportDisks += "- $name ${fmtSize(d.sizeBytes)} removable=${if (d.removable) 1 else 0}" +
                (if (d.model.isNotEmpty()) " \"${d.model}\"" else "") +
                (mountedAt[name]?.let { " mounted=$it" } ?: "") +
                " [$srcs] — " + (why ?: "LISTED" + (warning?.let { " (warning: $it)" } ?: ""))
            if (why != null) {
                excluded += "$name — $why"
                continue
            }
            val kind = if (name.startsWith("mmcblk")) "SD slot" else "USB reader"
            cards += Card(
                name, "/dev/block/$name", d.sizeBytes, d.model, kind,
                d.removable, mountedAt[name], warning,
            )
        }
        for (e in excluded) onLog("card scan: excluded $e")
        if (dataDisk != null) onLog("card scan: internal disk is $dataDisk (backs /data) — never offered")
        for (c in cards) {
            onLog(
                "card found: ${c.path} ${c.sizeBytes} bytes (${c.kind}, removable=${if (c.removable) 1 else 0}" +
                    (c.mountedAt?.let { ", mounted at $it" } ?: "") +
                    (c.warning?.let { ", warning: $it" } ?: "") + ") ${c.model}".trim()
            )
        }
        if (cards.isEmpty()) {
            onLog(
                if (!rootOk) "card scan: no root — cannot see cards properly"
                else "card scan: no card found (${seen.size} block device(s) seen)"
            )
        }

        val report = buildString {
            appendLine("SunFlasher card scan report")
            if (phone.isNotEmpty()) appendLine("phone: $phone")
            appendLine(
                "root: " + if (rootOk) "uid=0 ok" + (if (suVer.isNotEmpty()) " (su $suVer)" else "")
                else "NOT ROOT (uid=${uid ?: "?"} $idOut) — scan may be blind"
            )
            appendLine(
                "internal storage: " + when {
                    dataDisk != null -> "$dataDisk (backs /data)"
                    byNameDisks.isNotEmpty() -> "${byNameDisks.sorted().joinToString()} (by-name)"
                    else -> "COULD NOT IDENTIFY — questionable disks withheld"
                }
            )
            if (byName.isNotEmpty()) {
                appendLine("by-name: " + byName.entries.sortedBy { it.key }
                    .joinToString(", ") { "${it.key} -> ${it.value}" })
            }
            appendLine(
                "sources: sysfs=${disks.values.count { it.fromSysfs }} disk(s), " +
                    "/proc/partitions=${disks.values.count { it.fromPartitions }} disk(s), " +
                    "volumes=[${volumes.joinToString("; ").ifEmpty { "none" }}], " +
                    "mounted removable=[${mountedAt.entries.joinToString(", ") { "${it.key} at ${it.value}" }.ifEmpty { "none" }}]"
            )
            if (devBlock.isNotEmpty()) appendLine("/dev/block: $devBlock")
            appendLine("disks:")
            if (reportDisks.isEmpty()) appendLine("- none seen at all")
            else reportDisks.forEach { appendLine(it) }
            append(
                "result: " + when {
                    cards.isNotEmpty() -> "${cards.size} card(s) listed: ${cards.joinToString { it.path }}"
                    !rootOk -> "no cards listed — root is the problem, not the card"
                    else -> "no cards listed — see disk verdicts above"
                }
            )
        }
        return Scan(cards, excluded, dataDisk, rootOk, seen, report)
    }

    /** Mounted partitions of [cardName]: (source, mountpoint). */
    fun mountedPartitions(cardName: String, onLog: (String) -> Unit): List<Pair<String, String>> {
        val r = Fastboot.runSu("cat /proc/mounts", {}, timeoutMs = 15_000)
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
            val r = Fastboot.runSu("umount '$mp' 2>&1", { onLog("  $it") }, timeoutMs = 20_000)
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
        Fastboot.runSu("sync", {}, timeoutMs = 30_000)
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
        val r = Fastboot.runSu("head -c $total '${card.path}' | sha256sum", {}, timeoutMs = 120_000)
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
                val dr = Fastboot.runSu(cmd, { onLog(it) }, timeoutMs = 120_000)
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
