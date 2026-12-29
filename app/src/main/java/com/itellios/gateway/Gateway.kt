package com.itellios.gateway

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyPair
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.ArrayDeque

/**
 * Orchestrates the BLE link, the LAN audio server, telephony events and the audio relay.
 * Wire format follows PROTOCOL.md exactly (same as the iOS client).
 */
object Gateway {
    lateinit var app: Application
        private set

    interface Listener {
        fun onChanged()
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    @Volatile var running = false
    @Volatile var bleConnected = false
    @Volatile var advertising = false
    @Volatile var secureLink = false
    @Volatile var wsConnected = false
    @Volatile var audioActive = false
    @Volatile var audioMode = ""
    @Volatile var audioMessage = ""
    @Volatile var shellReady = false
    @Volatile var adbShellReady = false
    @Volatile var lastLog = ""
    @Volatile var deviceName = ""
    @Volatile var deviceId = ""
    @Volatile var pskB64 = ""
    @Volatile var simSlot = -1
    @Volatile var lastError = ""

    /** Last 60 log lines (newest last), shown in the app for field debugging. */
    private val logLines = ArrayDeque<String>()
    val logs: List<String> get() = synchronized(logLines) { logLines.toList() }

    private var psk: ByteArray = ByteArray(0)
    private lateinit var ble: BleServer
    private lateinit var lan: LanAudioServer
    private lateinit var telephony: Telephony
    private var engine: AudioEngine? = null
    private var useRoot = false

    // Session crypto (one handshake per BLE connection)
    private var sessionKey: ByteArray? = null
    private var handshakeDone = false
    private var localPriv: KeyPair? = null
    private var localNonce: ByteArray = ByteArray(0)
    private var iosNonce: ByteArray? = null
    private val sendLock = Any()

    // Audio relay state
    private val downBuf = ByteArrayOutputStream()
    private val upBuf = ByteArrayOutputStream()
    private var relayMode = ""
    private var currentCallId: String? = null

    fun init(application: Application) {
        app = application
        if (deviceId.isEmpty()) loadIdentity()
        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        simSlot = app.getSharedPreferences("gw", Context.MODE_PRIVATE).getInt("simSlot", -1)
    }

    private fun loadIdentity() {
        val prefs = app.getSharedPreferences("gw", Context.MODE_PRIVATE)
        var id = prefs.getString("deviceId", null)
        var key = prefs.getString("pskB64", null)
        if (id.isNullOrEmpty() || key.isNullOrEmpty()) {
            val raw = Crypto.randomBytes(32)
            key = Base64.encodeToString(raw, Base64.NO_WRAP)
            id = "pb_" + UUID.randomUUID().toString().replace("-", "").take(8)
            prefs.edit().putString("deviceId", id).putString("pskB64", key).apply()
        }
        deviceId = id
        pskB64 = key
        psk = Base64.decode(key, Base64.DEFAULT)
    }

    fun pairingPayload(): String {
        return JSONObject()
            .put("deviceId", deviceId)
            .put("pskB64", pskB64)
            .put("name", deviceName)
            .put("ips", JSONArray(localIps()))
            .put("lanPort", Proto.LAN_PORT)
            .toString()
    }

    fun localIps(): List<String> {
        val lan = ArrayList<String>()
        val others = ArrayList<String>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                val name = nif.name ?: ""
                if (!nif.isUp || nif.isLoopback) continue
                // VPN tunnels and mobile-data interfaces are never reachable from the iPhone.
                if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("rmnet") ||
                    name.startsWith("ccmni") || name.startsWith("dummy")
                ) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("127.")) continue
                        if (isPrivateLan(host)) {
                            if (!lan.contains(host)) lan.add(host)
                        } else if (!others.contains(host)) {
                            others.add(host)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        // Hotspot gateway address first (most likely path), then Wi-Fi, then the rest.
        lan.sortBy { ipSortKey(it) }
        return if (lan.isNotEmpty()) lan else others.take(2)
    }

    private fun isPrivateLan(host: String): Boolean {
        return host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
    }

    private fun ipSortKey(host: String): Int = when {
        host.startsWith("192.168.43.") -> 0 // legacy Android hotspot
        host.startsWith("192.168.") -> 1
        host.startsWith("172.") -> 2
        host.startsWith("10.") -> 3
        else -> 4
    }

    // ---- Lifecycle ----

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        lastError = ""
        useRoot = RootAudioEngine.hasRoot()
        shellReady = useRoot
        ble = BleServer(app)
        ble.onFrame = { frame -> onBleFrame(frame) }
        ble.onConnectionChanged = { connected -> main.post { onBleConnection(connected) } }
        ble.onLog = { msg -> log(msg) }
        ble.onAdvertisingChanged = { on ->
            main.post {
                advertising = on
                notifyUi()
            }
        }
        lan = LanAudioServer(Proto.LAN_PORT)
        lan.onText = { text -> onLanText(text) }
        lan.onBinary = { data -> onLanBinary(data) }
        lan.onClientChanged = { c ->
            main.post {
                wsConnected = c
                notifyUi()
            }
        }
        lan.onLog = { msg -> log(msg) }
        telephony = Telephony(app)
        telephony.simSlot = simSlot
        telephony.listener = telephonyListener
        telephony.register()
        log("شروع سرویس (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE})")
        val bleOk = ble.start()
        if (!bleOk) lastError = "بلوتوث در دسترس نیست؛ دسترسی‌ها و روشن بودن بلوتوث را بررسی کنید"
        lan.start()
        log(
            if (useRoot) "روت در دسترس است — مسیر صدای مکالمه فعال می‌شود"
            else "روت در دسترس نیست — تماس/پیامک کار می‌کند، صدای مکالمه در حالت آزمایشی (بلندگو) تلاش می‌شود"
        )
        notifyUi()
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            stopRelay("سرویس متوقف شد", notifyLan = true)
        } catch (_: Exception) {
        }
        try {
            telephony.unregister()
        } catch (_: Exception) {
        }
        try {
            lan.stop()
        } catch (_: Exception) {
        }
        try {
            ble.stop()
        } catch (_: Exception) {
        }
        bleConnected = false
        advertising = false
        wsConnected = false
        resetSession()
        log("سرویس متوقف شد")
        notifyUi()
    }

    /** Stops the foreground service (which calls [stop]) — used by the app's Stop button. */
    fun stopFromUi(context: Context) {
        try {
            context.stopService(Intent(context, GatewayService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun resetSession() {
        sessionKey = null
        handshakeDone = false
        secureLink = false
        localPriv = null
        localNonce = ByteArray(0)
        iosNonce = null
    }

    private fun onBleConnection(connected: Boolean) {
        bleConnected = connected
        resetSession()
        if (!connected) {
            adbShellReady = false
            try {
                ble.clearQueue()
            } catch (_: Exception) {
            }
            if (audioActive) stopRelay("اتصال بلوتوث قطع شد", notifyLan = true)
        }
        notifyUi()
    }

    // ---- BLE framing ----

    private fun onBleFrame(frame: ByteArray) {
        if (frame.isEmpty()) return
        val key = sessionKey
        if (handshakeDone && key != null) {
            // A plain-text "hello" after the handshake means the iPhone restarted its session
            // (e.g. its notification subscription completed late). Re-run the handshake instead
            // of trying to decrypt it and silently dropping it.
            if ((frame[0].toInt() and 0xFF) == '{'.code) {
                val peek = String(frame, Charsets.UTF_8)
                if (peek.contains("\"hello\"")) {
                    log("BLE: درخواست هندشیک مجدد از آیفون")
                    resetSession()
                    handleJson(peek)
                    return
                }
            }
            val type = frame[0].toInt() and 0xFF
            if (frame.size <= 1 + 12 + 16) return
            val iv = frame.copyOfRange(1, 13)
            val body = frame.copyOfRange(13, frame.size)
            val plain = Crypto.aesGcmDecrypt(key, iv, body) ?: run {
                log("BLE: یک پیام رمزنگاری‌شده قابل باز شدن نبود")
                return
            }
            when (type) {
                Proto.FRAME_JSON -> handleJson(String(plain, Charsets.UTF_8))
                Proto.FRAME_BLE_AUDIO -> onBleAudio(plain)
            }
        } else {
            handleJson(String(frame, Charsets.UTF_8))
        }
    }

    @Synchronized
    private fun bleSend(payload: ByteArray) {
        if (!running) return
        synchronized(sendLock) {
            try {
                ble.send(payload)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendJson(obj: JSONObject) {
        val text = obj.toString().toByteArray(Charsets.UTF_8)
        val key = sessionKey
        if (handshakeDone && key != null) {
            val sealed = Crypto.aesGcmEncrypt(key, text)
            val frame = ByteArray(1 + sealed.size)
            frame[0] = Proto.FRAME_JSON.toByte()
            System.arraycopy(sealed, 0, frame, 1, sealed.size)
            bleSend(frame)
        } else {
            bleSend(text)
        }
    }

    private fun sendPlainJson(obj: JSONObject) {
        bleSend(obj.toString().toByteArray(Charsets.UTF_8))
    }

    // ---- Protocol ----

    @Synchronized
    private fun handleJson(text: String) {
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        val type = obj.optString("type", obj.optString("op", obj.optString("kind", "")))
        when (type) {
            "hello" -> handleHello(obj)
            "ping" -> sendJson(JSONObject().put("type", "pong"))
            "pong" -> {}
            "sync", "contacts_sync" -> sendSync()
            "dial" -> handleDial(obj)
            "hangup" -> handleHangup()
            "answer" -> handleAnswer()
            "audio_start" -> {
                val mode = obj.optString("mode", "auto")
                main.post { startRelay(mode) }
            }
            "audio_stop" -> stopRelay("انتقال صدا متوقف شد")
            "sms" -> handleSendSms(obj)
            "adb_ready" -> {
                val s = obj.optBoolean("shell", true)
                if (s != adbShellReady) {
                    adbShellReady = s
                    log(if (s) "حالت Wireless Debugging (ADB) فعال شد" else "حالت Wireless Debugging (ADB) غیرفعال شد")
                }
                sendGatewayInfo()
                notifyUi()
            }
            "set_sim_slot" -> {
                simSlot = obj.optInt("simSlot", -1)
                telephony.simSlot = simSlot
                sendGatewayInfo()
            }
            "dtmf" -> log("DTMF دریافت شد؛ بدون نقش دیالر پیش‌فرض قابل ارسال نیست")
            else -> {}
        }
    }

    private fun handleHello(obj: JSONObject) {
        try {
            val ephB64 = obj.optString("eph", "")
            val nonceB64 = obj.optString("nonce", "")
            val proofB64 = obj.optString("proof", "")
            if (ephB64.isEmpty() || nonceB64.isEmpty() || proofB64.isEmpty()) {
                log("هندشیک ناقص از آیفون")
                return
            }
            val peerPubRaw = Base64.decode(ephB64, Base64.DEFAULT)
            val peerNonce = Base64.decode(nonceB64, Base64.DEFAULT)
            val peerProof = Base64.decode(proofB64, Base64.DEFAULT)
            val expected = Crypto.hmacSha256(psk, peerPubRaw + peerNonce)
            if (!MessageDigest.isEqual(expected, peerProof)) {
                log("اثبات کلید آیفون نادرست بود")
                return
            }
            val peerPub = Crypto.parseX963(peerPubRaw)
            val kp = Crypto.newKeyPair()
            val myPub = Crypto.x963(kp.public)
            val myNonce = Crypto.randomBytes(16)
            val myProof = Crypto.hmacSha256(psk, myPub + myNonce)

            // shared = ECDH(androidPriv, iosPub); salt = iosNonce || androidNonce
            val shared = Crypto.ecdh(kp.private, peerPub)
            val salt = peerNonce + myNonce
            val info = Proto.HKDF_INFO.toByteArray(Charsets.UTF_8) + psk
            val key = Crypto.hkdfSha256(shared, salt, info, 32)

            // The gateway's hello must be sent in the clear (the iPhone completes the
            // handshake on it before it can decrypt anything).
            val hello = JSONObject()
                .put("type", "hello").put("op", "hello")
                .put("eph", Base64.encodeToString(myPub, Base64.NO_WRAP))
                .put("nonce", Base64.encodeToString(myNonce, Base64.NO_WRAP))
                .put("proof", Base64.encodeToString(myProof, Base64.NO_WRAP))
                .put("device", deviceId)
            sendPlainJson(hello)

            sessionKey = key
            handshakeDone = true
            secureLink = true
            localPriv = kp
            localNonce = myNonce
            iosNonce = peerNonce
            log("هندشیک امن با آیفون برقرار شد")
            sendGatewayInfo()
            notifyUi()
        } catch (e: Exception) {
            log("خطا در هندشیک: ${e.message}")
        }
    }

    private fun handleDial(obj: JSONObject) {
        val number = obj.optString("number", "").trim()
        if (number.isEmpty()) return
        val slot = if (obj.has("simSlot")) obj.optInt("simSlot", simSlot) else simSlot
        val cid = obj.optString("callId", "").ifEmpty { UUID.randomUUID().toString() }
        currentCallId = cid
        val name = telephony.lookupName(number)
        val ok = telephony.dial(number, slot)
        if (!ok) {
            sendJson(JSONObject().put("type", "end").put("state", "idle").put("callId", cid))
            return
        }
        sendJson(
            JSONObject().put("type", "outgoing").put("callId", cid).put("number", number)
                .put("name", name).put("simSlot", slot)
        )
    }

    private fun handleAnswer() {
        val ok = telephony.answer()
        log(if (ok) "پاسخ به تماس از آیفون" else "پاسخ به تماس ناموفق بود")
    }

    private fun handleHangup() {
        stopRelay("تماس پایان یافت")
        telephony.end()
    }

    private fun handleSendSms(obj: JSONObject) {
        val to = obj.optString("to", "").trim()
        val body = obj.optString("body", "")
        val msgId = obj.optString("messageId", "gw_" + System.currentTimeMillis())
        if (to.isEmpty() || body.isEmpty()) return
        val slot = if (obj.has("simSlot")) obj.optInt("simSlot", simSlot) else simSlot
        val ok = telephony.sendSms(to, body, msgId, slot)
        if (ok) {
            sendJson(
                JSONObject().put("type", "sms_sent").put("id", msgId).put("to", to)
                    .put("body", body).put("ts", System.currentTimeMillis())
            )
        } else {
            sendJson(
                JSONObject().put("type", "sms_status").put("messageId", msgId)
                    .put("status", "failed").put("detail", "send_failed")
            )
        }
    }

    private fun sendGatewayInfo() {
        val o = JSONObject()
            .put("type", "gateway_info")
            .put("battery", telephony.battery())
            .put("name", deviceName)
            .put("ips", JSONArray(localIps()))
            .put("lanPort", Proto.LAN_PORT)
            .put("simSlot", simSlot)
            .put("sims", telephony.simsJson())
            .put("shellReady", shellReady || adbShellReady)
            .put("adbShell", adbShellReady)
        sendJson(o)
    }

    private fun sendSync() {
        val o = JSONObject()
            .put("type", "sync")
            .put("sms", telephony.inboxJson(120))
            .put("calls", telephony.callLogJson(100))
            .put("name", deviceName)
            .put("battery", telephony.battery())
            .put("simSlot", simSlot)
            .put("ips", JSONArray(localIps()))
            .put("lanPort", Proto.LAN_PORT)
        sendJson(o)
        sendContacts()
        sendGatewayInfo()
    }

    private fun sendContacts() {
        val all = telephony.contactsJson()
        val pageSize = 100
        val total = if (all.length() == 0) 1 else (all.length() + pageSize - 1) / pageSize
        for (p in 0 until total) {
            val items = JSONArray()
            var i = p * pageSize
            val end = minOf((p + 1) * pageSize, all.length())
            while (i < end) {
                items.put(all.get(i))
                i++
            }
            sendJson(
                JSONObject().put("type", "contacts").put("page", p)
                    .put("totalPages", total).put("items", items)
            )
        }
    }

    // ---- Telephony events ----

    private val telephonyListener = object : Telephony.Listener {
        override fun onIncomingCall(number: String, name: String) {
            currentCallId = UUID.randomUUID().toString()
            val o = JSONObject()
                .put("type", "ring")
                .put("callId", currentCallId)
                .put("number", number)
                .put("name", name)
                .put("simSlot", simSlot)
                .put("ips", JSONArray(localIps()))
                .put("lanPort", Proto.LAN_PORT)
            main.post {
                sendJson(o)
                notifyUi()
            }
        }

        override fun onOffhook() {
            if (currentCallId == null) currentCallId = UUID.randomUUID().toString()
            val o = JSONObject().put("type", "end").put("state", "offhook").put("callId", currentCallId)
            main.post {
                sendJson(o)
                notifyUi()
            }
        }

        override fun onIdle() {
            val cid = currentCallId
            main.post {
                stopRelay("تماس پایان یافت")
                sendJson(JSONObject().put("type", "end").put("state", "idle").put("callId", cid ?: ""))
                currentCallId = null
                notifyUi()
            }
        }

        override fun onSmsReceived(from: String, name: String, body: String, ts: Long, id: String) {
            val o = JSONObject().put("type", "sms_received").put("id", id).put("from", from)
                .put("name", name).put("body", body).put("ts", ts)
            main.post {
                sendJson(o)
                notifyUi()
            }
        }

        override fun onSmsStatus(messageId: String, ok: Boolean, detail: String) {
            main.post {
                sendJson(
                    JSONObject().put("type", "sms_status").put("messageId", messageId)
                        .put("status", if (ok) "sent" else "failed").put("detail", detail)
                )
                notifyUi()
            }
        }

        override fun onLog(message: String) {
            log(message)
        }
    }

    // ---- Audio relay ----

    @Synchronized
    private fun startRelay(requested: String) {
        if (!running) return
        val mode = when {
            requested == "ble" -> if (bleConnected && handshakeDone) "ble" else ""
            lan.hasClient -> "lan"
            bleConnected && handshakeDone -> "ble"
            else -> ""
        }
        if (mode.isEmpty()) {
            audioActive = false
            audioMode = ""
            audioMessage = "مسیر ارتباطی برای صدا برقرار نیست"
            sendAudioRelay()
            notifyUi()
            return
        }
        if (audioActive && relayMode == mode) return
        stopEngineOnly()
        relayMode = mode
        downBuf.reset()
        upBuf.reset()
        val eng: AudioEngine = when {
            useRoot -> RootAudioEngine(app)
            adbShellReady -> AdbAgentAudioEngine(app) { port -> requestAdbAgent(port) }
            else -> InAppAudioEngine(app)
        }
        engine = eng
        var engineMessage: String? = null
        val ok = eng.start({ pcm -> onDownlinkPcm(pcm) }, { ok2, msg ->
            if (ok2) {
                engineMessage = msg
                return@start
            }
            main.post {
                if (engine === eng) {
                    audioActive = false
                    audioMode = ""
                    audioMessage = msg
                    sendAudioRelay()
                    notifyUi()
                }
            }
        })
        if (!ok) {
            engine = null
            audioActive = false
            audioMode = ""
            audioMessage = "صدای مکالمه در این گوشی در دسترس نیست"
            sendAudioRelay()
            notifyUi()
            return
        }
        val transport = if (mode == "lan") "Wi-Fi/هات‌اسپات" else "بلوتوث"
        audioActive = true
        audioMode = mode
        audioMessage = engineMessage?.let { "$it — مسیر: $transport" }
            ?: "مکالمه از طریق $transport فعال شد"
        log("صدا: $audioMessage")
        sendAudioRelay()
        notifyUi()
    }

    private fun requestAdbAgent(port: Int) {
        log("درخواست اجرای عامل صدا از طریق ADB (پورت $port)")
        sendJson(JSONObject().put("type", "adb_launch_agent").put("port", port))
    }

    @Synchronized
    private fun stopRelay(message: String, notifyLan: Boolean = false) {
        stopEngineOnly()
        relayMode = ""
        downBuf.reset()
        upBuf.reset()
        audioActive = false
        audioMode = ""
        audioMessage = message
        try {
            ble.clearQueue()
        } catch (_: Exception) {
        }
        try {
            sendAudioRelay()
        } catch (_: Exception) {
        }
        // Only tell the LAN client the relay is gone when the transport died on our side;
        // for a normal call end the iPhone stops its relay from the call event itself, so
        // an "audio_stop" here would make it fall back to BLE and restart the relay.
        try {
            if (notifyLan && lan.hasClient) {
                lan.sendText(JSONObject().put("type", "audio_stop").toString())
            }
        } catch (_: Exception) {
        }
        notifyUi()
    }

    private fun stopEngineOnly() {
        try {
            engine?.stop()
        } catch (_: Exception) {
        }
        engine = null
    }

    private fun sendAudioRelay() {
        val o = JSONObject()
            .put("type", "audio_relay")
            .put("active", audioActive)
            .put("mode", audioMode)
            .put("message", audioMessage)
        sendJson(o)
    }

    /** PCM16 @16 kHz chunks from the downlink capture. */
    @Synchronized
    private fun onDownlinkPcm(pcm: ByteArray) {
        if (!audioActive) return
        val mode = relayMode
        try {
            downBuf.write(pcm)
            if (mode == "lan") {
                while (downBuf.size() >= 1280) {
                    val all = downBuf.toByteArray()
                    val frame = all.copyOfRange(0, 1280)
                    downBuf.reset()
                    downBuf.write(all, 1280, all.size - 1280)
                    sendLanAudio(frame)
                }
            } else {
                while (downBuf.size() >= 960) {
                    val all = downBuf.toByteArray()
                    val frame = all.copyOfRange(0, 960)
                    downBuf.reset()
                    downBuf.write(all, 960, all.size - 960)
                    val samples8k = ImaAdpcm.downsample16kTo8k(frame)
                    sendBleAudio(ImaAdpcm.encode(samples8k))
                }
            }
        } catch (_: Exception) {
        }
    }

    /** PCM16 @16 kHz chunks coming from the iPhone. */
    @Synchronized
    private fun onUplinkPcm(pcm: ByteArray) {
        if (!audioActive) return
        val eng = engine ?: return
        try {
            upBuf.write(pcm)
            while (upBuf.size() >= 640) {
                val all = upBuf.toByteArray()
                val chunk = all.copyOfRange(0, 640)
                upBuf.reset()
                upBuf.write(all, 640, all.size - 640)
                eng.writeUplink(chunk)
            }
        } catch (_: Exception) {
        }
    }

    private fun sendLanAudio(pcm40: ByteArray) {
        if (!lan.hasClient) return
        val sealed = Crypto.aesGcmEncrypt(psk, pcm40)
        val frame = ByteArray(2 + sealed.size)
        frame[0] = Proto.FRAME_LAN_AUDIO.toByte()
        frame[1] = 0
        System.arraycopy(sealed, 0, frame, 2, sealed.size)
        lan.sendBinary(frame)
    }

    private fun sendBleAudio(adpcm: ByteArray) {
        val key = sessionKey ?: return
        if (!handshakeDone) return
        val sealed = Crypto.aesGcmEncrypt(key, adpcm)
        val frame = ByteArray(1 + sealed.size)
        frame[0] = Proto.FRAME_BLE_AUDIO.toByte()
        System.arraycopy(sealed, 0, frame, 1, sealed.size)
        bleSend(frame)
    }

    private fun onBleAudio(adpcm: ByteArray) {
        if (!audioActive || relayMode != "ble") return
        val samples8k = ImaAdpcm.decode(adpcm)
        if (samples8k.isEmpty()) return
        onUplinkPcm(ImaAdpcm.upsample8kTo16k(samples8k))
    }

    private fun onLanBinary(data: ByteArray) {
        if (data.size <= 2 + 12 + 16) return
        if ((data[0].toInt() and 0xFF) != Proto.FRAME_LAN_AUDIO) return
        val iv = data.copyOfRange(2, 14)
        val body = data.copyOfRange(14, data.size)
        val plain = Crypto.aesGcmDecrypt(psk, iv, body) ?: return
        if (relayMode == "lan") onUplinkPcm(plain)
    }

    private fun onLanText(text: String) {
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        when (obj.optString("type")) {
            "audio_start" -> main.post { startRelay("lan") }
            "audio_stop" -> main.post { stopRelay("انتقال صدا متوقف شد") }
            "ping" -> lan.sendText(JSONObject().put("type", "pong").toString())
        }
    }

    // ---- UI helpers ----

    private fun log(msg: String) {
        lastLog = msg
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        synchronized(logLines) {
            logLines.addLast("[$stamp] $msg")
            while (logLines.size > 60) logLines.removeFirst()
        }
        main.post { notifyUi() }
    }

    private fun notifyUi() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchUi()
        } else {
            main.post { dispatchUi() }
        }
    }

    private fun dispatchUi() {
        for (l in listeners) {
            try {
                l.onChanged()
            } catch (_: Exception) {
            }
        }
    }
}
