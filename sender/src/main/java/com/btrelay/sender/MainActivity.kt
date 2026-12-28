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
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Minimal zero-dependency Activity navigable with both touch and Android TV / projector D-pad.
 */
class MainActivity : Activity() {
    companion object {
        private const val REQ_PERMS = 101
        private const val REQ_PROJECTION = 102
    }

    private lateinit var statusView: TextView
    private lateinit var metricsView: TextView
    private lateinit var targetInput: EditText
    private lateinit var toggleBtn: Button
    private lateinit var batteryBtn: Button
    private var autoStartTriggered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        render(SenderService.snapshot)
        // Automatically request permissions + audio capture as soon as the app opens
        // (no remote-control navigation needed on Android TV / projectors).
        if (savedInstanceState == null && !SenderService.snapshot.running) {
            autoStartTriggered = true
            beginStartFlow()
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
        super.onStop()
    }

    private fun buildUi(): LinearLayout {
        val pad = dp(28)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "BtRelay Projector Sender"
            setTextColor(Color.parseColor("#E6F1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(0, 0, 0, dp(4))
        })

        root.addView(TextView(this).apply {
            text = "Auto-starts on open • open BtRelay Receiver on phones to listen"
            setTextColor(Color.parseColor("#8CA0B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(18))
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
            setPadding(0, 0, 0, dp(18))
        }
        root.addView(metricsView)

        targetInput = EditText(this).apply {
            hint = "Optional target Host IP (blank = auto-discovery for all phones)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            isSingleLine = true
            isFocusable = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161F2E"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#2E4059"))
            }
        }
        root.addView(
            targetInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        )

        toggleBtn = Button(this).apply {
            text = "START STREAMING"
            setTextColor(Color.parseColor("#0B0F17"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
                bottomMargin = dp(12)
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
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        )

        toggleBtn.requestFocus()
        return root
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
            requestPermissions(needed.toTypedArray(), REQ_PERMS)
            return
        }
        launchProjectionPrompt()
    }

    private fun launchProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_PERMS) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                launchProjectionPrompt()
            } else {
                statusView.text = "RECORD_AUDIO permission denied."
            }
        }
    }

    @Deprecated("Framework callback used to avoid AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, SenderService::class.java).apply {
                    action = SenderService.ACTION_START
                    putExtra(SenderService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(SenderService.EXTRA_DATA, data)
                    putExtra(SenderService.EXTRA_TARGET, targetInput.text?.toString().orEmpty())
                }
                startForegroundService(svc)
                // Return to the projector home/video screen automatically once capture starts.
                moveTaskToBack(true)
            } else {
                statusView.text = "Capture permission cancelled. Tap START STREAMING to retry."
            }
        }
    }

    private fun stopSender() {
        startService(Intent(this, SenderService::class.java).apply { action = SenderService.ACTION_STOP })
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
        }
    }

    private fun render(snap: SenderService.Snapshot) {
        statusView.text = if (snap.running) "LIVE: ${snap.status}" else snap.status
        statusView.setTextColor(Color.parseColor(if (snap.running) "#34D399" else "#38BDF8"))
        val ip = if (snap.localIp.contains(".")) snap.localIp else SenderService.getLocalIpv4()
        metricsView.text = "IP: $ip  •  Receivers: ${snap.receivers}  •  ${snap.kbps} kbps  •  ${snap.packetsOut} tx\n${snap.targetInfo}"
        toggleBtn.text = if (snap.running) "STOP STREAMING" else "START STREAMING"
        toggleBtn.background = pillBg(if (snap.running) "#F87171" else "#38BDF8")
    }

    private fun pillBg(hex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(12).toFloat()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
