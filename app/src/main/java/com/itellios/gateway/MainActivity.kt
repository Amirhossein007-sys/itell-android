package com.itellios.gateway

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Gateway control screen. Everything is built in code (no layout resources) so the
 * project stays a handful of files that are easy to upload.
 *
 * UI/UX notes:
 *  - Edge-to-edge aware (Android 15 forces it): content is padded with real system-bar insets.
 *  - Light + dark palette following the system theme.
 *  - Ripple feedback on every button, 48dp+ touch targets, RTL layout.
 *  - Status rows only rebuilt when something actually changed (no flicker / keeps selection).
 *  - Copy actions show a Toast confirmation; screen stays on while the gateway runs.
 */
class MainActivity : Activity(), Gateway.Listener {
    private lateinit var statusTitle: TextView
    private lateinit var statusRows: LinearLayout
    private lateinit var qrView: ImageView
    private lateinit var codeView: TextView
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private lateinit var permBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var qrToggle: Button
    private lateinit var copyBtn: Button
    private lateinit var copyLogBtn: Button
    private var lastQrPayload = ""
    private var pendingStart = false
    private var lastLogText = ""
    private var lastStatusSig = ""
    private var lastHeadlineColor = 0
    private var qrVisible = true

    // ---- palette (follows system dark mode) ----
    private val night: Boolean by lazy {
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun col(light: String, dark: String): Int = Color.parseColor(if (night) dark else light)

    private val cBg: Int get() = col("#F2F5F7", "#0E1418")
    private val cCard: Int get() = col("#FFFFFF", "#17212A")
    private val cSoft: Int get() = col("#E6EEF2", "#24313D")
    private val cField: Int get() = col("#F6F8FA", "#101820")
    private val cBorder: Int get() = col("#D9E2E8", "#2B3A48")
    private val cText: Int get() = col("#1B2430", "#E8EEF2")
    private val cMuted: Int get() = col("#5B6B7F", "#9AAABB")
    private val cAccent: Int get() = col("#0F766E", "#2DD4BF")
    private val cPrimaryFill: Int get() = col("#0F766E", "#0D9488")
    private val cDangerFill: Int get() = Color.parseColor("#DC2626")
    private val cGreen: Int get() = col("#16A34A", "#4ADE80")
    private val cAmber: Int get() = col("#D97706", "#FBBF24")
    private val cRed: Int get() = col("#DC2626", "#F87171")
    private val cBlue: Int get() = col("#2563EB", "#60A5FA")

    private fun requiredPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        list.add(Manifest.permission.READ_PHONE_STATE)
        list.add(Manifest.permission.READ_PHONE_NUMBERS)
        list.add(Manifest.permission.CALL_PHONE)
        list.add(Manifest.permission.ANSWER_PHONE_CALLS)
        list.add(Manifest.permission.READ_SMS)
        list.add(Manifest.permission.RECEIVE_SMS)
        list.add(Manifest.permission.SEND_SMS)
        list.add(Manifest.permission.READ_CONTACTS)
        list.add(Manifest.permission.READ_CALL_LOG)
        list.add(Manifest.permission.RECORD_AUDIO)
        return list.toTypedArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Gateway.init(application)
        // Edge-to-edge: draw behind system bars and pad the scroll container ourselves.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        window.setBackgroundDrawable(ColorDrawable(cBg))
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
        setContentView(buildUi())
        Gateway.addListener(this)
        refresh()
    }

    override fun onDestroy() {
        Gateway.removeListener(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onChanged() {
        runOnUiThread { refresh() }
    }

    // ---- helpers ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0 && strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor)
        return d
    }

    private fun text(
        value: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        gravity: Int = Gravity.START
    ): TextView = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        this.gravity = gravity
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.3f)
    }

    private fun isDarkFill(color: Int): Boolean =
        (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000 < 140

    private fun rippleButtonBg(fill: Int, radiusDp: Int = 14): Drawable {
        val content = StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(col("#CBD5E1", "#33414F"), radiusDp)
            )
            addState(intArrayOf(), rounded(fill, radiusDp))
        }
        val ripple = if (isDarkFill(fill)) Color.argb(64, 255, 255, 255) else Color.argb(46, 0, 0, 0)
        return RippleDrawable(ColorStateList.valueOf(ripple), content, rounded(Color.WHITE, radiusDp))
    }

    private fun button(
        label: String,
        fill: Int,
        fg: Int,
        heightDp: Int = 48,
        textSp: Float = 14f,
        onClick: () -> Unit
    ): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setTextColor(fg)
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        b.typeface = Typeface.DEFAULT_BOLD
        b.minHeight = dp(heightDp)
        b.minimumHeight = dp(heightDp)
        b.setPadding(dp(12), dp(6), dp(12), dp(6))
        b.stateListAnimator = null
        b.background = rippleButtonBg(fill, 14)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun tint(color: Int, alpha: Float): Int = Color.argb(
        (255 * alpha).toInt().coerceIn(0, 255),
        Color.red(color),
        Color.green(color),
        Color.blue(color)
    )

    private fun card(vararg children: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = rounded(cCard, 18, cBorder, 1)
        for (c in children) {
            addView(c)
        }
    }

    private fun lpMatch(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    // ---- UI ----

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(14), dp(16), dp(14), dp(24))
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(text("iTell Gateway", 24f, cAccent, bold = true))
        titleCol.addView(text("این گوشی سیم‌کارت را از طریق بلوتوث به آیفون وصل می‌کند", 12.5f, cMuted))
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        root.addView(spacer(12))

        // Status card
        statusTitle = text("", 17f, cText, bold = true).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        statusRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val statusCard = card(statusTitle, spacer(6), statusRows)
        root.addView(statusCard, lpMatch())

        root.addView(spacer(12))

        // Primary action: full-width start/stop
        startBtn = button("شروع سرویس", cPrimaryFill, Color.WHITE, heightDp = 54, textSp = 16f) { onPrimaryAction() }
        root.addView(startBtn, lpMatch())
        root.addView(spacer(8))

        // Secondary actions side by side
        val secondary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        permBtn = button("دسترسی‌ها", cSoft, cText) { requestPermissions(requiredPermissions(), 100) }
        batteryBtn = button("باتری", cSoft, cText) { requestBatteryExemption() }
        secondary.addView(permBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        secondary.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        secondary.addView(batteryBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(secondary, lpMatch())

        root.addView(spacer(12))

        // Pairing card
        qrToggle = button("پنهان کردن QR", cSoft, cText, heightDp = 44, textSp = 13f) {
            qrVisible = !qrVisible
            qrView.visibility = if (qrVisible) View.VISIBLE else View.GONE
            qrToggle.text = if (qrVisible) "پنهان کردن QR" else "نمایش QR جفت‌سازی"
        }
        qrView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(cCard, 16, cBorder, 1)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = "کد QR جفت‌سازی"
        }
        qrView.setOnClickListener {
            qrToggle.performClick()
        }
        copyBtn = button("کپی کد جفت‌سازی", cSoft, cText, heightDp = 44, textSp = 13f) { copyPairingCode() }
        codeView = text("", 10.5f, cMuted).apply {
            setTextIsSelectable(true)
            background = rounded(cField, 10, cBorder, 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val pairingCard = card(
            text("جفت‌سازی با آیفون", 16f, cText, bold = true),
            spacer(4),
            text(
                "۱) در اندروید: سرویس را شروع کنید و صفحه را باز نگه دارید.\n" +
                    "۲) در آیفون: برنامهٔ iTell را باز کنید و «اسکن QR» را بزنید؛ این QR را اسکن کنید.\n" +
                    "۳) وقتی اندروید بگوید «آیفون متصل است» جفت‌سازی کامل شده است.",
                12.5f, cMuted
            ),
            spacer(10),
            qrToggle,
            spacer(8),
            qrView,
            spacer(8),
            copyBtn,
            spacer(6),
            codeView
        )
        root.addView(pairingCard, lpMatch())

        root.addView(spacer(12))

        // Audio / ADB card
        val audioCard = card(
            text("صدای مکالمه و حالت‌ها", 16f, cText, bold = true),
            spacer(4),
            text(
                "• با روت: صدای دوطرفهٔ مکالمه با کیفیت روی آیفون پخش می‌شود.\n" +
                    "• اشکال‌زدایی بی‌سیم (Wireless Debugging): در آیفون بخش «اشکال‌زدایی بی‌سیم» را باز کنید، " +
                    "روی این گوشی «جفت‌سازی با کد» را بزنید و IP:پورت و کد ۶ رقمی را در آیفون وارد کنید؛ " +
                    "بعد از آن عامل صدا با دسترسی shell اجرا می‌شود و صدای مکالمه بدون روت منتقل می‌شود.\n" +
                    "• بدون روت و بدون ADB: تماس و پیامک کامل منتقل می‌شوند؛ برای صدا، حالت «بلندگو» آزمایشی فعال است.",
                12.5f, cMuted
            )
        )
        root.addView(audioCard, lpMatch())

        root.addView(spacer(12))

        // Log card
        logView = text("", 11f, cMuted).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        copyLogBtn = button("کپی گزارش", cSoft, cText, heightDp = 44, textSp = 13f) { copyLogs() }
        val logCard = card(
            text("گزارش رویدادها", 16f, cText, bold = true),
            spacer(6),
            logView,
            spacer(8),
            copyLogBtn
        )
        root.addView(logCard, lpMatch())

        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(cBg)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        // Apply system-bar / cutout insets as padding so nothing hides behind the bars.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        scroll.post { ViewCompat.requestApplyInsets(scroll) }
        return scroll
    }

    private fun spacer(hDp: Int): View = View(this).also {
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(hDp))
    }

    private fun statusRow(label: String, value: String, color: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val dot = View(this).apply {
            background = rounded(color, 50)
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)))
        val gap = View(this)
        row.addView(gap, LinearLayout.LayoutParams(dp(8), 1))
        row.addView(text(label, 13.5f, cMuted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            text(value, 13.5f, color, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        return row
    }

    // ---- actions ----

    private fun allGranted(): Boolean =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun batteryExempt(): Boolean = try {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (_: Exception) {
        false
    }

    private fun onPrimaryAction() {
        if (Gateway.running) {
            Gateway.stopFromUi(this)
            statusRows.postDelayed({ refresh() }, 400)
            return
        }
        if (!allGranted()) {
            pendingStart = true
            Toast.makeText(this, "برای شروع، دسترسی‌های لازم را مجاز کنید", Toast.LENGTH_SHORT).show()
            requestPermissions(requiredPermissions(), 100)
            return
        }
        startGateway()
    }

    private fun startGateway() {
        pendingStart = false
        val intent = Intent(this, GatewayService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        statusRows.postDelayed({ refresh() }, 700)
    }

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "بهینه‌سازی باتری از قبل غیرفعال است", Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun copyPairingCode() {
        val payload = Gateway.pairingPayload()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("iTell pairing", payload))
        Toast.makeText(this, "کد جفت‌سازی کپی شد", Toast.LENGTH_SHORT).show()
    }

    private fun copyLogs() {
        val sb = StringBuilder()
        sb.append("iTell Gateway log\n")
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" android=").append(Build.VERSION.RELEASE).append('\n')
        Gateway.logs.forEach { sb.append(it).append('\n') }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("iTell log", sb.toString()))
        Toast.makeText(this, "گزارش کپی شد", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (pendingStart && allGranted()) startGateway() else refresh()
    }

    private fun refresh() {
        if (!::statusTitle.isInitialized) return

        // Keep the screen on while the gateway runs (pairing screen stays visible).
        if (Gateway.running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val granted = allGranted()
        val exempt = batteryExempt()

        // Headline
        val headline: String
        val headlineColor: Int
        when {
            !Gateway.running -> {
                headline = "سرویس متوقف است"
                headlineColor = cMuted
            }
            Gateway.secureLink -> {
                headline = "آیفون متصل است ✓"
                headlineColor = cGreen
            }
            Gateway.bleConnected -> {
                headline = "آیفون وصل شده؛ در حال هندشیک امن…"
                headlineColor = cAmber
            }
            Gateway.advertising -> {
                headline = "در حال انتظار آیفون…"
                headlineColor = cBlue
            }
            else -> {
                headline = "در حال آماده‌سازی بلوتوث…"
                headlineColor = cAmber
            }
        }
        if (statusTitle.text.toString() != headline) statusTitle.text = headline
        if (lastHeadlineColor != headlineColor) {
            lastHeadlineColor = headlineColor
            statusTitle.setTextColor(headlineColor)
            statusTitle.background = rounded(tint(headlineColor, 0.14f), 12)
        }

        // Status rows: rebuild only when the data changed (avoids flicker and keeps text selection).
        val ips = Gateway.localIps()
        val audioPath = when {
            Gateway.shellReady -> "روت (کامل)"
            Gateway.adbShellReady -> "Wireless Debugging (ADB)"
            else -> "حالت بلندگو / بدون روت"
        }
        val sig = listOf(
            Gateway.running, Gateway.advertising, Gateway.secureLink, Gateway.bleConnected,
            Gateway.wsConnected, Gateway.audioActive, Gateway.audioMode, Gateway.audioMessage,
            Gateway.shellReady, Gateway.adbShellReady, Gateway.lastError,
            ips.joinToString(","), granted.toString(), audioPath
        ).joinToString("|")
        if (sig != lastStatusSig) {
            lastStatusSig = sig
            statusRows.removeAllViews()
            statusRows.addView(
                statusRow(
                    "سرویس",
                    if (Gateway.running) "فعال" else "متوقف",
                    if (Gateway.running) cGreen else cMuted
                )
            )
            statusRows.addView(
                statusRow(
                    "آگهی‌دهی بلوتوث",
                    if (!Gateway.running) "—" else if (Gateway.advertising) "فعال (قابل مشاهده برای آیفون)" else "در راه‌اندازی / تلاش مجدد",
                    if (Gateway.advertising) cGreen else if (Gateway.running) cAmber else cMuted
                )
            )
            statusRows.addView(
                statusRow(
                    "اتصال آیفون",
                    when {
                        Gateway.secureLink -> "متصل و امن"
                        Gateway.bleConnected -> "وصل، هندشیک در جریان"
                        else -> "در انتظار"
                    },
                    if (Gateway.secureLink) cGreen else if (Gateway.bleConnected) cAmber else cMuted
                )
            )
            statusRows.addView(
                statusRow(
                    "صدا (Wi-Fi)",
                    if (Gateway.wsConnected) "آیفون متصل" else "—",
                    if (Gateway.wsConnected) cGreen else cMuted
                )
            )
            val audioText = when {
                Gateway.audioActive && Gateway.audioMode == "lan" -> "فعال • HD روی Wi-Fi"
                Gateway.audioActive -> "فعال • بلوتوث"
                else -> "غیرفعال"
            }
            statusRows.addView(statusRow("صدای مکالمه", audioText, if (Gateway.audioActive) cGreen else cMuted))
            statusRows.addView(
                statusRow(
                    "مسیر صدای مکالمه",
                    audioPath,
                    if (Gateway.shellReady || Gateway.adbShellReady) cGreen else cAmber
                )
            )
            if (Gateway.audioMessage.isNotEmpty()) {
                statusRows.addView(text(Gateway.audioMessage, 12f, cMuted).apply { setPadding(0, dp(6), 0, 0) })
            }
            if (ips.isNotEmpty()) {
                statusRows.addView(
                    text("IP گوشی: ${ips.joinToString("، ")}", 12f, cMuted).apply { setPadding(0, dp(6), 0, 0) }
                )
            }
            if (Gateway.lastError.isNotEmpty()) {
                statusRows.addView(
                    text("خطا: ${Gateway.lastError}", 12f, cRed).apply { setPadding(0, dp(6), 0, 0) }
                )
            }
            if (!granted) {
                statusRows.addView(
                    text(
                        "دسترسی‌ها کامل نیست؛ «دسترسی‌ها» را بزنید و همه را مجاز کنید.",
                        12f, cAmber
                    ).apply { setPadding(0, dp(6), 0, 0) }
                )
            }
        }

        val startLabel = if (Gateway.running) "توقف سرویس" else "شروع سرویس"
        if (startBtn.text.toString() != startLabel) {
            startBtn.text = startLabel
            startBtn.background = rippleButtonBg(if (Gateway.running) cDangerFill else cPrimaryFill, 14)
        }
        val permLabel = if (granted) "دسترسی‌ها ✓" else "دسترسی‌ها"
        if (permBtn.text.toString() != permLabel) permBtn.text = permLabel
        val batLabel = if (exempt) "باتری ✓" else "باتری"
        if (batteryBtn.text.toString() != batLabel) batteryBtn.text = batLabel

        val payload = Gateway.pairingPayload()
        if (payload != lastQrPayload) {
            lastQrPayload = payload
            codeView.text = payload
            qrView.setImageBitmap(qrBitmap(payload, 600))
        }

        val logs = Gateway.logs
        val logText = if (logs.isEmpty()) "هنوز رویدادی ثبت نشده است." else logs.takeLast(30).joinToString("\n")
        if (logText != lastLogText) {
            lastLogText = logText
            logView.text = logText
        }
    }

    private fun qrBitmap(text: String, size: Int): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }
}
