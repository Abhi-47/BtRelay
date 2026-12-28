package com.btrelay.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Minimal, crash-proof, zero-dependency Activity navigable with touch or Android TV/projector D-pad.
 * Captures any uncaught exception to app-private storage and displays it instead of silently closing.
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
    private lateinit var testToneBtn: Button
    private lateinit var batteryBtn: Button
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoHideScheduled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLogger()
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        showPreviousCrashIfAny()
        render(SenderService.snapshot)

        // Delay auto-start briefly so the window finishes attaching before launching system dialogs
        // (avoids immediate crashes on strict Android TV / projector ROMs).
        if (savedInstanceState == null && !SenderService.snapshot.running && !hasSavedCrash()) {
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && !SenderService.snapshot.running) {
                    beginStartFlow()
                }
            }, 450L)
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
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val file = File(getExternalFilesDir(null) ?: filesDir, CRASH_FILE)
                file.writeText("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.MANUFACTURER} ${Build.MODEL}\n\n$sw")
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun crashFile(): File = File(getExternalFilesDir(null) ?: filesDir, CRASH_FILE)

    private fun hasSavedCrash(): Boolean = runCatching { crashFile().exists() && crashFile().length() > 0L }.getOrDefault(false)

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
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "BtRelay Projector Sender v1.0.8"
            setTextColor(Color.parseColor("#E6F1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(0, 0, 0, dp(4))
        })

        root.addView(TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
            setTextColor(Color.parseColor("#8CA0B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(14))
        })

        statusView = TextView(this).apply {
            text = "Idle"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(statusView)

        metricsView = TextView(this).apply {
            text = "IP: ${SenderService.getLocalIpv4()}"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(metricsView)

        diagView = TextView(this).apply {
            text = "Auto-starts audio capture • open BtRelay Receiver on phones (same Wi-Fi)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(14))
        }
        root.addView(diagView)

        targetInput = EditText(this).apply {
            hint = "Optional target Host IP (blank = auto-discovery)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            isSingleLine = true
            isFocusable = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161F2E"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#2E4059"))
            }
        }
        root.addView(
            targetInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        toggleBtn = Button(this).apply {
            text = "START PROJECTOR AUDIO"
            setTextColor(Color.parseColor("#0B0F17"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isFocusable = true
            background = pillBg("#38BDF8")
            setOnClickListener {
                if (SenderService.snapshot.running) {
                    stopSender()
                } else {
                    beginStartFlow()
                }
            }
        }
        root.addView(
            toggleBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(10)
            }
        )

        testToneBtn = Button(this).apply {
            text = "SEND TEST TONE (CHECK WIFI)"
            setTextColor(Color.parseColor("#E6F1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isFocusable = true
            background = pillBg("#1E293B")
            setOnClickListener { startTestTone() }
        }
        root.addView(
            testToneBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(10)
            }
        )

        batteryBtn = Button(this).apply {
            text = "ALLOW BACKGROUND (DISABLE BATTERY OPT)"
            setTextColor(Color.parseColor("#E6F1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isFocusable = true
            background = pillBg("#1E293B")
            setOnClickListener { requestIgnoreBatteryOptimizations() }
        }
        root.addView(
            batteryBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
        )

        toggleBtn.requestFocus()
        return scroll
    }

    private fun beginStartFlow() {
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
        launchProjectionPrompt()
    }

    private fun launchProjectionPrompt() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm == null) {
                showError("MediaProjection service unavailable on this projector.")
                return
            }
            statusView.text = "Waiting for audio capture permission..."
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
        } catch (e: Exception) {
            showError("Projector does not support MediaProjection dialog: ${e.javaClass.simpleName}: ${e.message}. Try 'SEND TEST TONE' to verify Wi-Fi.")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                launchProjectionPrompt()
            } else {
                showError("RECORD_AUDIO permission denied. Tap START PROJECTOR AUDIO to retry.")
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
                    showError("Failed to start sender service: ${e.javaClass.simpleName}: ${e.message}")
                }
            } else {
                showError("Capture permission cancelled or unsupported. Tap START PROJECTOR AUDIO to retry.")
            }
        }
    }

    private fun startTestTone() {
        runCatching {
            val svc = Intent(this, SenderService::class.java).apply {
                action = SenderService.ACTION_START_TONE
                putExtra(SenderService.EXTRA_TARGET, targetInput.text?.toString().orEmpty())
            }
            startForegroundService(svc)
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
            statusView.text = "Background already unrestricted."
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
        statusView.text = "Error"
        statusView.setTextColor(Color.parseColor("#F87171"))
        diagView.text = msg
        diagView.setTextColor(Color.parseColor("#FBBF24"))
    }

    private fun render(snap: SenderService.Snapshot) {
        statusView.text = if (snap.running) "LIVE: ${snap.status}" else snap.status
        statusView.setTextColor(Color.parseColor(if (snap.running) "#34D399" else "#38BDF8"))
        val ip = if (snap.localIp.contains(".")) snap.localIp else SenderService.getLocalIpv4()
        metricsView.text = "IP: $ip  •  Receivers: ${snap.receivers}  •  ${snap.kbps} kbps  •  ${snap.packetsOut} tx\n${snap.targetInfo}"
        toggleBtn.text = if (snap.running) "STOP STREAMING" else "START PROJECTOR AUDIO"
        toggleBtn.background = pillBg(if (snap.running) "#F87171" else "#38BDF8")

        // Only minimize after capture is confirmed LIVE (never hide error screens).
        if (snap.running && snap.status.startsWith("LIVE") && !autoHideScheduled) {
            autoHideScheduled = true
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && SenderService.snapshot.running) {
                    runCatching { moveTaskToBack(true) }
                }
            }, 1500L)
        }
    }

    private fun pillBg(hex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(12).toFloat()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
