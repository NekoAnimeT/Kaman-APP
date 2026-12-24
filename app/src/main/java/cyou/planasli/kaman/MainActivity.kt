package cyou.planasli.kaman

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.Activity

class MainActivity : Activity() {

    private lateinit var statusPill: TextView
    private lateinit var statusDot: View
    private lateinit var connectRing: View
    private lateinit var connectCircle: FrameLayout
    private lateinit var connectLabel: TextView
    private lateinit var serverName: TextView
    private lateinit var serverDetail: TextView
    private lateinit var linkInput: EditText
    private lateinit var statsText: TextView
    private var pulse: ObjectAnimator? = null
    private var currentStatus = TunnelStatus()
    private val handler = Handler(Looper.getMainLooper())

    private val prefs by lazy { getSharedPreferences("kaman", Context.MODE_PRIVATE) }

    companion object {
        private const val REQ_VPN = 1001
        private const val REQ_SCAN = 1002
        private const val REQ_NOTIFICATION = 1003
        private const val REQ_CAMERA = 1004
    }

    @Deprecated("framework result flow")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VPN -> {
                if (resultCode == RESULT_OK) startTunnel()
                else toast("برای اتصال، مجوز VPN لازم است")
            }
            REQ_SCAN -> {
                val contents = data?.getStringExtra(ScanActivity.EXTRA_RESULT)
                if (resultCode == RESULT_OK && !contents.isNullOrBlank()) {
                    linkInput.setText(contents.trim())
                    saveLink(showToast = true)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            launchScanner()
        } else if (requestCode == REQ_CAMERA) {
            toast("برای اسکن QR مجوز دوربین لازم است")
        }
    }

    private val statusListener: (TunnelStatus) -> Unit = { status ->
        runOnUiThread { render(status) }
    }

    private val statsTicker = object : Runnable {
        override fun run() {
            renderStats()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        setContentView(buildUi())

        val saved = prefs.getString("link", null)
        if (!saved.isNullOrBlank()) {
            linkInput.setText(saved)
            showServerCard(saved)
        }
        handleDeepLink(intent)
        Status.addListener(statusListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        handler.post(statsTicker)
        render(Status.current)
    }

    override fun onPause() {
        handler.removeCallbacks(statsTicker)
        super.onPause()
    }

    override fun onDestroy() {
        Status.removeListener(statusListener)
        pulse?.cancel()
        super.onDestroy()
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        if (data.startsWith("kaman://")) {
            linkInput.setText(data)
            saveLink(showToast = true)
        }
    }

    // --- actions ---

    private fun onConnectClicked() {
        when (currentStatus.state) {
            TunnelState.CONNECTED, TunnelState.CONNECTING, TunnelState.RECONNECTING -> {
                KamanVpnService.stop(this)
            }
            else -> {
                if (!saveLink(showToast = false)) return
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION
                    )
                }
                val prepare = VpnService.prepare(this)
                if (prepare != null) {
                    startActivityForResult(prepare, REQ_VPN)
                } else {
                    startTunnel()
                }
            }
        }
    }

    private fun startTunnel() {
        val link = prefs.getString("link", null)
        if (link.isNullOrBlank()) {
            toast("اول لینک سرور را ذخیره کن")
            return
        }
        KamanVpnService.start(this, link)
    }

    /** Validates and persists the link in the input. Returns success. */
    private fun saveLink(showToast: Boolean): Boolean {
        val text = linkInput.text.toString().trim()
        if (text.isEmpty()) {
            toast("لینک kaman:// را وارد کن")
            return false
        }
        return try {
            val parsed = KamanLink.parse(text)
            prefs.edit().putString("link", parsed.raw).apply()
            showServerCard(parsed.raw)
            if (showToast) toast("سرور «${parsed.name}» ذخیره شد")
            true
        } catch (e: Exception) {
            toast(e.message ?: "لینک معتبر نیست")
            false
        }
    }

    private fun showServerCard(raw: String) {
        try {
            val parsed = KamanLink.parse(raw)
            serverName.text = parsed.name
            serverDetail.text =
                "${parsed.server}:${parsed.port}  ·  IP تونل ${parsed.ip}  ·  DNS ${parsed.dns}"
        } catch (_: Exception) {
            serverName.text = "سرور نامعتبر"
            serverDetail.text = "لینک را دوباره بررسی کن"
        }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            toast("کلیپ‌بورد خالی است")
            return
        }
        linkInput.setText(text)
        saveLink(showToast = true)
    }

    private fun scanQr() {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        } else {
            launchScanner()
        }
    }

    private fun launchScanner() {
        startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN)
    }

    // --- rendering ---

    private fun render(status: TunnelStatus) {
        currentStatus = status
        val (label, ringColor, dotColor, pillText) = when (status.state) {
            TunnelState.CONNECTED -> Quad(
                "قطع اتصال", Color.rgb(22, 163, 74), Color.rgb(22, 163, 74),
                status.message.ifEmpty { "شما محافظت می‌شوید" }
            )
            TunnelState.CONNECTING -> Quad(
                "در حال اتصال…", Color.rgb(217, 119, 6), Color.rgb(217, 119, 6),
                status.message.ifEmpty { "در حال اتصال…" }
            )
            TunnelState.RECONNECTING -> Quad(
                "قطع اتصال", Color.rgb(217, 119, 6), Color.rgb(217, 119, 6),
                status.message.ifEmpty { "در حال وصل‌شدن دوباره…" }
            )
            TunnelState.ERROR -> Quad(
                "تلاش دوباره", Color.rgb(220, 38, 38), Color.rgb(220, 38, 38),
                status.message.ifEmpty { "خطا" }
            )
            TunnelState.DISCONNECTED -> Quad(
                "اتصال", Color.rgb(209, 209, 204), Color.rgb(163, 163, 163),
                "متصل نیستی"
            )
        }
        connectLabel.text = label
        statusPill.text = pillText
        statusDot.background = oval(dotColor)
        connectRing.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(3), ringColor)
        }
        val busy = status.state == TunnelState.CONNECTING ||
            status.state == TunnelState.RECONNECTING
        if (busy) startPulse() else stopPulse()
        renderStats()
    }

    private data class Quad(
        val label: String, val ring: Int, val dot: Int, val pill: String
    )

    private fun renderStats() {
        val s = currentStatus
        val duration = if (s.state == TunnelState.CONNECTED && s.connectedSince > 0) {
            val seconds = (System.currentTimeMillis() - s.connectedSince) / 1000
            "%02d:%02d:%02d".format(seconds / 3600, (seconds % 3600) / 60, seconds % 60)
        } else "—"
        statsText.text =
            "مدت اتصال  $duration\nدریافت  ${formatBytes(s.rxBytes)}    ارسال  ${formatBytes(s.txBytes)}"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    }

    private fun startPulse() {
        if (pulse?.isRunning == true) return
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            connectRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.07f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.07f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.45f)
        ).apply {
            duration = 900
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        connectRing.scaleX = 1f
        connectRing.scaleY = 1f
        connectRing.alpha = 1f
    }

    // --- UI construction (programmatic, RTL, Vazirmatn) ---

    private fun buildUi(): View {
        val regular = resources.getFont(R.font.vazirmatn_regular)
        val bold = resources.getFont(R.font.vazirmatn_bold)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(28), dp(24), dp(28))
            setBackgroundColor(Color.rgb(246, 246, 244))
        }

        // Header
        root.addView(TextView(this).apply {
            text = "کمان"
            textSize = 34f
            typeface = bold
            setTextColor(Color.rgb(17, 17, 17))
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "K A M A N"
            textSize = 12f
            typeface = regular
            setTextColor(Color.rgb(120, 120, 115))
            gravity = Gravity.CENTER
        })

        // Status pill
        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, 0)
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(8)
            }
            background = oval(Color.rgb(163, 163, 163))
        }
        statusPill = TextView(this).apply {
            text = "متصل نیستی"
            textSize = 15f
            typeface = bold
            setTextColor(Color.rgb(40, 40, 40))
        }
        pillRow.addView(statusDot)
        pillRow.addView(statusPill)
        root.addView(pillRow)

        // Connect button
        val buttonWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(216), dp(216)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(26)
            }
        }
        connectRing = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(216), dp(216))
        }
        connectCircle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(188), dp(188), Gravity.CENTER)
            background = oval(Color.rgb(17, 17, 17))
            isClickable = true
            isFocusable = true
            setOnClickListener { onConnectClicked() }
        }
        val powerIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER).apply {
                bottomMargin = dp(34)
            }
        }
        connectLabel = TextView(this).apply {
            text = "اتصال"
            textSize = 17f
            typeface = bold
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply { topMargin = dp(58) }
        }
        connectCircle.addView(powerIcon)
        connectCircle.addView(connectLabel)
        buttonWrap.addView(connectRing)
        buttonWrap.addView(connectCircle)
        root.addView(buttonWrap)

        // Server card
        root.addView(card().apply {
            addView(TextView(context).apply {
                text = "سرور"
                textSize = 12f
                typeface = regular
                setTextColor(Color.rgb(120, 120, 115))
            })
            serverName = TextView(context).apply {
                text = "هنوز سروری اضافه نشده"
                textSize = 19f
                typeface = bold
                setTextColor(Color.rgb(17, 17, 17))
                setPadding(0, dp(4), 0, 0)
            }
            addView(serverName)
            serverDetail = TextView(context).apply {
                text = "لینک kaman:// را از سرور بگیر و اینجا ذخیره کن"
                textSize = 13f
                typeface = regular
                setTextColor(Color.rgb(100, 100, 95))
                setPadding(0, dp(4), 0, 0)
            }
            addView(serverDetail)
        })

        // Link card
        root.addView(card().apply {
            addView(TextView(context).apply {
                text = "لینک سرور"
                textSize = 12f
                typeface = regular
                setTextColor(Color.rgb(120, 120, 115))
            })
            linkInput = EditText(context).apply {
                hint = "kaman://…"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setSingleLine(false)
                maxLines = 3
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                textDirection = View.TEXT_DIRECTION_LTR
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.rgb(246, 246, 244))
                    setStroke(dp(1), Color.rgb(225, 225, 220))
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            addView(linkInput)

            val buttons = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            buttons.addView(actionButton("ذخیره", bold, primary = true) {
                saveLink(showToast = true)
            })
            buttons.addView(actionButton("چسباندن", bold, primary = false) {
                pasteFromClipboard()
            })
            buttons.addView(actionButton("اسکن QR", bold, primary = false) {
                scanQr()
            })
            addView(buttons)
        })

        // Stats card
        root.addView(card().apply {
            statsText = TextView(context).apply {
                textSize = 14f
                typeface = regular
                setTextColor(Color.rgb(60, 60, 58))
                setLineSpacing(0f, 1.5f)
            }
            addView(statsText)
        })

        root.addView(TextView(this).apply {
            text = "Kaman v0.2.0 · پروتکل متن‌باز · نسخه آزمایشی"
            textSize = 11f
            typeface = regular
            setTextColor(Color.rgb(150, 150, 145))
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, 0)
        })

        return ScrollView(this).apply {
            setBackgroundColor(Color.rgb(246, 246, 244))
            addView(root)
        }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(Color.WHITE)
            setStroke(dp(1), Color.rgb(232, 232, 228))
        }
        setPadding(dp(20), dp(18), dp(20), dp(18))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
        elevation = dp(1).toFloat()
    }

    private fun actionButton(
        label: String,
        typeface: Typeface?,
        primary: Boolean,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        textSize = 14f
        this.typeface = typeface
        isAllCaps = false
        setTextColor(if (primary) Color.WHITE else Color.rgb(17, 17, 17))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(if (primary) Color.rgb(17, 17, 17) else Color.rgb(240, 240, 237))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        setOnClickListener { onClick() }
    }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
