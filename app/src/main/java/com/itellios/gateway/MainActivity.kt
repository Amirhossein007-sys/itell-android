package com.itellios.gateway

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

class MainActivity : Activity(), Gateway.Listener {
    private lateinit var statusView: TextView
    private lateinit var qrView: ImageView
    private lateinit var codeView: TextView
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private var lastQrPayload = ""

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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(24), dp(18), dp(24))
            setBackgroundColor(Color.parseColor("#F5F7F9"))
        }

        val title = TextView(this).apply {
            text = "iTell Gateway"
            textSize = 22f
            setTextColor(Color.parseColor("#0F766E"))
            gravity = Gravity.CENTER
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "این گوشی سیم‌کارت را از طریق بلوتوث به آیفون وصل می‌کند."
            textSize = 13f
            setTextColor(Color.parseColor("#44546A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(subtitle)

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#1B2430"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.WHITE)
        }
        root.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
        }
        startBtn = Button(this).apply {
            text = "شروع سرویس"
            setOnClickListener { startGateway() }
        }
        row.addView(startBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val permBtn = Button(this).apply {
            text = "دسترسی‌ها"
            setOnClickListener { requestPermissions(requiredPermissions(), 100) }
        }
        row.addView(permBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val batteryBtn = Button(this).apply {
            text = "باتری"
            setOnClickListener { requestBatteryExemption() }
        }
        row.addView(batteryBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        qrView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(qrView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)))

        val hint = TextView(this).apply {
            text = "این QR را در برنامه iTell iOS اسکن کنید (یا متن زیر را کپی کنید):"
            textSize = 12f
            setTextColor(Color.parseColor("#44546A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        root.addView(hint)

        codeView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#1B2430"))
            setTextIsSelectable(true)
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        root.addView(codeView)

        logView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#5B6B7F"))
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(logView)

        val scroll = ScrollView(this)
        scroll.addView(root)
        return scroll
    }

    private fun allGranted(): Boolean =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startGateway() {
        if (!allGranted()) {
            requestPermissions(requiredPermissions(), 100)
            return
        }
        val intent = Intent(this, GatewayService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        statusView.postDelayed({ refresh() }, 600)
    }

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun refresh() {
        if (!::statusView.isInitialized) return
        val sb = StringBuilder()
        sb.append("سرویس: ").append(if (Gateway.running) "فعال" else "متوقف")
        sb.append("\nبلوتوث: ").append(if (Gateway.bleConnected) "آیفون وصل است" else "در انتظار اتصال")
        sb.append("\nLAN: ").append(if (Gateway.wsConnected) "آیفون متصل است" else "بدون کلاینت")
        sb.append("\nصدای مکالمه: ").append(
            when {
                Gateway.audioActive -> "فعال (${if (Gateway.audioMode == "lan") "HD روی وای‌فای/هات‌اسپات" else "بلوتوث"})"
                else -> "غیرفعال"
            }
        )
        if (Gateway.audioMessage.isNotEmpty()) sb.append(" — ").append(Gateway.audioMessage)
        sb.append("\nروت: ").append(if (Gateway.shellReady) "در دسترس" else "در دسترس نیست")
        sb.append("\nIP: ").append(Gateway.localIps().joinToString("، ").ifEmpty { "—" })
        if (Gateway.lastError.isNotEmpty()) sb.append("\nخطا: ").append(Gateway.lastError)
        if (!allGranted()) sb.append("\nدسترسی‌ها کامل نیست؛ دکمه «دسترسی‌ها» را بزنید.")
        statusView.text = sb.toString()
        startBtn.text = if (Gateway.running) "سرویس فعال است" else "شروع سرویس"

        val payload = Gateway.pairingPayload()
        if (payload != lastQrPayload) {
            lastQrPayload = payload
            codeView.text = payload
            qrView.setImageBitmap(qrBitmap(payload, 600))
        }
        logView.text = "آخرین رویداد: ${Gateway.lastLog}"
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
