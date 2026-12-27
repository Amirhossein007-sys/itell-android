package com.itellios.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Telephony side of the gateway: call state, answering/ending/dialing,
 * SMS send/receive, contacts and call-log queries.
 */
class Telephony(private val ctx: Context) {
    interface Listener {
        fun onIncomingCall(number: String, name: String)
        fun onOffhook()
        fun onIdle()
        fun onSmsReceived(from: String, name: String, body: String, ts: Long, id: String)
        fun onSmsStatus(messageId: String, ok: Boolean, detail: String)
        fun onLog(message: String)
    }

    var listener: Listener? = null
    private var registered = false
    private var lastState = TelephonyManager.CALL_STATE_IDLE

    var simSlot: Int = -1
        set(value) {
            field = value
            ctx.getSharedPreferences("gw", Context.MODE_PRIVATE).edit().putInt("simSlot", value).apply()
        }

    init {
        simSlot = ctx.getSharedPreferences("gw", Context.MODE_PRIVATE).getInt("simSlot", -1)
    }

    private val telecom: TelecomManager?
        get() = ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

    private val telephony: TelephonyManager?
        get() = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val subs: SubscriptionManager?
        get() = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager

    private fun has(permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // ---- Registration ----

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            addAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            addAction(ACTION_SMS_SENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // System telephony/SMS broadcasts come from outside the app, so the
                // receiver must be exported (these broadcasts are protected by the OS).
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
            registered = true
        } catch (e: Exception) {
            listener?.onLog("ثبت گیرنده تلفنی ناموفق بود: ${e.message}")
        }
    }

    fun unregister() {
        if (!registered) return
        try {
            ctx.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        registered = false
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                TelephonyManager.ACTION_PHONE_STATE_CHANGED -> handlePhoneState(intent)
                Telephony.Sms.Intents.SMS_RECEIVED_ACTION -> handleIncomingSms(intent)
                ACTION_SMS_SENT -> {
                    val id = intent.getStringExtra("messageId") ?: ""
                    val ok = resultCode == Activity.RESULT_OK
                    listener?.onSmsStatus(id, ok, if (ok) "sent" else "error_$resultCode")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun handlePhoneState(intent: Intent) {
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                val num = number.ifEmpty { latestIncomingNumber() }
                listener?.onIncomingCall(num, lookupName(num))
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (lastState != TelephonyManager.CALL_STATE_OFFHOOK) listener?.onOffhook()
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (lastState != TelephonyManager.CALL_STATE_IDLE) listener?.onIdle()
            }
        }
        lastState = when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            else -> TelephonyManager.CALL_STATE_IDLE
        }
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingSms(intent: Intent) {
        val format = intent.getStringExtra("format")
        val pdus = intent.extras?.get("pdus") as? Array<*> ?: return
        for (pdu in pdus) {
            val bytes = pdu as? ByteArray ?: continue
            try {
                val msg = SmsMessage.createFromPdu(bytes, format)
                val from = msg.displayOriginatingAddress ?: continue
                val body = msg.displayMessageBody ?: ""
                val ts = msg.timestampMillis
                val id = "sms_${ts}_${from.hashCode()}"
                listener?.onSmsReceived(from, lookupName(from), body, ts, id)
            } catch (_: Exception) {
            }
        }
    }

    private fun latestIncomingNumber(): String {
        if (!has(Manifest.permission.READ_CALL_LOG)) return ""
        var c: Cursor? = null
        try {
            c = ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                null, null, CallLog.Calls.DATE + " DESC"
            )
            if (c != null && c.moveToFirst()) {
                val date = c.getLong(1)
                if (System.currentTimeMillis() - date < 30_000) return c.getString(0) ?: ""
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return ""
    }

    // ---- Call control ----

    @SuppressLint("MissingPermission")
    fun answer(): Boolean {
        return try {
            val tm = telecom ?: return false
            tm.acceptRingingCall()
            true
        } catch (e: Exception) {
            listener?.onLog("پاسخ به تماس ناموفق بود: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun end(): Boolean {
        return try {
            val tm = telecom ?: return false
            if (Build.VERSION.SDK_INT >= 28) {
                tm.endCall()
                true
            } else {
                false
            }
        } catch (e: Exception) {
            listener?.onLog("قطع تماس ناموفق بود: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun dial(number: String, slot: Int): Boolean {
        return try {
            val tm = telecom ?: return false
            val uri = Uri.fromParts("tel", number, null)
            val extras = Bundle()
            val handle = phoneAccountForSlot(slot)
            if (handle != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            try {
                tm.placeCall(uri, extras)
            } catch (_: SecurityException) {
                // Choosing a non-default SIM needs the dialer role; fall back to the default SIM.
                tm.placeCall(uri, Bundle())
            }
            true
        } catch (e: Exception) {
            listener?.onLog("شماره‌گیری ناموفق بود: ${e.message}")
            false
        }
    }

    private fun phoneAccountForSlot(slot: Int): PhoneAccountHandle? {
        if (slot < 0) return null
        return try {
            val subId = subIdForSlot(slot) ?: return null
            val tm = telecom ?: return null
            tm.callCapablePhoneAccounts.firstOrNull { it.id == subId.toString() }
        } catch (_: Exception) {
            null
        }
    }

    private fun subIdForSlot(slot: Int): Int? {
        return try {
            val list = subs?.activeSubscriptionInfoList ?: return null
                        list.firstOrNull { it.simSlotIndex == slot }?.subscriptionId

        } catch (_: Exception) {
            null
        }
    }

    // ---- SMS ----

    @Suppress("DEPRECATION")
    private fun smsManagerFor(slot: Int): SmsManager? {
        val base = if (Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        } ?: return null
        if (slot < 0) return base
        val subId = subIdForSlot(slot) ?: return base
        return try {
            if (Build.VERSION.SDK_INT >= 31) base.createForSubscriptionId(subId)
            else SmsManager.getSmsManagerForSubscriptionId(subId)
        } catch (_: Exception) {
            base
        }
    }

    @SuppressLint("MissingPermission")
    fun sendSms(to: String, body: String, messageId: String, slot: Int): Boolean {
        return try {
            val mgr = smsManagerFor(slot) ?: return false
            val parts = mgr.divideMessage(body)
            val intent = Intent(ACTION_SMS_SENT)
                .setPackage(ctx.packageName)
                .putExtra("messageId", messageId)
            val sentIntent = PendingIntent.getBroadcast(
                ctx,
                messageId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (parts.size > 1) {
                val sentList = ArrayList<PendingIntent>()
                for (i in parts.indices) sentList.add(sentIntent)
                mgr.sendMultipartTextMessage(to, null, parts, sentList, null)
            } else {
                mgr.sendTextMessage(to, null, body, sentIntent, null)
            }
            true
        } catch (e: Exception) {
            listener?.onLog("ارسال پیامک ناموفق بود: ${e.message}")
            false
        }
    }

    // ---- Data for sync ----

    fun lookupName(number: String): String {
        if (number.isEmpty() || !has(Manifest.permission.READ_CONTACTS)) return ""
        var c: Cursor? = null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)
            )
            c = ctx.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )
            if (c != null && c.moveToFirst()) c.getString(0) ?: "" else ""
        } catch (_: Exception) {
            ""
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun contactsJson(): JSONArray {
        val arr = JSONArray()
        if (!has(Manifest.permission.READ_CONTACTS)) return arr
        var c: Cursor? = null
        try {
            c = ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )
            if (c != null) {
                val seen = HashSet<String>()
                while (c.moveToNext() && arr.length() < 3000) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: ""
                    val number = c.getString(2) ?: continue
                    if (!seen.add("$id|$number")) continue
                    arr.put(JSONObject().put("id", id).put("name", name).put("number", number))
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return arr
    }

    fun callLogJson(limit: Int): JSONArray {
        val arr = JSONArray()
        if (!has(Manifest.permission.READ_CALL_LOG)) return arr
        var c: Cursor? = null
        try {
            c = ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE, CallLog.Calls.DATE
                ),
                null, null, CallLog.Calls.DATE + " DESC"
            )
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    val type = c.getInt(3)
                    val kind = when (type) {
                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        else -> "incoming"
                    }
                    arr.put(
                        JSONObject()
                            .put("id", "call_${c.getLong(0)}")
                            .put("number", c.getString(1) ?: "")
                            .put("name", c.getString(2) ?: "")
                            .put("kind", kind)
                            .put("ts", c.getLong(4))
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return arr
    }

    fun inboxJson(limit: Int): JSONArray {
        val arr = JSONArray()
        if (!has(Manifest.permission.READ_SMS)) return arr
        var c: Cursor? = null
        try {
            c = ctx.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf("_id", "address", "body", "date", "type"),
                null, null, "date DESC"
            )
            if (c != null) {
                while (c.moveToNext() && arr.length() < limit) {
                    val type = c.getInt(4)
                    if (type != Telephony.Sms.MESSAGE_TYPE_INBOX && type != Telephony.Sms.MESSAGE_TYPE_SENT) continue
                    val out = type == Telephony.Sms.MESSAGE_TYPE_SENT
                    val address = c.getString(1) ?: continue
                    val item = JSONObject()
                        .put("id", "sms_${c.getLong(0)}")
                        .put("body", c.getString(2) ?: "")
                        .put("ts", c.getLong(3))
                        .put("out", out)
                        .put("name", lookupName(address))
                    if (out) item.put("to", address).put("from", address) else item.put("from", address)
                    arr.put(item)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return arr
    }

    fun simsJson(): JSONArray {
        val arr = JSONArray()
        try {
            val list = subs?.activeSubscriptionInfoList ?: return arr
            for (info in list) {
                arr.put(
                    JSONObject()
                                                .put("slotIndex", info.simSlotIndex)
                        .put("displayName", info.displayName?.toString() ?: "")
                        .put("carrierName", info.carrierName?.toString() ?: "")
                        .put("number", if (has(Manifest.permission.READ_PHONE_NUMBERS)) (info.number ?: "") else "")
                )
            }
        } catch (_: Exception) {
        }
        return arr
    }

    fun battery(): Int {
        return try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    companion object {
        const val ACTION_SMS_SENT = "com.itellios.gateway.SMS_SENT"
    }
}
