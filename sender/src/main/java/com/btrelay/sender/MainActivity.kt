package com.btrelay.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Minimal, crash-proof, TV-remote-friendly Activity for Android TV / projectors (incl. Hi3751V350).
 * Uses high-contrast StateListDrawable focus borders so D-pad navigation is unmistakably visible.
 */
class MainActivity : Activity() {
    companion object {
        private const val REQ_PERMS = 101
        private const val REQ_PROJECTION = 102
        private const val CRASH_FILE = "last_crash.txt"
    }

    private lateinit var statusView: TextView
    private lateinit var metricsView: TextView
    private lateinit var diagView: TextView
    private lateinit var targetInput: EditText
    private lateinit var toggleBtn: Button
    private lateinit var submixBtn: Button
    private lateinit var testToneBtn: Button
    private lateinit var micBtn: Button
    private lateinit var batteryBtn: Button
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoHideScheduled = false
    private var autoStartAttempted = false
    private var lastRenderedRunning: Boolean? = null
    private var pendingPermAction: String = SenderService.ACTION_START

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLogger()
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        showPreviousCrashIfAny()
        showHardwareDiagnostics()
        render(SenderService.snapshot)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Wait until the Activity actually owns window focus before launching MediaProjection;
        // Android TV/projector SystemUI cancels dialogs launched too early during startup.
        if (hasFocus && !autoStartAttempted && !SenderService.snapshot.running && !hasSavedCrash()) {
            autoStartAttempted = true
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && hasWindowFocus() && !SenderService.snapshot.running) {
                    beginStartFlow(SenderService.ACTION_START_SUBMIX)
                }
            }, 350L)
        }
    }

    override fun onStart() {
        super.onStart()
        SenderService.listener = { snap ->
            runOnUiThread { render(snap) }
        }
        render(SenderService.snapshot)
    }

    override fun onStop() {
        SenderService.listener = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                crashFile().writeText(
                    "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.MANUFACTURER} ${Build.MODEL}\n\n$sw"
                )
            }
            prev?.uncaughtException(Thread.currentThread(), throwable)
        }
    }

    private fun crashFile(): File = File(getExternalFilesDir(null) ?: filesDir, CRASH_FILE)

    private fun hasSavedCrash(): Boolean =
        runCatching { crashFile().exists() && crashFile().length() > 0L }.getOrDefault(false)

    private fun showPreviousCrashIfAny() {
        runCatching {
            val file = crashFile()
            if (file.exists() && file.length() > 0L) {
                val txt = file.readText().take(1200)
                diagView.text = "Previous error (auto-start paused):\n$txt"
                diagView.setTextColor(Color.parseColor("#FBBF24"))
                file.delete()
            }
        }
    }

    private fun buildUi(): ScrollView {
        val pad = dp(24)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
            isFillViewport = true
            isFocusable = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            isFocusable = false
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "BtRelay Projector Sender v1.2.1"
            setTextColor(Color.parseColor("#FFFFFF"))
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            setPadding(0, 0, 0, dp(4))
        })

        root.addView(TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • ${Build.TYPE}\nAuto-sends full stereo to Host (UDP :5004) for Virtual 5.1 / 7.1 splitting"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(10))
        })

        statusView = TextView(this).apply {
            text = "Idle"
            setTextColor(Color.parseColor("#38BDF8"))
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(statusView)

        metricsView = TextView(this).apply {
            text = "IP: ${SenderService.getLocalIpv4()}"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(metricsView)

        diagView = TextView(this).apply {
            text = "Use remote Up/Down + OK (or mouse) to control."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(diagView)

        submixBtn = makeTvButton("AUTO INTERNAL AUDIO (SUBMIX / NO DIALOG)", "#059669", "#34D399") {
            if (SenderService.snapshot.running && SenderService.snapshot.status.contains("REMOTE_SUBMIX")) {
                stopSender()
            } else {
                beginStartFlow(SenderService.ACTION_START_SUBMIX)
            }
        }
        submixBtn.id = View.generateViewId()
        root.addView(submixBtn, btnParams(8))

        toggleBtn = makeTvButton("START PROJECTOR AUDIO (MEDIAPROJECTION)", "#0284C7", "#38BDF8") {
            if (SenderService.snapshot.running) {
                stopSender()
            } else {
                beginStartFlow(SenderService.ACTION_START)
            }
        }
        toggleBtn.id = View.generateViewId()
        root.addView(toggleBtn, btnParams(8))

        testToneBtn = makeTvButton("SEND TEST TONE (CHECK WIFI)", "#1E293B", "#334155") {
            if (SenderService.snapshot.running && SenderService.snapshot.status.contains("Test Tone")) {
                stopSender()
            } else {
                startTestTone()
            }
        }
        testToneBtn.id = View.generateViewId()
        root.addView(testToneBtn, btnParams(8))

        micBtn = makeTvButton("CAPTURE VIA MIC (FALLBACK)", "#1E293B", "#334155") {
            if (SenderService.snapshot.running && SenderService.snapshot.status.contains("MIC")) {
                stopSender()
            } else {
                beginStartFlow(SenderService.ACTION_START_MIC)
            }
        }
        micBtn.id = View.generateViewId()
        root.addView(micBtn, btnParams(8))

        batteryBtn = makeTvButton("ALLOW BACKGROUND (DISABLE BATTERY OPT)", "#1E293B", "#334155") {
            requestIgnoreBatteryOptimizations()
        }
        batteryBtn.id = View.generateViewId()
        root.addView(batteryBtn, btnParams(10))

        val savedIp = runCatching {
            getSharedPreferences(SenderService.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(SenderService.PREF_LAST_HOST_IP, "")
                .orEmpty()
        }.getOrDefault("")
        targetInput = EditText(this).apply {
            id = View.generateViewId()
            hint = "Optional Host IP (blank = auto-detect Host on Wi-Fi)"
            setText(savedIp)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            isSingleLine = true
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = tvInputBg()
        }
        root.addView(
            targetInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // Explicit D-pad focus chain so projector remotes always step cleanly between controls.
        submixBtn.nextFocusDownId = toggleBtn.id
        toggleBtn.nextFocusUpId = submixBtn.id
        toggleBtn.nextFocusDownId = testToneBtn.id
        testToneBtn.nextFocusUpId = toggleBtn.id
        testToneBtn.nextFocusDownId = micBtn.id
        micBtn.nextFocusUpId = testToneBtn.id
        micBtn.nextFocusDownId = batteryBtn.id
        batteryBtn.nextFocusUpId = micBtn.id
        batteryBtn.nextFocusDownId = targetInput.id
        targetInput.nextFocusUpId = batteryBtn.id

        submixBtn.requestFocus()
        return scroll
    }

    private fun makeTvButton(label: String, normalHex: String, focusedHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = tvButtonBg(normalHex, focusedHex)
            setOnClickListener { onClick() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        keyCode == KeyEvent.KEYCODE_ENTER ||
                        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun btnParams(bottomMarginDp: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
            bottomMargin = dp(bottomMarginDp)
        }

    private fun tvButtonBg(normalHex: String, focusedHex: String): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor(focusedHex))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(3), Color.parseColor("#FDE047")) // bright yellow TV focus ring
        }
        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#0EA5E9"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(3), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor(normalHex))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#475569"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun tvInputBg(): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor("#1E293B"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(3), Color.parseColor("#FDE047"))
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor("#161F2E"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#334155"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun showHardwareDiagnostics() {
        if (hasSavedCrash()) return
        val inputsDesc = runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.joinToString(",") {
                    when (it.type) {
                        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "SUBMIX"
                        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "MIC"
                        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE"
                        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "SPDIF"
                        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI"
                        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
                        else -> "T${it.type}"
                    }
                }.orEmpty().ifBlank { "none" }
        }.getOrDefault("err")

        val mpComp = runCatching {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            mpm?.createScreenCaptureIntent()?.resolveActivity(packageManager)?.flattenToShortString() ?: "MISSING"
        }.getOrDefault("err")

        val appOp = runCatching {
            val aom = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            @Suppress("DEPRECATION")
            val mode = aom?.checkOpNoThrow("android:project_media", Process.myUid(), packageName)
            when (mode) {
                AppOpsManager.MODE_ALLOWED -> "ALLOWED"
                AppOpsManager.MODE_IGNORED -> "IGNORED"
                AppOpsManager.MODE_ERRORED -> "ERRORED"
                else -> "DEFAULT($mode)"
            }
        }.getOrDefault("err")

        diagView.text = "Inputs: [$inputsDesc] • MP Dialog: $mpComp • PROJECT_MEDIA: $appOp"
        diagView.setTextColor(Color.parseColor("#94A3B8"))
    }

    private fun beginStartFlow(action: String) {
        pendingPermAction = action
        val needed = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            runCatching {
                requestPermissions(needed.toTypedArray(), REQ_PERMS)
            }.onFailure { e ->
                showError("Permission dialog failed: ${e.message}")
            }
            return
        }
        dispatchAction(action)
    }

    private fun dispatchAction(action: String) {
        when (action) {
            SenderService.ACTION_START_SUBMIX -> startServiceMode(SenderService.ACTION_START_SUBMIX)
            SenderService.ACTION_START_MIC -> startServiceMode(SenderService.ACTION_START_MIC)
            else -> launchProjectionPrompt()
        }
    }

    private fun startServiceMode(action: String) {
        autoHideScheduled = false
        runCatching {
            val svc = Intent(this, SenderService::class.java).apply {
                this.action = action
                putExtra(SenderService.EXTRA_TARGET, targetInput.text?.toString().orEmpty())
            }
            startForegroundService(svc)
        }.onFailure { e ->
            showError("Service start failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun launchProjectionPrompt() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm == null) {
                showError("MediaProjection unavailable. Try AUTO INTERNAL AUDIO (SUBMIX) or CAPTURE VIA MIC.")
                return
            }
            val intent = mpm.createScreenCaptureIntent()
            val comp = intent.resolveActivity(packageManager)?.flattenToShortString()
            if (comp == null) {
                showError("This ROM removed the MediaProjection dialog completely. Try AUTO INTERNAL AUDIO or MIC fallback.")
                return
            }
            statusView.text = "Requesting capture permission..."
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PROJECTION)
        } catch (e: Exception) {
            showError("Projector blocked MediaProjection (${e.javaClass.simpleName}: ${e.message}). Try SUBMIX / TEST TONE.")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                dispatchAction(pendingPermAction)
            } else {
                showError("RECORD_AUDIO permission denied.")
            }
        }
    }

    @Deprecated("Framework callback used to avoid AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                runCatching {
                    val svc = Intent(this, SenderService::class.java).apply {
                        action = SenderService.ACTION_START
                        putExtra(SenderService.EXTRA_RESULT_CODE, resultCode)
                        putExtra(SenderService.EXTRA_DATA, data)
                        putExtra(SenderService.EXTRA_TARGET, targetInput.text?.toString().orEmpty())
                    }
                    autoHideScheduled = false
                    startForegroundService(svc)
                }.onFailure { e ->
                    showError("Service start failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            } else {
                showError(
                    "Projector returned resultCode=$resultCode (MediaProjection dialog cancelled/unsupported on Hi3751V350).\n" +
                        "Fix via ADB: adb shell appops set $packageName PROJECT_MEDIA allow\n" +
                        "Press OK on 'SEND TEST TONE' to verify Wi-Fi streaming now."
                )
                testToneBtn.requestFocus()
            }
        }
    }

    private fun startTestTone() {
        autoHideScheduled = false
        runCatching {
            val svc = Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_START_TONE
                putExtra(SenderService.EXTRA_TARGET, targetInput.text?.toString().orEmpty())
            }
            startForegroundService(svc)
            diagView.text = "Sending 440/554 Hz test tone. Open BtRelay -> Receiver on your phone to join!"
            diagView.setTextColor(Color.parseColor("#34D399"))
        }.onFailure { e ->
            showError("Test tone error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stopSender() {
        autoHideScheduled = false
        runCatching {
            startService(Intent(this, SenderService::class.java).apply { action = SenderService.ACTION_STOP })
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            diagView.text = "Background already unrestricted."
            diagView.setTextColor(Color.parseColor("#34D399"))
            return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                .onFailure { e -> showError("Battery settings unavailable on this ROM: ${e.message}") }
        }
    }

    private fun showError(msg: String) {
        statusView.text = "Capture unavailable"
        statusView.setTextColor(Color.parseColor("#F87171"))
        diagView.text = msg
        diagView.setTextColor(Color.parseColor("#FBBF24"))
    }

    private fun render(snap: SenderService.Snapshot) {
        statusView.text = if (snap.running && !snap.status.startsWith("LIVE")) "LIVE: ${snap.status}" else snap.status
        statusView.setTextColor(Color.parseColor(if (snap.running) "#34D399" else "#38BDF8"))
        val ip = if (snap.localIp.contains(".")) snap.localIp else SenderService.getLocalIpv4()
        metricsView.text = "Projector IP: $ip  •  Targets: ${snap.receivers}  •  ${snap.kbps} kbps  •  ${snap.packetsOut} tx\n${snap.targetInfo}"

        val isTone = snap.running && snap.status.contains("Test Tone")
        val isSubmix = snap.running && (snap.status.contains("REMOTE_SUBMIX") || snap.status.contains("Input:"))
        val isMic = snap.running && snap.status.contains("MIC")
        if (lastRenderedRunning != snap.running) {
            lastRenderedRunning = snap.running
            toggleBtn.text = if (snap.running) "STOP STREAMING" else "START PROJECTOR AUDIO (MEDIAPROJECTION)"
            toggleBtn.background = if (snap.running) tvButtonBg("#DC2626", "#F87171") else tvButtonBg("#0284C7", "#38BDF8")
        }
        submixBtn.text = if (isSubmix) "STOP INTERNAL AUDIO" else "AUTO INTERNAL AUDIO (SUBMIX / NO DIALOG)"
        micBtn.text = if (isMic) "STOP MIC FALLBACK" else "CAPTURE VIA MIC (FALLBACK)"
        testToneBtn.text = if (isTone) "STOP TEST TONE" else "SEND TEST TONE (CHECK WIFI)"

        // Show failure reasons in diagView if submix/capture stopped with an error.
        if (!snap.running && snap.status.startsWith("Submix blocked")) {
            diagView.text = "${snap.status}\nTry 'START PROJECTOR AUDIO' or 'CAPTURE VIA MIC', or share this line."
            diagView.setTextColor(Color.parseColor("#FBBF24"))
        }

        // Auto-hide only for real projector audio capture (keep screen open during test tone).
        if (snap.running && (snap.status.startsWith("LIVE —") || isSubmix) && !autoHideScheduled) {
            autoHideScheduled = true
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && SenderService.snapshot.running) {
                    runCatching { moveTaskToBack(true) }
                }
            }, 1500L)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
