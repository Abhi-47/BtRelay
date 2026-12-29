package com.btrelay.sender

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Ultra-lightweight, zero-bloat, D-pad-friendly TV Home Launcher (~6-10 MB RAM, no background services,
 * no ads, zero animations overhead). Built for low-RAM projectors like Hi3751V350 (1 GB RAM).
 */
class TvHomeActivity : Activity() {

    private data class AppEntry(
        val label: String,
        val pkg: String,
        val className: String,
        val icon: Drawable?,
        val priority: Int
    )

    private lateinit var btRelayPill: TextView
    private lateinit var metaView: TextView
    private lateinit var appsGrid: GridLayout
    private val handler = Handler(Looper.getMainLooper())
    private var lastAppsSignature: String = ""

    private val statusRefresher = object : Runnable {
        override fun run() {
            updateStatusHeader()
            handler.postDelayed(this, 3000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        loadApps(force = true)
        updateStatusHeader()
    }

    override fun onResume() {
        super.onResume()
        loadApps(force = false)
        updateStatusHeader()
        handler.removeCallbacks(statusRefresher)
        handler.postDelayed(statusRefresher, 3000L)
    }

    override fun onPause() {
        handler.removeCallbacks(statusRefresher)
        super.onPause()
    }

    override fun onBackPressed() {
        // Home screen ignores Back so users never accidentally leave the launcher.
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#070B12"))
            isFillViewport = true
            isFocusable = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            isFocusable = false
        }
        scroll.addView(root)

        // Top header: Clock + Status pill
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clock = TextClock(this).apply {
            format12Hour = "h:mm a"
            format24Hour = "HH:mm"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
        }
        metaView = TextView(this).apply {
            text = "IP: ${SenderService.getLocalIpv4()}"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        leftCol.addView(clock)
        leftCol.addView(metaView)

        btRelayPill = TextView(this).apply {
            text = "BtRelay: checking..."
            setTextColor(Color.parseColor("#38BDF8"))
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111B2B"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.parseColor("#1E3A5F"))
            }
            isFocusable = true
            setOnClickListener {
                safeStart(Intent(this@TvHomeActivity, MainActivity::class.java))
            }
            setOnFocusChangeListener { v, focused ->
                v.scaleX = if (focused) 1.05f else 1f
                v.scaleY = if (focused) 1.05f else 1f
            }
        }
        header.addView(leftCol)
        header.addView(btRelayPill)
        root.addView(header)

        // Quick action bar
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }
        val quickActions: List<Pair<String, () -> Unit>> = listOf(
            "HDMI / Source" to { openSource() },
            "Wi-Fi" to { safeStart(Intent(Settings.ACTION_WIFI_SETTINGS)) },
            "Bluetooth" to { safeStart(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            "Focus" to { openComponent("com.zhiying.settings", "com.zhiying.settings.dlpsetting.FocusActivity") },
            "Settings" to { safeStart(Intent(Settings.ACTION_SETTINGS)) },
            "Free RAM" to { trimRam() }
        )
        quickActions.forEachIndexed { idx, (label, action) ->
            val btn = makeQuickChip(label, action)
            val lp = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                if (idx < quickActions.lastIndex) rightMargin = dp(8)
            }
            quickRow.addView(btn, lp)
        }
        root.addView(quickRow)

        val appsHeader = TextView(this).apply {
            text = "Apps"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(2), 0, 0, dp(10))
        }
        root.addView(appsHeader)

        appsGrid = GridLayout(this).apply {
            columnCount = 5
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isFocusable = false
        }
        root.addView(appsGrid)
        return scroll
    }

    private fun makeQuickChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = tileBg("#121A26", "#1E2D45", 10)
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP && isOkKey(keyCode)) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { v, focused ->
                v.scaleX = if (focused) 1.04f else 1f
                v.scaleY = if (focused) 1.04f else 1f
            }
        }
    }

    private fun loadApps(force: Boolean) {
        val pm = packageManager
        val found = LinkedHashMap<String, AppEntry>()
        val hidden = setOf(
            "com.newlink.overseaslauncher",
            "com.newlink.nlprovision",
            "com.newlink.wtprovision",
            "com.zhiying.appstore",
            "com.tcl.movieark",
            "com.mobisystems.editor.office_registered",
            "com.newlink.isuperred.ijkplayerdemo",
            "com.newlink.autotest",
            "com.newlink.tvtestingtools",
            "com.zhiying.bluetoothmodelservice"
        )

        val candidates = ArrayList<ResolveInfo>()
        runCatching {
            val tvIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            candidates.addAll(pm.queryIntentActivities(tvIntent, 0))
        }
        runCatching {
            val stdIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            candidates.addAll(pm.queryIntentActivities(stdIntent, 0))
        }

        for (ri in candidates) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val cls = ri.activityInfo?.name ?: continue
            if (pkg in hidden || cls == TvHomeActivity::class.java.name) continue
            if (found.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
            val prio = when (pkg) {
                "org.videolan.vlc" -> 0
                "com.google.android.youtube.tv" -> 1
                "com.netflix.mediaclient" -> 2
                "com.yablio.sendfilestotv" -> 3
                "com.android.vending" -> 4
                "com.newlink.filemanager" -> 5
                "com.hisilicon.miracast" -> 6
                "com.newlink.cast" -> 7
                "com.btrelay.sender" -> 8
                else -> 20
            }
            found[pkg] = AppEntry(label, pkg, cls, icon, prio)
        }

        val sorted = found.values.sortedWith(compareBy<AppEntry> { it.priority }.thenBy { it.label.lowercase() })
        val sig = sorted.joinToString("|") { it.pkg }
        if (!force && sig == lastAppsSignature) return
        lastAppsSignature = sig

        appsGrid.removeAllViews()
        var firstTile: View? = null
        val colCount = 5
        val gap = dp(10)
        val screenWidth = resources.displayMetrics.widthPixels
        val tileWidth = ((screenWidth - dp(56) - gap * (colCount - 1)) / colCount).coerceAtLeast(dp(110))

        sorted.forEachIndexed { idx, entry ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(14), dp(10), dp(12))
                background = tileBg("#101722", "#1A2840", 14)
                isFocusable = true
                isClickable = true
                setOnClickListener { launchApp(entry) }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_UP && isOkKey(keyCode)) {
                        launchApp(entry)
                        true
                    } else {
                        false
                    }
                }
                setOnFocusChangeListener { v, focused ->
                    v.scaleX = if (focused) 1.06f else 1f
                    v.scaleY = if (focused) 1.06f else 1f
                }
            }
            val iconView = ImageView(this).apply {
                if (entry.icon != null) setImageDrawable(entry.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            val labelView = TextView(this).apply {
                text = entry.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0)
            }
            tile.addView(iconView)
            tile.addView(labelView)

            val lp = GridLayout.LayoutParams().apply {
                width = tileWidth
                height = dp(104)
                setMargins(0, 0, if ((idx + 1) % colCount == 0) 0 else gap, gap)
            }
            appsGrid.addView(tile, lp)
            if (firstTile == null) firstTile = tile
        }
        firstTile?.requestFocus()
    }

    private fun launchApp(entry: AppEntry) {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(entry.pkg, entry.className)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        if (!safeStart(intent)) {
            val fallback = packageManager.getLaunchIntentForPackage(entry.pkg)
            if (fallback != null) safeStart(fallback)
        }
    }

    private fun openSource() {
        if (!openComponent("com.zhiying.sourceui", "com.zhiying.sourceui.SourceUIActivity")) {
            safeStart(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openComponent(pkg: String, cls: String): Boolean {
        return runCatching {
            startActivity(
                Intent().setComponent(ComponentName(pkg, cls))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    private fun safeStart(intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun trimRam() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val before = readAvailRamMb(am)
        runCatching {
            val pkgs = listOf(
                "com.google.android.youtube.tv",
                "com.netflix.mediaclient",
                "com.android.vending",
                "com.hisilicon.higallery",
                "com.hisilicon.android.music"
            )
            pkgs.forEach { am.killBackgroundProcesses(it) }
        }
        val after = readAvailRamMb(am)
        updateStatusHeader()
        val freed = (after - before).coerceAtLeast(0L)
        Toast.makeText(this, "RAM optimized: ${after} MB free (+${freed} MB)", Toast.LENGTH_SHORT).show()
    }

    private fun readAvailRamMb(am: ActivityManager): Long {
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.availMem / (1024L * 1024L)
    }

    private fun updateStatusHeader() {
        val ip = SenderService.getLocalIpv4()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val freeMb = if (am != null) readAvailRamMb(am) else 0L
        metaView.text = "IP: $ip  •  RAM: $freeMb MB free"

        val statusLine = runCatching {
            val f = File("/data/local/tmp/btrelay_shell_status.txt")
            if (f.exists()) f.readText().trim() else ""
        }.getOrDefault("")

        val (pillText, pillColor) = when {
            statusLine.contains("PAUSED") -> "BtRelay: Projector Speaker" to "#FBBF24"
            statusLine.contains("host=searching") -> "BtRelay: Ready (No Host)" to "#38BDF8"
            statusLine.startsWith("LIVE") -> "BtRelay: Live to Host" to "#34D399"
            statusLine.contains("WAITING") -> "BtRelay: Waiting Wi-Fi" to "#FBBF24"
            else -> "BtRelay: Standby" to "#94A3B8"
        }
        btRelayPill.text = pillText
        btRelayPill.setTextColor(Color.parseColor(pillColor))
    }

    private fun tileBg(normalHex: String, focusedHex: String, radiusDp: Int): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor(focusedHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(3), Color.parseColor("#FDE047"))
        }
        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#0284C7"))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(3), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor(normalHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#1E293B"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun isOkKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
