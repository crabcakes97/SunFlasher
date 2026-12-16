package com.cronch.sunflasher

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Runs the bundled adb binary as root.
 *
 * Same pattern as Fastboot: binary + its .so deps live in the app's
 * files dir (extracted from assets on first run), every call goes
 * through `su -c` with LD_LIBRARY_PATH pointed at the bundled libs
 * and HOME pointed at a writable app dir (adb needs $HOME/.android
 * for its key; under su HOME is unset and adb aborts).
 *
 * Devices always uses a FRESH server (kill + start with the device
 * already plugged in): a stale daemon never sees a later plug-in
 * over OTG, which is how an empty device list happens on a working
 * link. An empty list is never reported as success.
 */
object Adb {

    data class Result(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0 && !output.contains("error", ignoreCase = true)
    }

    private fun binDir(ctx: Context): File = File(ctx.filesDir, "fb")
    private fun libDir(ctx: Context): File = File(binDir(ctx), "lib")
    fun binFile(ctx: Context): File = File(binDir(ctx), "adb")

    fun isInstalled(ctx: Context): Boolean {
        val bin = binFile(ctx)
        return bin.exists() && bin.canExecute()
    }

    /**
     * Extract assets/adb + the .so files under assets/lib into files/fb/.
     * 2.0.8: copies EVERY time, not only when a file is missing — a
     * truncated or corrupt lib from an earlier install used to be skipped
     * forever because it already existed. Returns error or null.
     *
     * 1.1.1: every file lands via a temp name + rename, never an
     * in-place truncate. The adb server runs FROM files/fb/adb, so
     * opening it for write while the server lives fails with
     * ETXTBSY (seen on-device 2026-11-29) — and truncating a .so
     * under a running server can crash it. Rename swaps the
     * directory entry; the running process keeps its old inode.
     */
    fun install(ctx: Context): String? {
        return try {
            val dir = binDir(ctx)
            val libs = libDir(ctx)
            dir.mkdirs()
            libs.mkdirs()
            installAsset(ctx, "adb", binFile(ctx))
            binFile(ctx).setExecutable(true, false)
            val assetLibs = ctx.assets.list("lib") ?: emptyArray()
            for (name in assetLibs) {
                installAsset(ctx, "lib/$name", File(libs, name))
            }
            null
        } catch (e: Exception) {
            "adb install failed: ${e.message}"
        }
    }

    /** Write [asset] to a temp sibling, then rename over [out]. */
    private fun installAsset(ctx: Context, asset: String, out: File) {
        val tmp = File(out.parentFile, out.name + ".new")
        ctx.assets.open(asset).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!tmp.renameTo(out)) {
            // rename can refuse across an existing file on some
            // filesystems; delete + rename is the fallback.
            out.delete()
            check(tmp.renameTo(out)) { "rename failed for ${out.name}" }
        }
    }

    // adb needs a writable HOME for its key ($HOME/.android/adbkey).
    // Under `su` HOME is unset, so adb tries `//.android` on the
    // read-only root and aborts (FATAL: Cannot mkdir '//.android').
    // fastboot doesn't need a home dir, which is why it worked while
    // adb crashed. Point both at a dir inside the app. 2.0.8: the
    // app-owned dir is checked for writability AS ROOT once per process
    // (a root shell and the app user do not always agree on what is
    // writable); if root cannot write there, fall back to /data/local/tmp.
    private var resolvedHome: File? = null

    fun homeDir(ctx: Context): File {
        resolvedHome?.let { return it }
        val appHome = File(ctx.filesDir, "adb-home").apply { mkdirs() }
        val probe = Fastboot.runSu("touch '${appHome.absolutePath}/.wtest' && rm '${appHome.absolutePath}/.wtest'", {})
        val home = if (probe.exitCode == 0) appHome else File("/data/local/tmp/sunflasher-adb-home").apply { mkdirs() }
        resolvedHome = home
        return home
    }

    /** Run `adb <args...>` as root. Calls onLine for each output line.
     *  2.0.10: logs the full command line (env included) before the run
     *  and the exit code after. Output lines stream through onLine
     *  verbatim — stdout and stderr merged by Fastboot.runSu. */
    fun run(ctx: Context, args: List<String>, onLine: (String) -> Unit): Result {
        val bin = binFile(ctx)
        val lib = libDir(ctx)
        val home = homeDir(ctx)
        val quoted = args.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val cmd = "HOME='${home.absolutePath}' ANDROID_USER_HOME='${home.absolutePath}' " +
            "LD_LIBRARY_PATH='${lib.absolutePath}' '${bin.absolutePath}' $quoted"
        onLine("adb cmd: $cmd")
        val r = Fastboot.runSu(cmd, onLine)
        onLine("adb exit: ${r.exitCode} (adb ${args.joinToString(" ")})")
        return Result(r.exitCode, r.output)
    }

    /**
     * 2.0.18: start a LONG-RUNNING adb command (logcat stream,
     * screenrecord) and hand the caller the live Process so it can
     * stop it. Same su path + env as run(), but the shell command
     * starts with `exec` so the su shell is REPLACED by adb —
     * destroyForcibly() on the returned Process then kills adb
     * itself, not just a wrapper shell. Output lines stream through
     * onLine from a reader thread (never the UI thread); onDone
     * fires once with the exit code when the process ends (stopped
     * by the caller, device gone, or finished on its own). Returns
     * null when the process could not start at all.
     */
    fun startStream(
        ctx: Context,
        args: List<String>,
        onLine: (String) -> Unit,
        onDone: (Int) -> Unit,
    ): Process? {
        return try {
            val bin = binFile(ctx)
            val lib = libDir(ctx)
            val home = homeDir(ctx)
            val quoted = args.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
            val cmd = "HOME='${home.absolutePath}' ANDROID_USER_HOME='${home.absolutePath}' " +
                "LD_LIBRARY_PATH='${lib.absolutePath}' exec '${bin.absolutePath}' $quoted"
            onLine("adb cmd: $cmd")
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            Thread {
                var code = -1
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            onLine(line!!)
                        }
                    }
                    code = proc.waitFor()
                } catch (e: Exception) {
                    onLine("adb stream error: ${e.message}")
                }
                onLine("adb stream exit: $code (adb ${args.joinToString(" ")})")
                onDone(code)
            }.start()
            proc
        } catch (e: Exception) {
            onLine("adb stream failed to start: ${e.message}")
            null
        }
    }

    /** Kill any adb server that is running (stale or started without root). */
    fun killServer(ctx: Context, onLine: (String) -> Unit): Result =
        run(ctx, listOf("kill-server"), onLine)

    /** Start the server explicitly and capture what it says. */
    fun startServer(ctx: Context, onLine: (String) -> Unit): Result =
        run(ctx, listOf("start-server"), onLine)

    /**
     * `adb devices` with a FRESH server: kill whatever daemon owns port
     * 5037, start a new one as root (same su path as every other call),
     * check the daemon is really up, log the USB bus, then list. A fresh
     * daemon enumerates USB at start, with the device already plugged
     * in — no hotplug needed. This is the 2.0.8 fix for the empty list
     * on 2.0.7.
     *
     * 2.0.10: every step is logged (kill-server result, start-server
     * result, daemon pid, port 5037 owner, USB bus listing, raw
     * `devices -l` output). If the list comes back empty, ONE retry
     * runs (kill-server, start-server, devices -l) and both attempts
     * stay in the log. An empty list is still reported as empty — no
     * fake success.
     */
    fun devicesFresh(ctx: Context, onLine: (String) -> Unit): Result {
        onLine("adb devices: fresh server, attempt 1")
        val first = devicesAttempt(ctx, onLine)
        if (hasDevice(first.output)) {
            onLine("adb devices: attempt 1 listed device(s)")
            return first
        }
        onLine("adb devices: attempt 1 came back empty (exit ${first.exitCode}) — retrying once")
        onLine("adb devices: fresh server, attempt 2 (retry)")
        val second = devicesAttempt(ctx, onLine)
        if (hasDevice(second.output)) {
            onLine("adb devices: attempt 2 listed device(s)")
        } else {
            onLine("adb devices: attempt 2 also empty (exit ${second.exitCode}). The server is up but sees nothing. Run Diagnose ADB for the full dump.")
        }
        return second
    }

    /** One fresh-server devices attempt, everything logged. */
    private fun devicesAttempt(ctx: Context, onLine: (String) -> Unit): Result {
        val killed = killServer(ctx, onLine)
        onLine("kill-server: exit ${killed.exitCode}")
        val started = startServer(ctx, onLine)
        onLine("start-server: exit ${started.exitCode}")
        daemonCheck(onLine)
        usbVisibility(ctx, onLine)
        val devices = run(ctx, listOf("devices", "-l"), onLine)
        onLine("devices -l: exit ${devices.exitCode}, raw output above (${devices.output.lines().count { it.isNotBlank() }} non-blank lines)")
        return devices
    }

    /**
     * Is an adb daemon actually running after start-server, and who owns
     * port 5037? All from the root shell, all logged. `ss`/`netstat` may
     * not exist or may hide the owner — the log says so plainly.
     */
    fun daemonCheck(onLine: (String) -> Unit) {
        onLine("--- adb daemon check (root shell) ---")
        Fastboot.runSu(
            "echo 'pidof adb:'; pidof adb 2>/dev/null || echo '(pidof found no adb)'; " +
                "echo 'ps adb:'; ps -A 2>/dev/null | grep '[a]db' || echo '(no adb process in ps)'; " +
                "echo 'port 5037 owner:'; ss -ltnp 2>/dev/null | grep ':5037' || netstat -ltnp 2>/dev/null | grep ':5037' || echo '(port 5037 owner not visible)'",
            { onLine(it) },
        )
        onLine("--- end adb daemon check ---")
    }

    /** True when `adb devices` output lists at least one device line. */
    fun hasDevice(output: String): Boolean =
        output.lines().any { line ->
            val t = line.trim()
            t.isNotEmpty() && !t.startsWith("List of devices") && !t.startsWith("* daemon")
        }

    /**
     * USB visibility, from the root shell's point of view: are the
     * /dev/bus/usb nodes even there, and is an adb daemon running as
     * root? If the nodes are listed here but `adb devices` is empty,
     * the fault is inside adb's USB enumeration; if the nodes are
     * missing here, the OTG device is not visible to the host at all.
     */
    fun usbVisibility(ctx: Context, onLine: (String) -> Unit) {
        onLine("--- USB visibility (root shell) ---")
        Fastboot.runSu(
            "echo 'ls -la /dev/bus/usb:'; ls -la /dev/bus/usb/ 2>&1; " +
                "echo 'ls -la /dev/bus/usb/*:'; ls -la /dev/bus/usb/* 2>&1; " +
                "echo 'device nodes:'; ls -l /dev/bus/usb/*/* 2>&1; " +
                "echo 'node count:'; ls /dev/bus/usb/*/* 2>/dev/null | wc -l; " +
                "echo 'adb daemons:'; ps -A 2>/dev/null | grep '[a]db' || echo '(no adb process in ps)'",
            { onLine(it) },
        )
        onLine("adb home: ${homeDir(ctx).absolutePath}")
        onLine("--- end USB visibility ---")
    }

    /**
     * 2.0.12: run the adb server in the FOREGROUND for 5 seconds and
     * log everything it prints — its own USB enumeration/attach
     * messages, which a daemonized server swallows. Uses `timeout 5`
     * when the su shell has it; otherwise background + sleep + kill.
     * Caller must kill-server first (port 5037 must be free) and
     * kill-server again after, then restart normally.
     */
    fun daemonForegroundProbe(ctx: Context, onLine: (String) -> Unit) {
        onLine("--- adb server nodaemon probe (5s foreground) ---")
        val bin = binFile(ctx)
        val lib = libDir(ctx)
        val home = homeDir(ctx)
        val env = "HOME='${home.absolutePath}' ANDROID_USER_HOME='${home.absolutePath}' " +
            "LD_LIBRARY_PATH='${lib.absolutePath}'"
        val S = "${'$'}"
        Fastboot.runSu(
            "if command -v timeout >/dev/null 2>&1; then " +
                "echo '(probe via timeout 5)'; " +
                "$env timeout 5 '${bin.absolutePath}' server nodaemon 2>&1; " +
                "echo \"probe exit: ${S}?\"; " +
                "else " +
                "echo '(no timeout cmd — background + sleep 5 + kill)'; " +
                "$env '${bin.absolutePath}' server nodaemon 2>&1 & PROBE_PID=${S}!; " +
                "sleep 5; kill ${S}PROBE_PID 2>/dev/null; wait ${S}PROBE_PID 2>/dev/null; " +
                "echo \"probe exit: ${S}?\"; " +
                "fi",
            { onLine(it) },
        )
        onLine("--- end nodaemon probe ---")
    }

    /**
     * 2.0.12: the kernel's view of USB, verbatim from the root shell.
     * Every /sys/bus/usb/devices entry with idVendor/idProduct/
     * manufacturer/product/serial (root hubs marked), each interface's
     * class/subclass/protocol + bound driver — an adb interface is
     * ff/42/01, so this shows whether one exists at all and whether a
     * kernel driver grabbed it — then the host's sys.usb.config /
     * sys.usb.state and a dmesg usb tail (empty/restricted is logged
     * plainly by the dmesg readability check).
     */
    fun usbKernelDump(onLine: (String) -> Unit) {
        val S = "${'$'}"
        // 2.0.12 (from Kyle's 2.0.11 log: /dev/bus/usb missing in the
        // root shell while fastboot saw the phone): is usbfs mounted,
        // does sysfs see devices anyway, and is the su shell in a
        // private mount namespace hiding the nodes?
        onLine("--- USB fs + namespace check (root shell) ---")
        Fastboot.runSu(
            "echo 'ls -la /dev/bus/:'; ls -la /dev/bus/ 2>&1; " +
                "echo 'mount | grep -i usb:'; mount 2>&1 | grep -i usb || echo '(no usb mount found)'; " +
                "echo 'ls /sys/bus/usb/devices/:'; ls /sys/bus/usb/devices/ 2>&1; " +
                "echo \"su shell mnt ns: ${S}(readlink /proc/self/ns/mnt 2>&1)\"; " +
                "echo \"init mnt ns: ${S}(readlink /proc/1/ns/mnt 2>&1)\"",
            { onLine(it) },
        )
        onLine("--- USB kernel dump (sysfs, root shell) ---")
        // 1.1.1: `for` loop variables are BARE names in sh — `for $d`
        // is "bad identifier" (Kyle's 2026-11-29 diagnose log). The
        // declarations below use bare d/f/i; ${S} only expands them.
        Fastboot.runSu(
            "echo 'devices in /sys/bus/usb/devices:'; ls /sys/bus/usb/devices/ 2>&1; " +
                "for d in /sys/bus/usb/devices/*; do " +
                "echo \"== ${S}d ==\"; " +
                "case \"${S}d\" in */usb[0-9]*) echo '(root hub)';; esac; " +
                "for f in idVendor idProduct manufacturer product serial; do " +
                "if [ -r \"${S}d/${S}f\" ]; then echo \"${S}f: ${S}(cat ${S}d/${S}f 2>&1)\"; " +
                "else echo \"${S}f: (unreadable)\"; fi; " +
                "done; " +
                "for i in ${S}d:*; do " +
                "[ -d \"${S}i\" ] || continue; " +
                "echo \"-- interface ${S}i --\"; " +
                "for f in bInterfaceClass bInterfaceSubClass bInterfaceProtocol; do " +
                "echo \"${S}f: ${S}(cat ${S}i/${S}f 2>&1)\"; " +
                "done; " +
                "echo \"driver: ${S}(readlink ${S}i/driver 2>&1)\"; " +
                "done; " +
                "done",
            { onLine(it) },
        )
        onLine("--- host USB mode (getprop) ---")
        Fastboot.runSu(
            "echo \"sys.usb.config: ${S}(getprop sys.usb.config 2>&1)\"; " +
                "echo \"sys.usb.state: ${S}(getprop sys.usb.state 2>&1)\"",
            { onLine(it) },
        )
        onLine("--- dmesg usb tail ---")
        Fastboot.runSu(
            "dmesg 2>&1 | grep -i usb | tail -n 60; " +
                "echo '(end dmesg usb lines — empty above = no usb lines in dmesg, or dmesg restricted)'; " +
                "echo 'dmesg last 3 lines (readable check):'; dmesg 2>&1 | tail -n 3",
            { onLine(it) },
        )
        onLine("--- end USB kernel dump ---")
    }

    /**
     * Full ADB diagnosis in one shot, everything logged verbatim:
     * binary path + version, libs present, HOME path + writable?,
     * kill + 5s foreground nodaemon probe + fresh start-server,
     * daemon pid + port 5037 owner, USB bus listing, kernel sysfs USB
     * dump (devices, interfaces, drivers), host sys.usb props, dmesg
     * usb tail, then a fresh-server devices run (with the one retry).
     * Call this when Devices shows an empty list. The whole dump is in
     * the More-tab log, copyable as usual.
     */
    fun diagnose(ctx: Context, onLine: (String) -> Unit): String {
        onLine("=== ADB diagnose (full dump) ===")
        val bin = binFile(ctx)
        onLine("adb binary: ${bin.absolutePath}")
        onLine("adb binary exists=${bin.exists()} size=${if (bin.exists()) bin.length() else -1} executable=${bin.canExecute()}")
        val libs = libDir(ctx).listFiles()?.map { it.name }?.sorted() ?: emptyList()
        onLine("adb libs (${libs.size} in ${libDir(ctx).absolutePath}): ${libs.joinToString(", ")}")
        val home = homeDir(ctx)
        val writable = Fastboot.runSu(
            "touch '${home.absolutePath}/.diagtest' && rm '${home.absolutePath}/.diagtest' && echo HOME_WRITABLE || echo HOME_NOT_WRITABLE",
            { onLine(it) },
        )
        onLine("adb HOME: ${home.absolutePath} (probe exit ${writable.exitCode})")
        val version = run(ctx, listOf("version"), onLine)
        onLine("adb version: exit ${version.exitCode}")
        val killed = killServer(ctx, onLine)
        onLine("kill-server: exit ${killed.exitCode} — foreground probe next…")
        // 2.0.12: foreground probe with port 5037 free, then kill
        // whatever it left and restart normally.
        daemonForegroundProbe(ctx, onLine)
        val killedAfterProbe = killServer(ctx, onLine)
        onLine("kill-server after probe: exit ${killedAfterProbe.exitCode} — starting a fresh one…")
        val started = startServer(ctx, onLine)
        onLine("start-server: exit ${started.exitCode}")
        daemonCheck(onLine)
        usbVisibility(ctx, onLine)
        usbKernelDump(onLine)
        val devices = devicesFresh(ctx, onLine)
        val found = hasDevice(devices.output)
        val summary = if (found) {
            "ADB diagnose: device found."
        } else {
            "ADB diagnose: no devices. Server up (exit ${devices.exitCode}), sees nothing. Check the USB lines in the log."
        }
        onLine(summary)
        onLine("=== end ADB diagnose ===")
        return summary
    }
}
