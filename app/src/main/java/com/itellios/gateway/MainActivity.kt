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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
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
import android.widget.FrameLayout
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
 * Visual language: glassmorphism — cool blue/white aurora backdrop, frosted translucent
 * panels with light borders and a glossy sheen, gradient pill buttons, soft blue shadows.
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

    // aurora backdrop
    private val cBgTop: Int get() = col("#EEF5FF", "#070F22")
    private val cBgMid: Int get() = col("#DCE9FF", "#0C1A38")
    private val cBgBot: Int get() = col("#F5F9FF", "#091124")
    private val cBlobA: Int get() = col("#7DB9FF", "#2563EB")
    private val cBlobB: Int get() = col("#A5B4FC", "#0EA5E9")
    private val cBlobC: Int get() = col("#A5F3FC", "#4F46E5")
    private val cBlobD: Int get() = col("#C7D2FE", "#0891B2")

    // frosted glass
    private val cGlassTop: Int get() = col("#E6FFFFFF", "#26FFFFFF")
    private val cGlassBot: Int get() = col("#99FFFFFF", "#0DFFFFFF")
    private val cGlassBorder: Int get() = col("#CCFFFFFF", "#33FFFFFF")
    private val cField: Int get() = col("#99FFFFFF", "#14FFFFFF")
    private val cSoft: Int get() = col("#B3FFFFFF", "#1FFFFFFF")
    private val cBorder: Int get() = col("#BFFFFFFF", "#2EFFFFFF")

    // ink
    private val cText: Int get() = col("#0B1B3A", "#EAF2FF")
    private val cMuted: Int get() = col("#56688C", "#9DB1D4")
    private val cAccent: Int get() = col("#2563EB", "#7CC4FF")
    private val cAccent2: Int get() = col("#0EA5E9", "#38BDF8")
    private val cGreen: Int get() = col("#059669", "#34D399")
    private val cAmber: Int get() = col("#D97706", "#FBBF24")
    private val cRed: Int get() = col("#E11D48", "#FB7185")
    private val cBlue: Int get() = col("#2563EB", "#60A5FA")

    // gradients
    private val cPrimary1: Int get() = Color.parseColor("#60A5FA")
    private val cPrimary2: Int get() = Color.parseColor("#3B82F6")
    private val cPrimary3: Int get() = Color.parseColor("#1D4ED8")
    private val cDanger1: Int get() = Color.parseColor("#FB7185")
    private val cDanger2: Int get() = Color.parseColor("#E11D48")
    private val cDanger3: Int get() = Color.parseColor("#BE123C")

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
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.setBackgroundDrawable(ColorDrawable(cBgMid))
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

    // ---- drawing helpers ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun tint(color: Int, alpha: Float): Int = Color.argb(
        (255 * alpha).toInt().coerceIn(0, 255),
        Color.red(color),
        Color.green(color),
        Color.blue(color)
    )

    private fun blend(over: Int, alpha: Float, under: Int): Int {
        val a = alpha.coerceIn(0f, 1f)
        val r = (Color.red(over) * a + Color.red(under) * (1f - a)).toInt().coerceIn(0, 255)
        val g = (Color.green(over) * a + Color.green(under) * (1f - a)).toInt().coerceIn(0, 255)
        val b = (Color.blue(over) * a + Color.blue(under) * (1f - a)).toInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(under), r, g, b)
    }

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0 && strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor)
        return d
    }

    /** Frosted panel: translucent white gradient + light border + glossy top sheen. */
    private fun glassPanelBg(radiusDp: Int, tintColor: Int = 0, tintStrength: Float = 0.18f): Drawable {
        val top = if (tintColor != 0) blend(tintColor, tintStrength, cGlassTop) else cGlassTop
        val bottom = if (tintColor != 0) blend(tintColor, tintStrength * 0.55f, cGlassBot) else cGlassBot
        val border = if (tintColor != 0) blend(tintColor, 0.35f, cGlassBorder) else cGlassBorder
        val r = dp(radiusDp).toFloat()
        val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(top, bottom)).apply {
            cornerRadius = r
            setStroke(dp(1), border)
        }
        val gloss = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                if (night) 0x1FFFFFFF else 0x59FFFFFF,
                if (night) 0x0FFFFFFF else 0x1FFFFFFF,
                0x00FFFFFF
            )
        ).apply { cornerRadius = r }
        return LayerDrawable(arrayOf<Drawable>(base, gloss))
    }

    /** Glossy gradient pill (primary / danger actions). */
    private fun gradientButtonBg(colors: IntArray, radiusDp: Int = 18): Drawable {
        val r = dp(radiusDp).toFloat()
        val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            cornerRadius = r
            setStroke(dp(1), tint(Color.WHITE, 0.45f))
        }
        val gloss = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tint(Color.WHITE, 0.36f), tint(Color.WHITE, 0.10f), tint(Color.WHITE, 0f))
        ).apply { cornerRadius = r }
        val enabled = LayerDrawable(arrayOf<Drawable>(base, gloss))
        val disabled = LayerDrawable(
            arrayOf<Drawable>(rounded(col("#C7D6EE", "#243456"), radiusDp, cBorder, 1), gloss)
        )
        val content = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), disabled)
            addState(intArrayOf(), enabled)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.argb(70, 255, 255, 255)),
            content,
            rounded(Color.WHITE, radiusDp)
        )
    }

    private fun glassButtonBg(radiusDp: Int = 18): Drawable {
        val content = StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(col("#DCE6F5", "#16233D"), radiusDp, cBorder, 1)
            )
            addState(intArrayOf(), glassPanelBg(radiusDp))
        }
        return RippleDrawable(
            ColorStateList.valueOf(tint(cAccent, 0.22f)),
            content,
            rounded(Color.WHITE, radiusDp)
        )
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

    private fun primaryButtonBg(danger: Boolean, radiusDp: Int = 18): Drawable =
        if (danger) {
            gradientButtonBg(intArrayOf(cDanger1, cDanger2, cDanger3), radiusDp)
        } else {
            gradientButtonBg(intArrayOf(cPrimary1, cPrimary2, cPrimary3), radiusDp)
        }

    private fun primaryButton(
        label: String,
        danger: Boolean = false,
        heightDp: Int = 52,
        textSp: Float = 15f,
        onClick: () -> Unit
    ): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setTextColor(Color.WHITE)
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        b.typeface = Typeface.DEFAULT_BOLD
        b.minHeight = dp(heightDp)
        b.minimumHeight = dp(heightDp)
        b.setPadding(dp(14), dp(6), dp(14), dp(6))
        b.stateListAnimator = null
        b.background = primaryButtonBg(danger, 18)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun glassButton(
        label: String,
        heightDp: Int = 46,
        textSp: Float = 14f,
        onClick: () -> Unit
    ): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setTextColor(cText)
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        b.typeface = Typeface.DEFAULT_BOLD
        b.minHeight = dp(heightDp)
        b.minimumHeight = dp(heightDp)
        b.setPadding(dp(12), dp(6), dp(12), dp(6))
        b.stateListAnimator = null
        b.background = glassButtonBg(18)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun card(vararg children: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = glassPanelBg(26)
        clipToOutline = true
        elevation = dp(6).toFloat()
        if (Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = tint(cAccent, 0.30f)
            outlineAmbientShadowColor = tint(cAccent, 0.14f)
        }
        for (c in children) {
            addView(c)
        }
    }

    private fun lpMatch(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun fieldBox(vararg children: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cField, 18, cBorder, 1)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        for (c in children) {
            addView(c)
        }
    }

    // ---- aurora backdrop ----

    private inner class AuroraView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            paint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(cBgTop, cBgMid, cBgBot),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, paint)
            blob(canvas, w * 0.92f, h * 0.05f, w * 0.72f, cBlobA)
            blob(canvas, w * 0.02f, h * 0.20f, w * 0.64f, cBlobB)
            blob(canvas, w * 0.82f, h * 0.58f, w * 0.70f, cBlobC)
            blob(canvas, w * 0.10f, h * 0.86f, w * 0.66f, cBlobD)
            // gentle diagonal light streak
            paint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    tint(Color.WHITE, if (night) 0.05f else 0.30f),
                    Color.TRANSPARENT,
                    tint(Color.WHITE, if (night) 0.02f else 0.14f)
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        }

        private fun blob(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
            val a = if (night) 0.36f else 0.55f
            paint.shader = RadialGradient(
                cx, cy, r,
                intArrayOf(tint(color, a), tint(color, a * 0.45f), tint(color, 0f)),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, paint)
        }
    }

    // ---- UI ----

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(14), dp(14), dp(14), dp(28))
        }

        // Header: glossy app badge + title
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = FrameLayout(this).apply {
            background = gradientButtonBg(intArrayOf(cPrimary1, cPrimary2, cPrimary3), 18)
            clipToOutline = true
            elevation = dp(6).toFloat()
            if (Build.VERSION.SDK_INT >= 28) {
                outlineSpotShadowColor = tint(cPrimary2, 0.50f)
                outlineAmbientShadowColor = tint(cPrimary2, 0.22f)
            }
        }
        val badgeIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            setColorFilter(Color.WHITE)
            contentDescription = null
        }
        badge.addView(badgeIcon, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER))
        header.addView(badge, LinearLayout.LayoutParams(dp(54), dp(54)))
        header.addView(View(this), LinearLayout.LayoutParams(dp(12), 1))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(text("iTell Gateway", 23f, cText, bold = true))
        titleCol.addView(text("این گوشی سیم‌کارت را از طریق بلوتوث به آیفون وصل می‌کند", 12.5f, cMuted))
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header, lpMatch())

        root.addView(spacer(14))

        // Status card
        statusTitle = text("", 15.5f, cText, bold = true).apply {
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        statusRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val statusCard = card(statusTitle, spacer(10), fieldBox(statusRows))
        root.addView(statusCard, lpMatch())

        root.addView(spacer(12))

        // Primary action: full-width start/stop
        startBtn = primaryButton("شروع سرویس", heightDp = 54, textSp = 16f) { onPrimaryAction() }
        root.addView(startBtn, lpMatch())
        root.addView(spacer(8))

        // Secondary actions side by side
        val secondary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        permBtn = glassButton("دسترسی‌ها", heightDp = 48) { requestPermissions(requiredPermissions(), 100) }
        batteryBtn = glassButton("باتری", heightDp = 48) { requestBatteryExemption() }
        secondary.addView(permBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        secondary.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        secondary.addView(batteryBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(secondary, lpMatch())

        root.addView(spacer(12))

        // Pairing card
        qrToggle = glassButton("پنهان کردن QR", heightDp = 44, textSp = 13f) {
            qrVisible = !qrVisible
            qrView.visibility = if (qrVisible) View.VISIBLE else View.GONE
            qrToggle.text = if (qrVisible) "پنهان کردن QR" else "نمایش QR جفت‌سازی"
        }
        qrView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(col("#FFFFFF", "#F5F9FF"), 20, cGlassBorder, 1)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = "کد QR جفت‌سازی"
            elevation = dp(3).toFloat()
        }
        qrView.setOnClickListener {
            qrToggle.performClick()
        }
        copyBtn = glassButton("کپی کد جفت‌سازی", heightDp = 44, textSp = 13f) { copyPairingCode() }
        codeView = text("", 10.5f, cMuted).apply {
            setTextIsSelectable(true)
            background = rounded(cField, 14, cBorder, 1)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val pairingCard = card(
            text("جفت‌سازی با آیفون", 16f, cText, bold = true),
            spacer(6),
            text(
                "۱) در اندروید: سرویس را شروع کنید و صفحه را باز نگه دارید.\n" +
                    "۲) در آیفون: برنامهٔ iTell را باز کنید و «اسکن QR» را بزنید؛ این QR را اسکن کنید.\n" +
                    "۳) وقتی اندروید بگوید «آیفون متصل است» جفت‌سازی کامل شده است.",
                12.5f, cMuted
            ),
            spacer(12),
            qrToggle,
            spacer(10),
            qrView,
            spacer(10),
            copyBtn,
            spacer(8),
            codeView
        )
        root.addView(pairingCard, lpMatch())

        root.addView(spacer(12))

        // Audio / ADB card
        val audioCard = card(
            text("صدای مکالمه و حالت‌ها", 16f, cText, bold = true),
            spacer(6),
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
            background = rounded(cField, 16, cBorder, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setLineSpacing(0f, 1.25f)
        }
        copyLogBtn = glassButton("کپی گزارش", heightDp = 44, textSp = 13f) { copyLogs() }
        val logCard = card(
            text("گزارش رویدادها", 16f, cText, bold = true),
            spacer(8),
            logView,
            spacer(10),
            copyLogBtn
        )
        root.addView(logCard, lpMatch())

        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.TRANSPARENT)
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

        val container = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(AuroraView(this@MainActivity), FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(scroll, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        return container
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
        row.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)))
        val gap = View(this)
        row.addView(gap, LinearLayout.LayoutParams(dp(8), 1))
        row.addView(text(label, 13f, cMuted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            text(value, 13f, color, bold = true),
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
            statusTitle.background = rounded(
                tint(headlineColor, 0.14f), 14, tint(headlineColor, 0.35f), 1
            )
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
            startBtn.background = primaryButtonBg(Gateway.running, 18)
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
