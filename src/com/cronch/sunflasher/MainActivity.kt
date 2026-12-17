package com.cronch.sunflasher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * SunFlasher 1.0.0 — Allwinner toolbox for a rooted host phone.
 *
 * Tabs: FEL (BROM download mode over root USB), ADB, Fastboot,
 * Firmware (LiveSuit/PhoenixSuit .img unpacker), SD Card
 * (sdboot writer), More (settings, log, credits). Runs the bundled adb/fastboot binaries as root
 * and talks FEL through the rootusb helper — same pattern as
 * Moto Flasher. The app opens fine without root; root unlocks
 * the toolbox (the pill in the header says which).
 */
class MainActivity : Activity() {

    companion object {
        const val APP_VERSION = "1.2.2"
        private const val REQ_FEL_WRITE_FILE = 101
        private const val REQ_FB_FLASH_FILE = 102
        private const val REQ_FW_IMG = 103
        private const val REQ_UBOOT_FILE = 104
        private const val REQ_SDBOOT_FILE = 105
        private const val LOG_MAX_LINES = 2000
    }

    // ---- shell state ----
    private lateinit var contentHost: FrameLayout
    private lateinit var tabPages: List<ScrollView>
    private lateinit var tabIcons: List<UiStyle.TabIcon>
    private lateinit var tabLabels: List<TextView>
    private lateinit var progress: UiStyle.ProgressStrip
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logPanel: LinearLayout
    private lateinit var rootPillDot: View
    private lateinit var rootPillText: TextView
    private var currentTab = 0
    private val logLines = ArrayDeque<String>()
    @Volatile private var busyCount = 0
    @Volatile private var rootOk = false

    // ---- FEL state ----
    private var usbSession: RootUsb.Session? = null
    private var felSession: Fel.Session? = null
    private var felVersion: Fel.Version? = null
    private lateinit var felStatusText: TextView
    private lateinit var felStatusLed: View
    private lateinit var felScanButton: android.widget.Button
    @Volatile private var felScanning = false
    @Volatile private var felScanCancel = false
    private lateinit var felAddrInput: EditText
    private lateinit var felLenInput: EditText
    private var felWriteFile: File? = null
    private var ubootFile: File? = null
    private lateinit var ubootFileText: TextView
    private lateinit var uenvInput: EditText
    private lateinit var emmcText: TextView
    private lateinit var emmcPartsBox: LinearLayout
    private var emmcDev: EmmcDump.BlockDev? = null

    // ---- ADB state ----
    private var logcatProc: Process? = null
    private lateinit var adbPullInput: EditText
    private lateinit var adbShellInput: EditText
    private lateinit var adbInfoText: TextView

    // ---- Fastboot state ----
    private lateinit var fbPartInput: EditText
    private var fbFlashFile: File? = null
    private lateinit var fbFileText: TextView

    // ---- Firmware state ----
    private var fwFile: File? = null
    private var fwImage: ImageWty.Image? = null
    private lateinit var fwInfoText: TextView
    private lateinit var fwEntriesBox: LinearLayout

    // ---- SD card (sdboot) state ----
    private var sdImage: File? = null
    private var sdCards: List<SdBoot.Card> = emptyList()
    private var sdSelected: SdBoot.Card? = null
    @Volatile private var sdWriting = false
    private lateinit var sdImageText: TextView
    private lateinit var sdCardsBox: LinearLayout
    private lateinit var sdTargetText: TextView
    private lateinit var sdReportText: TextView
    @Volatile private var sdLastReport: String = ""
    private lateinit var sdBar: UiStyle.BarView
    private lateinit var sdStatusText: TextView

    private fun prefs() = getSharedPreferences("sunflasher", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val theme = prefs().getString("theme", "graphite") ?: "graphite"
        UiStyle.applyTheme(theme)
        UiStyle.animationsEnabled = prefs().getBoolean("animations", true)
        if (prefs().getBoolean("keepScreenOn", false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        buildShell()
        logLine("SunFlasher $APP_VERSION")
        logLine("FEL = Allwinner BROM download mode (1f3a:efe8).")
        Thread {
            val fbErr = Fastboot.install(this)
            if (fbErr != null) logLine(fbErr) else logLine("fastboot ready")
            val adbErr = Adb.install(this)
            if (adbErr != null) logLine(adbErr) else logLine("adb ready")
            val ruErr = RootUsb.install(this)
            if (ruErr != null) logLine(ruErr) else logLine("rootusb ready")
            checkRoot()
        }.start()
    }

    // ---------- shell ----------

    private fun buildShell() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.background = UiStyle.pageBackground()

        // Header: sun + name + version + root pill
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(UiStyle.dp(this, 16f), UiStyle.dp(this, 12f), UiStyle.dp(this, 16f), UiStyle.dp(this, 8f))
        val sun = UiStyle.SunView(this)
        val sunSize = UiStyle.dp(this, 46f)
        sun.layoutParams = LinearLayout.LayoutParams(sunSize, sunSize)
        header.addView(sun)
        val titleBox = LinearLayout(this)
        titleBox.orientation = LinearLayout.VERTICAL
        titleBox.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = UiStyle.dp(this@MainActivity, 10f)
        }
        val title = TextView(this)
        title.text = "SunFlasher"
        title.typeface = UiStyle.font(this)
        title.textSize = 20f
        title.setTextColor(UiStyle.TEXT)
        titleBox.addView(title)
        val sub = TextView(this)
        sub.text = "Allwinner toolbox  •  v$APP_VERSION"
        sub.typeface = UiStyle.font(this)
        sub.textSize = 12f
        sub.setTextColor(UiStyle.TEXT_DIM)
        titleBox.addView(sub)
        header.addView(titleBox)
        val pill = UiStyle.pill(this, "ROOT ?", UiStyle.LED_OFF)
        rootPillDot = pill.getChildAt(0)
        rootPillText = pill.getChildAt(1) as TextView
        header.addView(pill)
        root.addView(header)

        progress = UiStyle.ProgressStrip(this)
        progress.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiStyle.dp(this, 3f),
        )
        progress.active = false
        root.addView(progress)

        // Content
        contentHost = FrameLayout(this)
        contentHost.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
        )
        root.addView(contentHost)

        // Log panel (collapsible)
        logPanel = LinearLayout(this)
        logPanel.orientation = LinearLayout.VERTICAL
        val logHead = LinearLayout(this)
        logHead.orientation = LinearLayout.HORIZONTAL
        logHead.gravity = Gravity.CENTER_VERTICAL
        logHead.setPadding(UiStyle.dp(this, 16f), UiStyle.dp(this, 4f), UiStyle.dp(this, 16f), UiStyle.dp(this, 4f))
        val logTitle = TextView(this)
        logTitle.text = "Log"
        logTitle.typeface = UiStyle.font(this)
        logTitle.textSize = 12f
        logTitle.setTextColor(UiStyle.TEXT_DIM)
        logTitle.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        logHead.addView(logTitle)
        val toggle = TextView(this)
        toggle.text = "Hide"
        toggle.typeface = UiStyle.font(this)
        toggle.textSize = 12f
        toggle.setTextColor(UiStyle.TEXT_DIM)
        toggle.setPadding(UiStyle.dp(this, 12f), UiStyle.dp(this, 8f), UiStyle.dp(this, 12f), UiStyle.dp(this, 8f))
        toggle.minHeight = UiStyle.dp(this, 40f)
        toggle.gravity = Gravity.CENTER_VERTICAL
        toggle.setOnClickListener {
            val show = logScroll.visibility != View.VISIBLE
            logScroll.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "Hide" else "Show"
        }
        logHead.addView(toggle)
        logPanel.addView(logHead)
        logScroll = ScrollView(this)
        logScroll.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiStyle.dp(this, 170f),
        )
        logScroll.setBackgroundColor(UiStyle.LOG_BG)
        logText = TextView(this)
        logText.typeface = UiStyle.monoFont()
        logText.textSize = 11f
        logText.setTextColor(UiStyle.LOG_TEXT)
        logText.setLineSpacing(0f, 1.25f)
        logText.movementMethod = ScrollingMovementMethod()
        logText.setPadding(UiStyle.dp(this, 12f), UiStyle.dp(this, 8f), UiStyle.dp(this, 12f), UiStyle.dp(this, 8f))
        logScroll.addView(logText)
        logPanel.addView(logScroll)
        root.addView(logPanel)

        // Tab bar (1dp divider on top)
        val divider = View(this)
        divider.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiStyle.dp(this, 1f),
        )
        divider.setBackgroundColor(UiStyle.CARD_STROKE)
        root.addView(divider)
        val tabBar = LinearLayout(this)
        tabBar.orientation = LinearLayout.HORIZONTAL
        tabBar.setBackgroundColor(UiStyle.CARD)
        tabBar.setPadding(0, UiStyle.dp(this, 8f), 0, UiStyle.dp(this, 10f))
        val names = listOf("FEL", "ADB", "Fastboot", "Firmware", "SD Card", "More")
        val icons = mutableListOf<UiStyle.TabIcon>()
        val labels = mutableListOf<TextView>()
        for (i in names.indices) {
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            cell.gravity = Gravity.CENTER_HORIZONTAL
            cell.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val icon = UiStyle.TabIcon(this, i, i == 0)
            val iconSize = UiStyle.dp(this, 26f)
            icon.layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            cell.addView(icon)
            val label = TextView(this)
            label.text = names[i]
            label.typeface = UiStyle.font(this)
            label.textSize = 11f
            label.setPadding(0, UiStyle.dp(this, 2f), 0, 0)
            label.setTextColor(if (i == 0) UiStyle.ACCENT else UiStyle.TEXT_DIM)
            cell.addView(label)
            val idx = i
            cell.setOnClickListener { selectTab(idx) }
            tabBar.addView(cell)
            icons += icon
            labels += label
        }
        tabIcons = icons
        tabLabels = labels
        root.addView(tabBar)

        // Pages
        val pages = listOf(
            buildFelTab(), buildAdbTab(), buildFastbootTab(), buildFirmwareTab(),
            buildSdTab(), buildMoreTab(),
        )
        tabPages = pages
        for ((i, page) in pages.withIndex()) {
            page.visibility = if (i == 0) View.VISIBLE else View.GONE
            contentHost.addView(page)
        }
        setContentView(root)
    }

    private fun selectTab(idx: Int) {
        if (idx == currentTab) return
        // Leaving the FEL tab stops a running scan cleanly.
        if (currentTab == 0 && idx != 0) cancelFelScan()
        val dir = if (idx > currentTab) 1 else -1
        tabPages[currentTab].visibility = View.GONE
        tabPages[idx].visibility = View.VISIBLE
        for (i in tabIcons.indices) {
            tabIcons[i].active = i == idx
            tabIcons[i].invalidate()
            tabLabels[i].setTextColor(if (i == idx) UiStyle.ACCENT else UiStyle.TEXT_DIM)
        }
        currentTab = idx
        if (UiStyle.animationsEnabled) {
            val page = tabPages[idx]
            page.alpha = 0f
            page.translationX = UiStyle.dp(this, 48f).toFloat() * dir
            page.animate().alpha(1f).translationX(0f).setDuration(220)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    private fun pageScroll(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this)
        scroll.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        )
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(UiStyle.dp(this, 16f), UiStyle.dp(this, 12f), UiStyle.dp(this, 16f), UiStyle.dp(this, 20f))
        scroll.addView(box)
        return scroll to box
    }

    // ---------- log / busy / misc ----------

    fun logLine(s: String) {
        runOnUiThread {
            logLines.addLast(s)
            while (logLines.size > LOG_MAX_LINES) logLines.removeFirst()
            logText.text = logLines.joinToString("\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun toast(s: String) {
        runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
    }

    private fun opStarted() {
        busyCount++
        runOnUiThread { progress.active = true }
    }

    private fun opFinished() {
        busyCount = maxOf(0, busyCount - 1)
        if (busyCount == 0) runOnUiThread { progress.active = false }
    }

    private fun checkRoot() {
        val ok = Fastboot.hasRoot { logLine(it) }
        rootOk = ok
        runOnUiThread {
            UiStyle.setLed(rootPillDot, if (ok) UiStyle.GREEN else UiStyle.LED_OFF)
            rootPillText.text = if (ok) "ROOT" else "NO ROOT"
        }
        logLine(if (ok) "root: granted" else "root: not granted — FEL/ADB/fastboot need root on this phone")
    }

    private fun parseNum(text: String): Long? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return try {
            if (t.startsWith("0x", ignoreCase = true)) t.substring(2).toLong(16) else t.toLong()
        } catch (_: Exception) {
            null
        }
    }

    private fun hexDump(data: ByteArray, maxBytes: Int = 4096): String {
        val sb = StringBuilder()
        val n = minOf(data.size, maxBytes)
        var off = 0
        while (off < n) {
            sb.append("%08x  ".format(off))
            val row = minOf(16, n - off)
            for (i in 0 until 16) {
                if (i < row) sb.append("%02x ".format(data[off + i])) else sb.append("   ")
            }
            sb.append(" ")
            for (i in 0 until row) {
                val c = data[off + i].toInt() and 0xFF
                sb.append(if (c in 32..126) c.toChar() else '.')
            }
            sb.append('\n')
            off += 16
        }
        if (data.size > maxBytes) sb.append("... (${data.size} bytes total, first $maxBytes shown)\n")
        return sb.toString()
    }

    private fun pickFile(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, req)
    }

    private fun displayName(uri: Uri): String {
        var name = "file.bin"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = c.getString(idx) ?: name
            }
        }
        return name
    }

    private fun copyUriToCache(uri: Uri, name: String): File? {
        return try {
            val dir = File(cacheDir, "picked").apply { mkdirs() }
            val out = File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            out
        } catch (e: Exception) {
            logLine("copy picked file failed: ${e.message}")
            null
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        val name = displayName(uri)
        Thread {
            val f = copyUriToCache(uri, name)
            if (f == null) {
                toast("Could not read that file")
                return@Thread
            }
            logLine("picked: ${f.name} (${f.length()} bytes)")
            when (requestCode) {
                REQ_FEL_WRITE_FILE -> {
                    felWriteFile = f
                    runOnUiThread { toast("Write file ready: ${f.name}") }
                }
                REQ_FB_FLASH_FILE -> {
                    fbFlashFile = f
                    runOnUiThread { fbFileText.text = "File: ${f.name} (${f.length()} bytes)" }
                }
                REQ_FW_IMG -> {
                    fwFile = f
                    parseFirmware(f)
                }
                REQ_UBOOT_FILE -> {
                    ubootFile = f
                    runOnUiThread { ubootFileText.text = "U-Boot: ${f.name} (${f.length()} bytes)" }
                }
                REQ_SDBOOT_FILE -> {
                    sdImage = f
                    val lower = f.name.lowercase()
                    if (!lower.endsWith(".img") && !lower.endsWith(".bin")) {
                        logLine("sdboot: note — ${f.name} is not .img/.bin. Writing it anyway if you say so.")
                    }
                    runOnUiThread {
                        sdImageText.text = "${f.name}  (${fmtBytes(f.length())})"
                        sdStatusText.text = "Image ready. Find the card, pick it, then write."
                    }
                }
            }
        }.start()
    }

    override fun onDestroy() {
        cancelFelScan()
        UiStyle.stopBgAnim()
        try { logcatProc?.destroyForcibly() } catch (_: Exception) {}
        try { usbSession?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    // ---------- FEL tab ----------

    private fun buildFelTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val status = UiStyle.card(this)
        status.addView(UiStyle.sectionTitle(this, "FEL device"))
        val statusRow = LinearLayout(this)
        statusRow.orientation = LinearLayout.HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        felStatusLed = UiStyle.led(this, UiStyle.LED_OFF)
        statusRow.addView(felStatusLed)
        felStatusText = UiStyle.bodyText(this, "Not connected.")
        felStatusText.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        )
        statusRow.addView(felStatusText)
        status.addView(statusRow)
        box.addView(status)
        UiStyle.enter(status)

        val ops = UiStyle.card(this)
        ops.addView(UiStyle.sectionTitle(this, "Connect"))
        felScanButton = UiStyle.queryButton(this, "Scan for FEL device") { felScanToggle() }
        ops.addView(felScanButton)
        ops.addView(UiStyle.actionButton(this, "Connect + version") { felConnect() })
        ops.addView(UiStyle.ghostButton(this, "Disconnect") { felDisconnect() })
        ops.addView(UiStyle.ghostButton(this, "Watchdog reset") { felWdReset() })
        box.addView(ops)
        UiStyle.enter(ops, 60)

        val mem = UiStyle.card(this)
        mem.addView(UiStyle.sectionTitle(this, "Memory"))
        felAddrInput = UiStyle.input(this, "address (hex ok, e.g. 0x20000)")
        mem.addView(felAddrInput)
        felLenInput = UiStyle.input(this, "length in bytes (hex ok, e.g. 0x1000)")
        mem.addView(felLenInput)
        mem.addView(UiStyle.queryButton(this, "Read memory") { felRead() })
        mem.addView(UiStyle.ghostButton(this, "Pick file to write") { pickFile(REQ_FEL_WRITE_FILE) })
        mem.addView(UiStyle.actionButton(this, "Write file to memory") { felWrite() })
        mem.addView(UiStyle.dangerButton(this, "Execute at address") { felExec() })
        box.addView(mem)
        UiStyle.enter(mem, 120)

        val dump = UiStyle.card(this)
        dump.addView(UiStyle.sectionTitle(this, "U-Boot + eMMC dump"))
        ubootFileText = UiStyle.bodyText(this, "No U-Boot file picked.", dim = true)
        dump.addView(ubootFileText)
        dump.addView(UiStyle.ghostButton(this, "Pick U-Boot file") { pickFile(REQ_UBOOT_FILE) })
        uenvInput = UiStyle.input(this, "U-Boot command (default: ums 0 mmc 0)")
        uenvInput.setText("ums 0 mmc 0")
        dump.addView(uenvInput)
        dump.addView(UiStyle.actionButton(this, "Upload SPL + U-Boot") { felUploadUboot() })
        emmcText = UiStyle.bodyText(this, "eMMC not found yet. Upload U-Boot first.", dim = true)
        dump.addView(emmcText)
        dump.addView(UiStyle.queryButton(this, "Find eMMC") { emmcFind() })
        dump.addView(UiStyle.queryButton(this, "Read partitions") { emmcReadGpt() })
        emmcPartsBox = LinearLayout(this)
        emmcPartsBox.orientation = LinearLayout.VERTICAL
        dump.addView(emmcPartsBox)
        box.addView(dump)
        UiStyle.enter(dump, 180)
        return scroll
    }

    /**
     * Continuous FEL scan (1.1.1): tap Scan → poll the bus every
     * 700 ms until a 1f3a:efe8 device appears or 120 s runs out —
     * same shape as Moto Flasher's BROM catch (60 s there; FEL
     * entry is slower fiddling, so 120 s here). Tap again to stop.
     * Leaving the FEL tab, tapping Connect, or destroying the
     * activity also stops it. Every NEW USB device seen during
     * the scan is logged once (any VID:PID), so an unexpected id
     * shows up in the log without a line per poll. The sysfs root
     * dump runs on timeout and on manual stop, not every poll.
     */
    private fun felScanToggle() {
        if (felScanning) {
            cancelFelScan()
            return
        }
        startFelScan()
    }

    private fun cancelFelScan() {
        felScanCancel = true
    }

    private fun startFelScan() {
        if (felScanning) return
        felScanning = true
        felScanCancel = false
        opStarted()
        val timeoutSec = (FelScan.DEFAULT_TIMEOUT_MS / 1000).toInt()
        logLine("FEL scan: polling every ${FelScan.DEFAULT_POLL_MS}ms, timeout ${timeoutSec}s — plug the tablet in (FEL mode) now")
        runOnUiThread {
            felScanButton.text = "Stop scan"
            UiStyle.pulseLed(felStatusLed, UiStyle.AMBER)
            felStatusText.text = "Scanning for FEL device… 0s / ${timeoutSec}s"
        }
        Thread {
            var outcome = FelScan.Outcome.CANCELLED
            try {
                outcome = FelScan.poll(
                    listFel = {
                        RootUsb.listDevices(this, RootUsb.VID_ALLWINNER, RootUsb.PID_FEL)
                            .map { FelScan.Dev(it.node, it.vid, it.pid, it.product, it.manufacturer) }
                    },
                    listAll = {
                        RootUsb.listDevices(this)
                            .map { FelScan.Dev(it.node, it.vid, it.pid, it.product, it.manufacturer) }
                    },
                    isCancelled = { felScanCancel },
                    onTick = { elapsed, _ ->
                        runOnUiThread {
                            felStatusText.text =
                                "Scanning for FEL device… ${elapsed / 1000}s / ${timeoutSec}s"
                        }
                    },
                    onDeviceSeen = { d ->
                        logLine(
                            "USB seen: ${d.node} ${"%04x:%04x".format(d.vid, d.pid)} " +
                                "${d.product ?: ""} ${d.manufacturer ?: ""}".trim(),
                        )
                    },
                    onFound = { devs ->
                        // Full endpoint detail for the log, as before.
                        val full = RootUsb.listDevices(this, RootUsb.VID_ALLWINNER, RootUsb.PID_FEL)
                        for (d in full) {
                            logLine(
                                "FEL device: ${d.node} ${"%04x:%04x".format(d.vid, d.pid)} " +
                                    "iface=${d.interfaceNumber} in=0x${d.bulkInEp.toString(16)} out=0x${d.bulkOutEp.toString(16)} " +
                                    "${d.product ?: ""} ${d.manufacturer ?: ""}",
                            )
                        }
                        val node = full.firstOrNull()?.node ?: devs.firstOrNull()?.node ?: "?"
                        runOnUiThread {
                            UiStyle.stopLedPulse(felStatusLed)
                            UiStyle.setLed(felStatusLed, UiStyle.AMBER)
                            felStatusText.text = "FEL device on $node. Tap Connect."
                        }
                    },
                )
            } catch (e: Exception) {
                logLine("FEL scan error: ${e.message}")
            }
            when (outcome) {
                FelScan.Outcome.FOUND -> Unit // status already set in onFound
                FelScan.Outcome.TIMEOUT -> {
                    logLine("FEL scan: no 1f3a:efe8 device in ${timeoutSec}s")
                    dumpSysfsScan()
                    runOnUiThread {
                        UiStyle.stopLedPulse(felStatusLed)
                        UiStyle.setLed(felStatusLed, UiStyle.LED_OFF)
                        felStatusText.text = "No FEL device found in ${timeoutSec}s. Check the cable and FEL mode."
                    }
                }
                FelScan.Outcome.CANCELLED -> {
                    logLine("FEL scan stopped")
                    dumpSysfsScan()
                    runOnUiThread {
                        UiStyle.stopLedPulse(felStatusLed)
                        UiStyle.setLed(felStatusLed, UiStyle.LED_OFF)
                        felStatusText.text = "Scan stopped."
                    }
                }
            }
            felScanning = false
            runOnUiThread { felScanButton.text = "Scan for FEL device" }
            opFinished()
        }.start()
    }

    /** Kernel's-eye USB dump (root), logged verbatim. */
    private fun dumpSysfsScan() {
        if (!rootOk) return
        logLine("sysfs scan (root):")
        for (line in RootUsb.sysfsScan { logLine(it) }) logLine("  $line")
    }

    private fun felConnect() {
        cancelFelScan()
        if (felSession != null) {
            toast("Already connected")
            return
        }
        opStarted()
        Thread {
            try {
                if (!rootOk) {
                    logLine("FEL connect: no root on this phone — FEL transfers need root (rootusb).")
                    toast("Needs root on this phone")
                    return@Thread
                }
                val devs = RootUsb.listDevices(this, RootUsb.VID_ALLWINNER, RootUsb.PID_FEL)
                if (devs.isEmpty()) {
                    logLine("FEL connect: no 1f3a:efe8 device — run Scan first")
                    toast("No FEL device")
                    return@Thread
                }
                val dev = devs[0]
                if (dev.bulkInEp < 0 || dev.bulkOutEp < 0) {
                    logLine("FEL connect: no bulk endpoint pair found on ${dev.node}")
                    toast("No bulk endpoints")
                    return@Thread
                }
                if (!RootUsb.isInstalled(this)) {
                    val err = RootUsb.install(this)
                    if (err != null) {
                        logLine(err)
                        toast(err)
                        return@Thread
                    }
                }
                logLine("FEL connect: opening ${dev.node} via rootusb")
                val session = RootUsb.Session.open(this, dev.node) { logLine(it) }
                usbSession = session
                val helperVer = session.version()
                logLine("rootusb helper: $helperVer")
                session.claim(dev.interfaceNumber)
                logLine("claimed interface ${dev.interfaceNumber} (in=0x${dev.bulkInEp.toString(16)} out=0x${dev.bulkOutEp.toString(16)})")
                val fel = Fel.Session(Fel.RootUsbTransport(session, dev.bulkInEp, dev.bulkOutEp)) { logLine(it) }
                val v = fel.version()
                felSession = fel
                felVersion = v
                runOnUiThread {
                    UiStyle.setLed(felStatusLed, UiStyle.GREEN)
                    felStatusText.text = "Connected: ${v.socName} (soc 0x${v.socId.toString(16)}), scratchpad 0x${v.scratchpad.toString(16)}"
                }
                toast("FEL connected: ${v.socName}")
            } catch (e: Exception) {
                logLine("FEL connect failed: ${e.message}")
                toast("FEL connect failed — see log")
                try { usbSession?.close() } catch (_: Exception) {}
                usbSession = null
                felSession = null
                felVersion = null
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun felDisconnect() {
        Thread {
            try { usbSession?.close() } catch (_: Exception) {}
            usbSession = null
            felSession = null
            felVersion = null
            logLine("FEL disconnected")
            runOnUiThread {
                UiStyle.setLed(felStatusLed, UiStyle.LED_OFF)
                felStatusText.text = "Not connected."
            }
        }.start()
    }

    private fun felRead() {
        val fel = felSession
        if (fel == null) { toast("Connect first"); return }
        val addr = parseNum(felAddrInput.text.toString())
        val len = parseNum(felLenInput.text.toString())
        if (addr == null || len == null || len <= 0 || len > 64L * 1024 * 1024) {
            toast("Type a valid address and length (max 64 MB)")
            return
        }
        opStarted()
        Thread {
            try {
                logLine("FEL read 0x${addr.toString(16)} + $len bytes")
                val data = fel.read(addr, len.toInt())
                logLine("read ${data.size} bytes:\n${hexDump(data)}")
                val dir = File(cacheDir, "fel").apply { mkdirs() }
                val out = File(dir, "read_${addr.toString(16)}_${len}.bin")
                out.writeBytes(data)
                val published = SunDownloads.publish(this, out, "fel", out.name) { logLine(it) }
                if (published != null) toast("Saved ${out.name}") else toast("Read ok, publish failed — see log")
            } catch (e: Exception) {
                logLine("FEL read failed: ${e.message}")
                toast("Read failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun felWrite() {
        val fel = felSession
        if (fel == null) { toast("Connect first"); return }
        val file = felWriteFile
        if (file == null) { toast("Pick a file first"); return }
        val addr = parseNum(felAddrInput.text.toString())
        if (addr == null) { toast("Type a valid address"); return }
        opStarted()
        Thread {
            try {
                val data = file.readBytes()
                logLine("FEL write ${file.name} (${data.size} bytes) -> 0x${addr.toString(16)}")
                fel.write(addr, data)
                logLine("write done")
                toast("Wrote ${data.size} bytes")
            } catch (e: Exception) {
                logLine("FEL write failed: ${e.message}")
                toast("Write failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun felExec() {
        val fel = felSession
        if (fel == null) { toast("Connect first"); return }
        val addr = parseNum(felAddrInput.text.toString())
        if (addr == null) { toast("Type a valid address"); return }
        AlertDialog.Builder(this)
            .setTitle("Execute?")
            .setMessage("Run code at 0x${addr.toString(16)} on the tablet? Wrong code hangs it until a power cycle.")
            .setPositiveButton("Execute") { _, _ ->
                opStarted()
                Thread {
                    try {
                        logLine("FEL exec 0x${addr.toString(16)}")
                        fel.exec(addr)
                        logLine("exec done (status came back)")
                    } catch (e: Exception) {
                        logLine("FEL exec: ${e.message}")
                        logLine("No status back can mean the code took over the CPU. Disconnect if the tablet re-enumerates.")
                    } finally {
                        opFinished()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun felWdReset() {
        val fel = felSession
        if (fel == null) { toast("Connect first"); return }
        opStarted()
        Thread {
            try {
                logLine("FEL watchdog reset")
                fel.wdReset()
                logLine("watchdog reset sent — the tablet should reboot out of FEL")
                try { usbSession?.close() } catch (_: Exception) {}
                usbSession = null
                felSession = null
                felVersion = null
                runOnUiThread {
                    UiStyle.setLed(felStatusLed, UiStyle.LED_OFF)
                    felStatusText.text = "Watchdog reset sent. Tablet is rebooting."
                }
            } catch (e: Exception) {
                logLine("FEL watchdog reset failed: ${e.message}")
                toast("Watchdog reset failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    /**
     * SPL + U-Boot upload (sunxi-fel `uboot` flow): run the SPL to
     * init DRAM, stage a uEnv with the boot command, upload U-Boot
     * proper, then reset64 into it. The tablet leaves FEL and
     * re-enumerates as whatever U-Boot runs (USB mass storage for
     * the default `ums 0 mmc 0`). Read-only on the eMMC.
     */
    private fun felUploadUboot() {
        val fel = felSession
        if (fel == null) { toast("Connect first"); return }
        val file = ubootFile
        if (file == null) { toast("Pick a U-Boot file first"); return }
        val cmd = uenvInput.text.toString().trim().ifEmpty { "ums 0 mmc 0" }
        opStarted()
        Thread {
            try {
                val bytes = file.readBytes()
                logLine("U-Boot upload: ${file.name} (${bytes.size} bytes), bootcmd='$cmd'")
                val spl = UbootImage.parseSpl(bytes)
                logLine("SPL: spl_len=${spl.splLen}, dt_name=${spl.dtName ?: "(none)"}")
                fel.uploadSpl(bytes)
                val uenv = "bootcmd=$cmd\n".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
                logLine("staging uEnv (${uenv.size} bytes) at 0x${UbootImage.UENV_ADDR.toString(16)}")
                fel.write(UbootImage.UENV_ADDR, uenv)
                fel.passFelInfo(UbootImage.SCRIPT_ADDR, uenv.size.toLong())
                val res = UbootImage.loadUboot(fel, bytes, spl.dtName) { logLine(it) }
                logLine("U-Boot entry 0x${res.entry.toString(16)} (aarch64=${res.aarch64})")
                if (res.aarch64) {
                    fel.reset64(res.entry)
                } else {
                    try {
                        fel.exec(res.entry)
                    } catch (e: Exception) {
                        logLine("exec: ${e.message} — U-Boot may have taken over (expected)")
                    }
                }
                logLine("U-Boot is running on the tablet. FEL session over — give it a few seconds, then Find eMMC.")
                try { usbSession?.close() } catch (_: Exception) {}
                usbSession = null
                felSession = null
                felVersion = null
                runOnUiThread {
                    UiStyle.setLed(felStatusLed, UiStyle.AMBER)
                    felStatusText.text = "U-Boot running on the tablet. Now Find eMMC below."
                }
                toast("U-Boot running — now Find eMMC")
            } catch (e: Exception) {
                logLine("U-Boot upload failed: ${e.message}")
                toast("Upload failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun emmcFind() {
        if (!rootOk) { toast("Needs root on this phone"); return }
        opStarted()
        Thread {
            try {
                logLine("looking for USB block devices (U-Boot ums)")
                val disks = EmmcDump.findUsbDisks(this) { logLine(it) }
                if (disks.isEmpty()) {
                    logLine("no USB disk found — is U-Boot running ums? Give it a few seconds and retry.")
                    runOnUiThread { emmcText.text = "No USB disk found. Is U-Boot running? Wait a few seconds, retry." }
                    toast("No USB disk found")
                } else {
                    emmcDev = disks[0]
                    runOnUiThread {
                        emmcText.text = "eMMC: ${disks[0].path} (${disks[0].sizeBytes / (1024 * 1024)} MB) ${disks[0].model}".trim()
                    }
                    toast("Found ${disks[0].path}")
                }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun emmcReadGpt() {
        val dev = emmcDev
        if (dev == null) { toast("Find eMMC first"); return }
        opStarted()
        Thread {
            try {
                logLine("reading GPT from ${dev.path}")
                val parts = Gpt.parse({ off, len ->
                    EmmcDump.readBytes(this, dev.path, off, len) { logLine(it) }
                })
                logLine("GPT: ${parts.size} partitions")
                for (p in parts) {
                    logLine("  ${p.name}: LBA ${p.firstLba}..${p.lastLba} (${p.sizeBytes} bytes)")
                }
                runOnUiThread {
                    emmcPartsBox.removeAllViews()
                    for (p in parts) {
                        val b = UiStyle.ghostButton(
                            this,
                            "${p.name}  (${p.sizeBytes / (1024 * 1024)} MB)",
                        ) { emmcPull(p) }
                        emmcPartsBox.addView(b)
                    }
                }
                toast("${parts.size} partitions — tap one to pull")
            } catch (e: Exception) {
                logLine("GPT read failed: ${e.message}")
                toast("GPT read failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun emmcPull(part: Gpt.Partition) {
        val dev = emmcDev
        if (dev == null) { toast("Find eMMC first"); return }
        opStarted()
        Thread {
            try {
                val published = EmmcDump.pullPartition(this, dev.path, part) { logLine(it) }
                toast("Pulled ${part.name} (${published.length()} bytes)")
            } catch (e: Exception) {
                logLine("pull ${part.name} failed: ${e.message}")
                toast("Pull failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    // ---------- ADB tab ----------

    private fun buildAdbTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val dev = UiStyle.card(this)
        dev.addView(UiStyle.sectionTitle(this, "Device"))
        dev.addView(UiStyle.queryButton(this, "Devices") { adbDevices() })
        dev.addView(UiStyle.queryButton(this, "Device info") { adbDeviceInfo() })
        dev.addView(UiStyle.queryButton(this, "Partitions") { adbPartitions() })
        adbInfoText = UiStyle.bodyText(this, "No device info yet.", dim = true)
        dev.addView(adbInfoText)
        box.addView(dev)
        UiStyle.enter(dev)

        val pull = UiStyle.card(this)
        pull.addView(UiStyle.sectionTitle(this, "Pull partition"))
        adbPullInput = UiStyle.input(this, "partition name (e.g. boot)")
        pull.addView(adbPullInput)
        pull.addView(UiStyle.actionButton(this, "Pull") {
            val name = adbPullInput.text.toString().trim()
            if (name.isEmpty()) toast("Type a partition name") else adbPullPartition(name)
        })
        val quick = LinearLayout(this)
        quick.orientation = LinearLayout.HORIZONTAL
        for ((i, name) in listOf("boot", "boot_a", "boot_b").withIndex()) {
            val b = UiStyle.ghostButton(this, name) { adbPullPartition(name) }
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = UiStyle.dp(this@MainActivity, 8f)
            }
            quick.addView(b)
        }
        pull.addView(quick)
        box.addView(pull)
        UiStyle.enter(pull, 60)

        val shell = UiStyle.card(this)
        shell.addView(UiStyle.sectionTitle(this, "Shell"))
        adbShellInput = UiStyle.input(this, "shell command (e.g. getprop ro.product.board)")
        shell.addView(adbShellInput)
        shell.addView(UiStyle.queryButton(this, "Run") {
            val cmd = adbShellInput.text.toString().trim()
            if (cmd.isEmpty()) toast("Type a command") else adbShell(cmd)
        })
        shell.addView(UiStyle.ghostButton(this, "Diagnose ADB") { adbDiagnose() })
        box.addView(shell)
        UiStyle.enter(shell, 120)

        val logcat = UiStyle.card(this)
        logcat.addView(UiStyle.sectionTitle(this, "Logcat"))
        logcat.addView(UiStyle.actionButton(this, "Start logcat") { adbLogcatStart() })
        logcat.addView(UiStyle.dangerButton(this, "Stop logcat") { adbLogcatStop() })
        box.addView(logcat)
        UiStyle.enter(logcat, 180)

        val reboot = UiStyle.card(this)
        reboot.addView(UiStyle.sectionTitle(this, "Reboot tablet"))
        reboot.addView(UiStyle.ghostButton(this, "System") { adbReboot(null) })
        reboot.addView(UiStyle.ghostButton(this, "Bootloader (fastboot)") { adbReboot("bootloader") })
        reboot.addView(UiStyle.ghostButton(this, "Recovery") { adbReboot("recovery") })
        reboot.addView(UiStyle.ghostButton(this, "EFEX (FEL mode)") { adbReboot("efex") })
        box.addView(reboot)
        UiStyle.enter(reboot, 240)
        return scroll
    }

    private fun adbDevices() {
        opStarted()
        Thread {
            try {
                val r = Adb.devicesFresh(this) { logLine(it) }
                val found = Adb.hasDevice(r.output)
                runOnUiThread {
                    adbInfoText.text = if (found) "ADB device found. See log." else "No ADB device. Check USB debugging + cable."
                }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun adbDeviceInfo() {
        opStarted()
        Thread {
            try {
                val props = listOf(
                    "ro.product.model", "ro.product.board", "ro.hardware",
                    "ro.build.fingerprint", "ro.build.version.release",
                    "ro.build.version.security_patch", "ro.boot.slot_suffix",
                    "ro.product.cpu.abi",
                )
                val sb = StringBuilder()
                for (p in props) {
                    val r = Adb.run(this, listOf("shell", "getprop", p)) { logLine(it) }
                    val v = r.output.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("adb cmd") && !it.startsWith("adb exit") } ?: "?"
                    sb.append("$p = $v\n")
                }
                val uname = Adb.run(this, listOf("shell", "uname", "-a")) { logLine(it) }
                val uv = uname.output.lines().map { it.trim() }.firstOrNull { it.startsWith("Linux") } ?: "?"
                sb.append("kernel = $uv")
                runOnUiThread { adbInfoText.text = sb.toString().trim() }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun adbPartitions() {
        opStarted()
        Thread {
            try {
                logLine("partitions (by-name):")
                var r = Adb.run(this, listOf("shell", "su", "-c", "ls /dev/block/by-name")) { logLine(it) }
                if (r.output.contains("No such file", ignoreCase = true) || r.output.contains("inaccessible", ignoreCase = true)) {
                    logLine("by-name via su failed, trying plain shell + bootdevice path")
                    r = Adb.run(this, listOf("shell", "ls", "/dev/block/bootdevice/by-name")) { logLine(it) }
                }
                logLine("/proc/partitions:")
                Adb.run(this, listOf("shell", "cat", "/proc/partitions")) { logLine(it) }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun adbShell(cmd: String) {
        opStarted()
        Thread {
            try {
                Adb.run(this, listOf("shell", cmd)) { logLine(it) }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun adbDiagnose() {
        opStarted()
        Thread {
            try {
                Adb.diagnose(this) { logLine(it) }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun adbLogcatStart() {
        if (logcatProc != null) { toast("Logcat already running"); return }
        val proc = Adb.startStream(this, listOf("logcat", "-v", "threadtime"), { logLine(it) }, { code ->
            logLine("logcat ended (exit $code)")
            logcatProc = null
        })
        if (proc == null) toast("Logcat failed to start") else {
            logcatProc = proc
            logLine("logcat started")
        }
    }

    private fun adbLogcatStop() {
        val p = logcatProc
        if (p == null) { toast("Logcat is not running"); return }
        p.destroyForcibly()
        logcatProc = null
        logLine("logcat stopped")
    }

    private fun adbReboot(target: String?) {
        opStarted()
        Thread {
            try {
                val args = if (target == null) listOf("reboot") else listOf("reboot", target)
                Adb.run(this, args) { logLine(it) }
            } finally {
                opFinished()
            }
        }.start()
    }

    /**
     * Pull one partition off the tablet. Root on the tablet comes
     * from `adb root` when the build allows it, else `su -c dd`.
     * The name is resolved against the tablet's by-name listing
     * (A/B tablets have boot_a/boot_b, no bare boot). Lands in
     * Download/SunFlasher/pulls/.
     */
    private fun adbPullPartition(part: String) {
        opStarted()
        Thread {
            try {
                logLine("Pull $part")
                val remoteDir = "/sdcard/SunFlasher"
                val remoteFile = "$remoteDir/$part.img"
                Adb.run(this, listOf("shell", "mkdir", "-p", remoteDir)) { logLine(it) }

                // Root route: adb root first, su second.
                val rootTry = Adb.run(this, listOf("root")) { logLine(it) }
                val adbRoot = rootTry.output.contains("restarting adbd as root", ignoreCase = true) ||
                    rootTry.output.contains("adbd is already running as root", ignoreCase = true)
                logLine(if (adbRoot) "adb root: yes — dd runs as root shell" else "adb root: no — using su on the tablet")

                fun shellAsRoot(cmd: String): Adb.Result =
                    if (adbRoot) Adb.run(this, listOf("shell", cmd)) { logLine(it) }
                    else Adb.run(this, listOf("shell", "su", "-c", cmd)) { logLine(it) }

                var byNameDir = "/dev/block/by-name"
                var listing = shellAsRoot("ls $byNameDir")
                var names = listing.output.lines().map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("adb ") && !it.contains(" ") }
                    .toSet()
                if (names.isEmpty() || listing.output.contains("No such file", ignoreCase = true)) {
                    logLine("by-name listing empty, trying bootdevice path")
                    byNameDir = "/dev/block/bootdevice/by-name"
                    listing = shellAsRoot("ls $byNameDir")
                    names = listing.output.lines().map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("adb ") && !it.contains(" ") }
                        .toSet()
                }
                logLine("tablet by-name ($byNameDir): ${names.size} partitions")
                if (listing.output.contains("inaccessible", ignoreCase = true) ||
                    listing.output.contains("su: not found", ignoreCase = true)
                ) {
                    logLine("FAILED: no su on the tablet — grant root to Shell in the tablet's root manager, or use a build with adb root")
                    toast("No root on the tablet")
                    return@Thread
                }
                val candidates = (listOf(part) + listOf("${part}_a", "${part}_b")).distinct()
                val resolved = candidates.firstOrNull { it in names }
                if (resolved == null) {
                    logLine("FAILED: partition $part not found (looked for: ${candidates.joinToString(", ")})")
                    logLine("tablet listing: ${names.sorted().joinToString(", ")}")
                    toast("Partition not found")
                    return@Thread
                }
                if (resolved != part) logLine("resolved $part -> $resolved (A/B naming)")

                val dd = shellAsRoot("dd if=$byNameDir/$resolved of=$remoteFile bs=1M")
                if (!dd.ok) {
                    logLine("FAILED: dd on the tablet failed (exit ${dd.exitCode}) — full output above")
                    toast("Pull failed — see log")
                    return@Thread
                }
                val outDir = File(cacheDir, "adb-pull").apply { mkdirs() }
                val localFile = File(outDir, "$part.img")
                val pull = Adb.run(this, listOf("pull", remoteFile, localFile.absolutePath)) { logLine(it) }
                if (!pull.ok || !localFile.exists() || localFile.length() == 0L) {
                    logLine("FAILED: adb pull of $remoteFile failed (exit ${pull.exitCode})")
                    toast("Pull failed — see log")
                    return@Thread
                }
                val sha = Fastboot.sha256(localFile)
                logLine("Pulled $part: ${localFile.length()} bytes sha256=$sha")
                val published = SunDownloads.publish(this, localFile, "pulls", "$part.img") { logLine(it) }
                if (published != null) {
                    toast("Pulled $part (${localFile.length()} bytes)")
                } else {
                    logLine("Pull OK but publish failed — private copy at ${localFile.absolutePath}")
                    toast("Pulled, publish failed — see log")
                }
            } finally {
                opFinished()
            }
        }.start()
    }

    // ---------- Fastboot tab ----------

    private fun buildFastbootTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val dev = UiStyle.card(this)
        dev.addView(UiStyle.sectionTitle(this, "Device"))
        dev.addView(UiStyle.queryButton(this, "Devices") { fbDevices() })
        dev.addView(UiStyle.queryButton(this, "Getvar all") { fbGetvar() })
        box.addView(dev)
        UiStyle.enter(dev)

        val flash = UiStyle.card(this)
        flash.addView(UiStyle.sectionTitle(this, "Flash"))
        fbPartInput = UiStyle.input(this, "partition (e.g. boot)")
        flash.addView(fbPartInput)
        fbFileText = UiStyle.bodyText(this, "No file picked.", dim = true)
        flash.addView(fbFileText)
        flash.addView(UiStyle.ghostButton(this, "Pick file") { pickFile(REQ_FB_FLASH_FILE) })
        flash.addView(UiStyle.dangerButton(this, "Flash") { fbFlash() })
        box.addView(flash)
        UiStyle.enter(flash, 60)

        val reboot = UiStyle.card(this)
        reboot.addView(UiStyle.sectionTitle(this, "Reboot"))
        reboot.addView(UiStyle.ghostButton(this, "Reboot") { fbRun(listOf("reboot")) })
        reboot.addView(UiStyle.ghostButton(this, "Reboot bootloader") { fbRun(listOf("reboot", "bootloader")) })
        reboot.addView(UiStyle.ghostButton(this, "Continue") { fbRun(listOf("continue")) })
        box.addView(reboot)
        UiStyle.enter(reboot, 120)
        return scroll
    }

    private fun fbRun(args: List<String>) {
        opStarted()
        Thread {
            try {
                Fastboot.run(this, args) { logLine(it) }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun fbDevices() {
        opStarted()
        Thread {
            try {
                val r = Fastboot.run(this, listOf("devices")) { logLine(it) }
                if (r.output.lines().none { it.contains("fastboot") }) {
                    logLine("no fastboot device answering")
                }
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun fbGetvar() {
        fbRun(listOf("getvar", "all"))
    }

    private fun fbFlash() {
        val part = fbPartInput.text.toString().trim()
        val file = fbFlashFile
        if (part.isEmpty()) { toast("Type a partition name"); return }
        if (file == null) { toast("Pick a file first"); return }
        AlertDialog.Builder(this)
            .setTitle("Flash $part?")
            .setMessage("Flash ${file.name} (${file.length()} bytes) to $part on the tablet?")
            .setPositiveButton("Flash") { _, _ ->
                fbRun(listOf("flash", part, file.absolutePath))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Firmware tab ----------

    private fun buildFirmwareTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val pick = UiStyle.card(this)
        pick.addView(UiStyle.sectionTitle(this, "PhoenixSuit / LiveSuit .img"))
        pick.addView(UiStyle.actionButton(this, "Pick .img file") { pickFile(REQ_FW_IMG) })
        fwInfoText = UiStyle.bodyText(this, "No file picked.", dim = true)
        pick.addView(fwInfoText)
        box.addView(pick)
        UiStyle.enter(pick)

        val entries = UiStyle.card(this)
        entries.addView(UiStyle.sectionTitle(this, "Inside the image"))
        fwEntriesBox = LinearLayout(this)
        fwEntriesBox.orientation = LinearLayout.VERTICAL
        entries.addView(fwEntriesBox)
        entries.addView(UiStyle.ghostButton(this, "Extract all") { fwExtractAll() })
        box.addView(entries)
        UiStyle.enter(entries, 60)
        return scroll
    }

    private fun parseFirmware(file: File) {
        opStarted()
        try {
            logLine("Firmware: ${file.name} (${file.length()} bytes)")
            if (ImageWty.looksLikeSparse(file)) {
                logLine("This is an Android sparse image (single partition), not a PhoenixSuit package.")
                runOnUiThread {
                    fwInfoText.text = "Android sparse image — not a PhoenixSuit package. Flash it with fastboot."
                    fwEntriesBox.removeAllViews()
                }
                fwImage = null
                return
            }
            if (!ImageWty.looksLikeImageWty(file)) {
                logLine("No IMAGEWTY magic — not a LiveSuit/PhoenixSuit package.")
                runOnUiThread {
                    fwInfoText.text = "Not a LiveSuit/PhoenixSuit .img (no IMAGEWTY header)."
                    fwEntriesBox.removeAllViews()
                }
                fwImage = null
                return
            }
            val image = ImageWty.parse(file) { logLine(it) }
            fwImage = image
            runOnUiThread {
                fwInfoText.text =
                    "Header 0x${image.headerVersion.toString(16)}  •  ${image.entries.size} files  •  " +
                        "USB ${image.usbVendorId.toString(16)}:${image.usbProductId.toString(16)}  •  " +
                        "hw 0x${image.hardwareId.toString(16)}  •  fw 0x${image.firmwareId.toString(16)}" +
                        if (image.encrypted) "  •  RC6 encrypted" else ""
                fwEntriesBox.removeAllViews()
                for (entry in image.entries) {
                    val b = UiStyle.ghostButton(
                        this,
                        "${entry.filename}  (${entry.originalLength} B)",
                    ) { fwExtract(entry) }
                    fwEntriesBox.addView(b)
                }
            }
            toast("Parsed ${image.entries.size} files")
        } catch (e: Exception) {
            logLine("Firmware parse failed: ${e.message}")
            runOnUiThread { fwInfoText.text = "Parse failed: ${e.message}" }
            fwImage = null
        } finally {
            opFinished()
        }
    }

    private fun fwExtract(entry: ImageWty.Entry) {
        val file = fwFile
        val image = fwImage
        if (file == null || image == null) { toast("Pick an .img first"); return }
        opStarted()
        Thread {
            try {
                val dir = File(cacheDir, "fw-extract").apply { mkdirs() }
                val out = File(dir, ImageWty.safeName(entry))
                ImageWty.extract(file, image, entry, out) { logLine(it) }
                val sha = Fastboot.sha256(out)
                logLine("${out.name}: ${out.length()} bytes sha256=$sha")
                val published = SunDownloads.publish(this, out, "firmware", out.name) { logLine(it) }
                if (published != null) toast("Extracted ${out.name}") else toast("Extract ok, publish failed — see log")
            } catch (e: Exception) {
                logLine("Extract failed: ${e.message}")
                toast("Extract failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun fwExtractAll() {
        val file = fwFile
        val image = fwImage
        if (file == null || image == null) { toast("Pick an .img first"); return }
        opStarted()
        Thread {
            try {
                var ok = 0
                for (entry in image.entries) {
                    try {
                        val dir = File(cacheDir, "fw-extract").apply { mkdirs() }
                        val out = File(dir, ImageWty.safeName(entry))
                        ImageWty.extract(file, image, entry, out) { logLine(it) }
                        SunDownloads.publish(this, out, "firmware", out.name) { logLine(it) }
                        ok++
                    } catch (e: Exception) {
                        logLine("Extract ${entry.filename} failed: ${e.message}")
                    }
                }
                logLine("Extract all: $ok/${image.entries.size} done")
                toast("Extracted $ok of ${image.entries.size}")
            } finally {
                opFinished()
            }
        }.start()
    }

    // ---------- SD Card tab (sdboot writer) ----------

    private fun fmtBytes(n: Long): String = when {
        n >= 1024L * 1024 * 1024 -> "%.2f GB".format(n / (1024.0 * 1024 * 1024))
        n >= 1024L * 1024 -> "%.1f MB".format(n / (1024.0 * 1024))
        n >= 1024L -> "%.1f KB".format(n / 1024.0)
        else -> "$n B"
    }

    private fun buildSdTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val img = UiStyle.card(this)
        img.addView(UiStyle.sectionTitle(this, "sdboot image"))
        sdImageText = UiStyle.bodyText(this, "No image picked.", dim = true)
        img.addView(sdImageText)
        img.addView(UiStyle.ghostButton(this, "Pick sdboot image") { pickFile(REQ_SDBOOT_FILE) })
        img.addView(UiStyle.bodyText(
            this,
            "Whole-card image (.img / .bin). boot0 is already at its offset inside the file — it writes raw from the start of the card.",
            dim = true,
        ))
        box.addView(img)
        UiStyle.enter(img)

        val target = UiStyle.card(this)
        target.addView(UiStyle.sectionTitle(this, "Target card"))
        target.addView(UiStyle.queryButton(this, "Find cards") { sdFindCards() })
        sdCardsBox = LinearLayout(this)
        sdCardsBox.orientation = LinearLayout.VERTICAL
        target.addView(sdCardsBox)
        sdTargetText = UiStyle.bodyText(this, "No card picked.", dim = true)
        target.addView(sdTargetText)
        target.addView(UiStyle.bodyText(
            this,
            "SD slot and USB reader cards are listed. Internal storage is never listed.",
            dim = true,
        ))
        sdReportText = UiStyle.bodyText(this, "", dim = true)
        sdReportText.typeface = android.graphics.Typeface.MONOSPACE
        sdReportText.textSize = 11f
        sdReportText.setTextIsSelectable(true)
        target.addView(sdReportText)
        target.addView(UiStyle.ghostButton(this, "Copy scan report") {
            if (sdLastReport.isEmpty()) {
                toast("Run Find cards first")
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SunFlasher scan report", sdLastReport))
                toast("Scan report copied")
            }
        })
        box.addView(target)
        UiStyle.enter(target, 60)

        val write = UiStyle.card(this)
        write.addView(UiStyle.sectionTitle(this, "Write"))
        sdBar = UiStyle.BarView(this)
        sdBar.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiStyle.dp(this, 10f),
        ).apply {
            topMargin = UiStyle.dp(this@MainActivity, 6f)
            bottomMargin = UiStyle.dp(this@MainActivity, 6f)
        }
        sdBar.fraction = 0f
        write.addView(sdBar)
        sdStatusText = UiStyle.bodyText(this, "Pick an image and a card first.", dim = true)
        write.addView(sdStatusText)
        write.addView(UiStyle.dangerButton(this, "Erase card + write sdboot") { sdConfirm() })
        write.addView(UiStyle.bodyText(
            this,
            "Everything on the card gets erased. After writing, the card is read back and hash-checked.",
            dim = true,
        ))
        box.addView(write)
        UiStyle.enter(write, 120)
        return scroll
    }

    private fun sdCardLabel(card: SdBoot.Card): String =
        "${card.path}  •  ${fmtBytes(card.sizeBytes)}  •  ${card.kind}" +
            "\nremovable flag: ${if (card.removable) "yes" else "no"}" +
            (card.mountedAt?.let { "\nmounted at $it" } ?: "") +
            (card.warning?.let { "\nwarning: $it" } ?: "") +
            if (card.model.isNotEmpty()) "\n${card.model}" else ""

    private fun sdFindCards() {
        if (sdWriting) { toast("Write in progress"); return }
        opStarted()
        Thread {
            try {
                // Temp root may have been gained after app start —
                // re-check instead of trusting the startup probe.
                // Either way the scan runs: it reports root failure
                // itself, with evidence, instead of a bare "no card".
                if (!rootOk) checkRoot()
                logLine("sdboot: scanning for cards")
                val scan = SdBoot.scan { logLine(it) }
                if (scan.rootOk) rootOk = true
                sdCards = scan.cards
                sdLastReport = scan.report
                if (sdSelected != null && scan.cards.none { it.name == sdSelected!!.name }) {
                    sdSelected = null
                }
                runOnUiThread {
                    sdCardsBox.removeAllViews()
                    when {
                        scan.suError != null -> sdCardsBox.addView(UiStyle.bodyText(
                            this,
                            "Root failed, so the scan never ran. Grant SunFlasher root " +
                                "in Magisk/KernelSU, then Find cards again. " +
                                "This does not mean no card is inserted.",
                            dim = false,
                        ))
                        !scan.rootOk -> sdCardsBox.addView(UiStyle.bodyText(
                            this,
                            "Scan ran without root, so it may be blind. " +
                                "Grant SunFlasher root, then Find cards again.",
                            dim = false,
                        ))
                        scan.cards.isEmpty() -> sdCardsBox.addView(UiStyle.bodyText(
                            this,
                            "No card listed. The scan report below says what was " +
                                "seen and why — copy it and send it if the card is in.",
                            dim = true,
                        ))
                    }
                    for (card in scan.cards) {
                        sdCardsBox.addView(
                            UiStyle.ghostButton(this, sdCardLabel(card)) { sdPickCard(card) }
                        )
                    }
                    if (scan.cards.isEmpty()) {
                        sdTargetText.text = "No card picked."
                    } else if (sdSelected == null) {
                        sdTargetText.text = "Tap a card above to pick it."
                    }
                    sdReportText.text = scan.report
                }
                toast(
                    when {
                        scan.suError != null -> "Root failed — see scan report"
                        !scan.rootOk -> "No root — scan incomplete"
                        scan.cards.isEmpty() -> "No card listed — see scan report"
                        else -> "${scan.cards.size} card(s) found — tap one"
                    }
                )
            } catch (e: Exception) {
                logLine("sdboot scan failed: ${e.message}")
                sdLastReport = "SunFlasher card scan report\nSCAN CRASHED: ${e.message}"
                runOnUiThread { sdReportText.text = sdLastReport }
                toast("Scan failed — see log")
            } finally {
                opFinished()
            }
        }.start()
    }

    private fun sdPickCard(card: SdBoot.Card) {
        sdSelected = card
        logLine("sdboot: target picked — ${card.path} ${card.sizeBytes} bytes (${card.kind}) ${card.model}".trim())
        sdTargetText.text = "Target: " + sdCardLabel(card)
        sdStatusText.text = "Card picked. Ready to write when the image is set."
    }

    /**
     * Strong confirm: full details up front, and the erase button
     * only fires on a long-press (hold), never a stray tap.
     */
    private fun sdConfirm() {
        if (sdWriting) { toast("Write in progress"); return }
        val image = sdImage
        if (image == null) { toast("Pick an sdboot image first"); return }
        val card = sdSelected
        if (card == null) { toast("Find cards and tap the target first"); return }
        if (!rootOk) { toast("Needs root on this phone"); return }
        if (image.length() > card.sizeBytes) {
            logLine("sdboot: image ${image.length()} bytes is bigger than card ${card.sizeBytes} bytes — not writing")
            toast("Image is bigger than the card")
            sdStatusText.text = "Image (${fmtBytes(image.length())}) is bigger than the card (${fmtBytes(card.sizeBytes)}). Use a bigger card."
            return
        }
        val msg = "Image: ${image.name} (${fmtBytes(image.length())})\n" +
            "Card: ${card.path} (${fmtBytes(card.sizeBytes)}, ${card.kind}, " +
            "removable flag ${if (card.removable) "yes" else "no"})" +
            (card.mountedAt?.let { "\nMounted at $it — it will be unmounted first." } ?: "") +
            (card.warning?.let { "\nWarning: $it." } ?: "") +
            (if (card.model.isNotEmpty()) "\n${card.model}" else "") +
            "\n\nEverything on this card gets erased. There is no undo.\n\nHold the ERASE + WRITE button to start."
        val dlg = AlertDialog.Builder(this)
            .setTitle("Erase this card?")
            .setMessage(msg)
            .setPositiveButton("Hold: erase + write", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()
        val btn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        btn.setOnClickListener { toast("Hold the button to confirm") }
        btn.setOnLongClickListener {
            dlg.dismiss()
            sdWrite(image, card)
            true
        }
    }

    private fun sdWrite(image: File, picked: SdBoot.Card) {
        if (sdWriting) return
        sdWriting = true
        opStarted()
        runOnUiThread {
            sdBar.fraction = 0f
            sdStatusText.text = "Checking the card one more time…"
        }
        Thread {
            try {
                // Re-scan right before the destructive step: the
                // card must still be there, still listed (so still
                // not internal storage), and still the same size.
                logLine("sdboot: re-checking target before write")
                val scan = SdBoot.scan { logLine(it) }
                val card = scan.cards.firstOrNull { it.name == picked.name }
                if (card == null) {
                    logLine("sdboot: ${picked.path} is no longer listed as a card — stopping, nothing written")
                    runOnUiThread { sdStatusText.text = "Card changed or vanished. Nothing written. Find cards again." }
                    toast("Card changed — nothing written")
                    return@Thread
                }
                if (card.sizeBytes != picked.sizeBytes) {
                    logLine("sdboot: card size changed (${picked.sizeBytes} -> ${card.sizeBytes}) — stopping, nothing written")
                    runOnUiThread { sdStatusText.text = "Card size changed. Nothing written. Find cards again." }
                    toast("Card changed — nothing written")
                    return@Thread
                }
                if (image.length() > card.sizeBytes) {
                    logLine("sdboot: image bigger than card — stopping, nothing written")
                    runOnUiThread { sdStatusText.text = "Image is bigger than the card. Nothing written." }
                    toast("Image bigger than card")
                    return@Thread
                }

                runOnUiThread { sdStatusText.text = "Unmounting the card…" }
                if (!SdBoot.unmountAll(card) { logLine(it) }) {
                    runOnUiThread {
                        sdStatusText.text = "Could not unmount the card. Nothing written. Eject it in Settings > Storage, then retry."
                    }
                    toast("Unmount failed — nothing written")
                    return@Thread
                }

                val startedMs = System.currentTimeMillis()
                var lastUiMs = 0L
                runOnUiThread { sdStatusText.text = "Writing…" }
                val written = try {
                    SdBoot.writeImage(image, card, { logLine(it) }) { done, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 200 || done == total) {
                            lastUiMs = now
                            val secs = maxOf(1L, now - startedMs) / 1000.0
                            val speed = done / secs
                            runOnUiThread {
                                sdBar.fraction = if (total > 0) done.toFloat() / total else 0f
                                sdStatusText.text =
                                    "Writing ${fmtBytes(done)} / ${fmtBytes(total)}" +
                                        "  •  ${if (total > 0) done * 100 / total else 0}%" +
                                        "  •  ${fmtBytes(speed.toLong())}/s"
                            }
                        }
                    }
                } catch (e: Exception) {
                    logLine("sdboot write FAILED: ${e.message}")
                    logLine("The card may be half-written and will not boot. Fix the cause and re-run the write.")
                    runOnUiThread {
                        sdStatusText.text = "Write failed partway. The card may be half-written — re-run the write. See log."
                    }
                    toast("Write failed — see log")
                    return@Thread
                }
                val writeSecs = maxOf(1L, System.currentTimeMillis() - startedMs) / 1000.0
                logLine("sdboot: wrote $written bytes in ${"%.1f".format(writeSecs)}s (${fmtBytes((written / writeSecs).toLong())}/s)")

                runOnUiThread {
                    sdBar.fraction = 1f
                    sdStatusText.text = "Written. Reading back to verify…"
                }
                val ok = SdBoot.verify(this, image, card) { logLine(it) }
                if (ok) {
                    logLine("sdboot: DONE — ${image.name} is on ${card.path}, hash verified")
                    logLine("Pull the card and re-insert it (or reboot) so Android sees the new layout. Then it can boot the tablet.")
                    runOnUiThread {
                        sdStatusText.text = "Done. Hash verified — the card holds the image. Pull and re-insert the card before use."
                    }
                    toast("sdboot written + verified")
                } else {
                    runOnUiThread {
                        sdStatusText.text = "Verify FAILED. The card does not match the image — re-run the write. See log."
                    }
                    toast("Verify failed — re-run write")
                }
            } catch (e: Exception) {
                logLine("sdboot failed: ${e.message}")
                runOnUiThread { sdStatusText.text = "Failed: ${e.message}. See log." }
                toast("sdboot failed — see log")
            } finally {
                sdWriting = false
                opFinished()
            }
        }.start()
    }

    // ---------- More tab ----------

    private fun buildMoreTab(): ScrollView {
        val (scroll, box) = pageScroll()

        val settings = UiStyle.card(this)
        settings.addView(UiStyle.sectionTitle(this, "Settings"))
        val animCheck = CheckBox(this)
        animCheck.text = "Animations"
        animCheck.typeface = UiStyle.font(this)
        animCheck.textSize = 14f
        animCheck.setTextColor(UiStyle.TEXT)
        animCheck.minHeight = UiStyle.dp(this, 48f)
        animCheck.isChecked = UiStyle.animationsEnabled
        animCheck.setOnCheckedChangeListener { _, checked ->
            UiStyle.animationsEnabled = checked
            prefs().edit().putBoolean("animations", checked).apply()
            UiStyle.refreshBgAnim()
            if (!checked) UiStyle.stopLedPulse(felStatusLed)
            logLine("animations ${if (checked) "on" else "off"}")
        }
        settings.addView(animCheck)
        val screenCheck = CheckBox(this)
        screenCheck.text = "Keep screen on"
        screenCheck.typeface = UiStyle.font(this)
        screenCheck.textSize = 14f
        screenCheck.setTextColor(UiStyle.TEXT)
        screenCheck.minHeight = UiStyle.dp(this, 48f)
        screenCheck.isChecked = prefs().getBoolean("keepScreenOn", false)
        screenCheck.setOnCheckedChangeListener { _, checked ->
            prefs().edit().putBoolean("keepScreenOn", checked).apply()
            if (checked) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        settings.addView(screenCheck)
        val curTheme = prefs().getString("theme", "graphite") ?: "graphite"
        settings.addView(UiStyle.ghostButton(this, "Theme: ${UiStyle.themeLabel(curTheme)}") {
            val labels = UiStyle.THEMES.map { UiStyle.themeLabel(it) }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Theme")
                .setItems(labels) { _, which ->
                    val next = UiStyle.THEMES[which]
                    prefs().edit().putString("theme", next).apply()
                    logLine("theme -> $next (restarting UI)")
                    recreate()
                }
                .show()
        })
        box.addView(settings)
        UiStyle.enter(settings)

        val tools = UiStyle.card(this)
        tools.addView(UiStyle.sectionTitle(this, "Tools"))
        tools.addView(UiStyle.queryButton(this, "Check root") {
            Thread { checkRoot() }.start()
        })
        tools.addView(UiStyle.ghostButton(this, "Reinstall binaries") {
            opStarted()
            Thread {
                try {
                    Fastboot.install(this)?.let { logLine(it) } ?: logLine("fastboot ready")
                    Adb.install(this)?.let { logLine(it) } ?: logLine("adb ready")
                    RootUsb.install(this)?.let { logLine(it) } ?: logLine("rootusb ready")
                } finally {
                    opFinished()
                }
            }.start()
        })
        box.addView(tools)
        UiStyle.enter(tools, 60)

        val logCard = UiStyle.card(this)
        logCard.addView(UiStyle.sectionTitle(this, "Log"))
        logCard.addView(UiStyle.ghostButton(this, "Copy log") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("SunFlasher log", logLines.joinToString("\n")))
            toast("Log copied")
        })
        logCard.addView(UiStyle.ghostButton(this, "Save log") {
            opStarted()
            Thread {
                try {
                    val dir = File(cacheDir, "logs").apply { mkdirs() }
                    val name = "sunflasher-${System.currentTimeMillis()}.log"
                    val f = File(dir, name)
                    f.writeText(logLines.joinToString("\n"))
                    val published = SunDownloads.publish(this, f, "logs", name) { logLine(it) }
                    if (published != null) toast("Log saved") else toast("Save failed — see log")
                } finally {
                    opFinished()
                }
            }.start()
        })
        logCard.addView(UiStyle.ghostButton(this, "Clear log") {
            logLines.clear()
            logText.text = ""
        })
        box.addView(logCard)
        UiStyle.enter(logCard, 120)

        val credits = UiStyle.card(this)
        credits.addView(UiStyle.sectionTitle(this, "Credits"))
        val link = TextView(this)
        link.text = "github.com/crabcakes97"
        link.typeface = UiStyle.font(this)
        link.textSize = 14f
        link.setTextColor(UiStyle.CYAN)
        link.minHeight = UiStyle.dp(this, 48f)
        link.gravity = Gravity.CENTER_VERTICAL
        link.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/crabcakes97")))
        }
        credits.addView(link)
        credits.addView(UiStyle.bodyText(this, "Made with love by crabcakes97"))
        credits.addView(UiStyle.bodyText(
            this,
            "FEL: sunxi-tools (GPL-2.0). IMAGEWTY: awimage. adb/fastboot: AOSP.",
            dim = true,
        ))
        box.addView(credits)
        UiStyle.enter(credits, 180)

        val about = UiStyle.card(this)
        about.addView(UiStyle.sectionTitle(this, "About"))
        about.addView(UiStyle.bodyText(
            this,
            "SunFlasher $APP_VERSION — Allwinner FEL / ADB / fastboot / firmware / sdboot.",
            dim = true,
        ))
        box.addView(about)
        UiStyle.enter(about, 240)
        return scroll
    }
}
