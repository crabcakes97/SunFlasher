// EmmcDump.kt — read-only eMMC access after the FEL U-Boot boot.
//
// Flow: the FEL tab uploads SPL + U-Boot and stages a uEnv with
// `bootcmd=ums 0 mmc 0`. U-Boot then exports the tablet's eMMC to
// the host phone as a USB mass-storage device. The host kernel
// enumerates it as /dev/block/sdX; this file finds USB-attached
// block devices via /sys/block (with root), reads the GPT, and
// pulls partitions with dd. Read-only: nothing here writes to
// the eMMC.
package com.cronch.sunflasher

import android.content.Context
import java.io.File

object EmmcDump {

    data class BlockDev(
        val name: String,       // e.g. "sda"
        val path: String,       // /dev/block/sda
        val sizeBytes: Long,
        val model: String,
    )

    /** USB-attached block devices (whole disks, not partitions). */
    fun findUsbDisks(ctx: Context, onLog: (String) -> Unit): List<BlockDev> {
        val list = Fastboot.runSu(
            "ls /sys/block 2>/dev/null", onLog,
        )
        if (!list.ok) {
            onLog("findUsbDisks: no root or /sys/block unreadable")
            return emptyList()
        }
        val out = ArrayList<BlockDev>()
        for (name in list.output.split("\n").map { it.trim() }) {
            if (!name.matches(Regex("sd[a-z]+"))) continue
            // USB storage devices live under a path containing "usb".
            val link = Fastboot.runSu(
                "readlink -f /sys/block/$name", {},
            )
            val devPath = link.output.trim()
            if (!devPath.contains("usb")) continue
            val size = Fastboot.runSu(
                "cat /sys/block/$name/size 2>/dev/null", {},
            ).output.trim().toLongOrNull()?.times(512) ?: 0L
            val model = Fastboot.runSu(
                "cat /sys/block/$name/device/model 2>/dev/null", {},
            ).output.trim()
            out.add(BlockDev(name, "/dev/block/$name", size, model))
            onLog("found USB disk: $name (${size} bytes, model='$model')")
        }
        return out
    }

    /** Read [len] bytes at byte offset [off] via su dd. */
    fun readBytes(
        ctx: Context,
        devPath: String,
        off: Long,
        len: Int,
        onLog: (String) -> Unit,
    ): ByteArray {
        val tmp = File(ctx.cacheDir, "emmc-read-${System.currentTimeMillis()}.bin")
        try {
            val cmd = "dd if=$devPath of=${tmp.absolutePath} bs=512 " +
                "skip=${off / 512} count=${(len + 511) / 512} 2>/dev/null"
            val r = Fastboot.runSu(cmd, onLog)
            if (!r.ok || !tmp.exists()) {
                throw Exception("dd read failed (exit ${r.exitCode}): ${r.output.take(200)}")
            }
            val bytes = tmp.readBytes()
            if (bytes.size < len) throw Exception("dd read short: got ${bytes.size}, want $len")
            return bytes.copyOf(len)
        } finally {
            tmp.delete()
        }
    }

    /**
     * Pull one partition to a cache file via su dd, then publish
     * it to Download/SunFlasher/pulls/. Returns the published file.
     */
    fun pullPartition(
        ctx: Context,
        devPath: String,
        part: Gpt.Partition,
        onLog: (String) -> Unit,
    ): File {
        val tmp = File(ctx.cacheDir, "pull-${part.name}-${System.currentTimeMillis()}.img")
        try {
            val count1M = part.sizeBytes / (1024 * 1024)
            val skip1M = part.firstLba * 512 / (1024 * 1024)
            // Fast path when the partition is 1 MiB aligned (normal).
            val cmd = if (part.firstLba * 512 % (1024 * 1024) == 0L && part.sizeBytes % (1024 * 1024) == 0L) {
                "dd if=$devPath of=${tmp.absolutePath} bs=1M skip=$skip1M count=$count1M 2>/dev/null"
            } else {
                "dd if=$devPath of=${tmp.absolutePath} bs=512 skip=${part.firstLba} " +
                    "count=${part.lastLba - part.firstLba + 1} 2>/dev/null"
            }
            onLog("pulling ${part.name} (${part.sizeBytes} bytes) — this can take a while")
            val r = Fastboot.runSu(cmd, onLog)
            if (!r.ok || !tmp.exists()) {
                throw Exception("dd pull failed (exit ${r.exitCode}): ${r.output.take(200)}")
            }
            if (tmp.length() != part.sizeBytes) {
                throw Exception("dd pull size mismatch: got ${tmp.length()}, want ${part.sizeBytes}")
            }
            val sha = Fastboot.sha256(tmp)
            onLog("pulled ${part.name}: ${tmp.length()} bytes sha256=$sha")
            return SunDownloads.publish(ctx, tmp, "pulls", "${part.name}.img", onLog)
                ?: throw Exception("could not publish ${part.name}.img to Downloads")
        } finally {
            tmp.delete()
        }
    }
}
