package com.itellios.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the GSM downlink (remote party) and injects audio into the uplink.
 * Android does not expose call audio to normal apps, so two strategies are tried:
 *  1) RootAudioEngine  - runs a helper process via `su` (works on rooted phones).
 *  2) InAppAudioEngine - direct AudioRecord(VOICE_DOWNLINK); works on a few ROMs only.
 */
interface AudioEngine {
    val label: String
    fun start(onDownlink: (ByteArray) -> Unit, onStatus: (Boolean, String) -> Unit): Boolean
    fun writeUplink(pcm16k: ByteArray)
    fun stop()
}

class InAppAudioEngine(private val appContext: Context) : AudioEngine {
    override val label = "in-app"
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    @Volatile private var running = false
    private var speakerWasOn = false
    private var micMode = false

    companion object {
        /** Optional Qualcomm/MTK hook that mixes a voice-communication track into the call uplink. */
        fun enableIncallMusic(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val m = android.media.AudioManager::class.java.getMethod("setParameters", String::class.java)
                m.invoke(am, "incall_music_enabled=true")
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun start(onDownlink: (ByteArray) -> Unit, onStatus: (Boolean, String) -> Unit): Boolean {
        return try {
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            // 1) Direct call-downlink capture (works on a few ROMs / with privileged perms only)
            var rec = newRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK, maxOf(minBuf, 3200))
            micMode = false
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                // 2) Speakerphone mode: the call is routed to the loudspeaker and the microphone
                //    captures both parties. Not studio quality, but the only no-root option.
                rec = newRecord(MediaRecorder.AudioSource.MIC, maxOf(minBuf, 3200))
                micMode = true
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                onStatus(false, "ضبط صدا در این گوشی مجاز نیست")
                return false
            }
            val trk = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(16000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(3200)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (micMode) {
                enableIncallMusic(appContext)
                try {
                    speakerWasOn = am.isSpeakerphoneOn
                    am.setSpeakerphoneOn(true)
                } catch (_: Throwable) {
                }
            }
            rec.startRecording()
            trk.play()
            record = rec
            track = trk
            running = true
            Thread {
                val buf = ByteArray(640)
                try {
                    while (running) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) break
                        onDownlink(buf.copyOf(n))
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            onStatus(
                true,
                if (micMode) "حالت بلندگو: صدای مکالمه از بلندگوی گوشی ضبط می‌شود (بدون روت)"
                else "صدای تماس مستقیماً ضبط می‌شود"
            )
            true
        } catch (e: Exception) {
            onStatus(false, "ضبط صدای تماس در این گوشی مجاز نیست (${e.javaClass.simpleName})")
            false
        }
    }

    private fun newRecord(source: Int, bufBytes: Int): AudioRecord =
        AudioRecord(
            source,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes
        )

    override fun writeUplink(pcm16k: ByteArray) {
        try {
            track?.write(pcm16k, 0, pcm16k.size)
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        running = false
        if (micMode) {
            try {
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                if (!speakerWasOn) am.setSpeakerphoneOn(false)
            } catch (_: Throwable) {
            }
        }
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        try {
            track?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.release()
        } catch (_: Exception) {
        }
        record = null
        track = null
    }
}

/**
 * Runs ShellAudio (a class inside this APK) as root through `app_process`.
 * The helper captures VOICE_DOWNLINK and plays the uplink stream, talking to us
 * over a localhost TCP socket with length-prefixed PCM frames.
 */
class RootAudioEngine(private val appContext: Context) : AudioEngine {
    override val label = "root-shell"
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var process: Process? = null
    @Volatile private var running = false

    companion object {
        fun hasRoot(): Boolean {
            return try {
                val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                p.waitFor()
                text.contains("uid=0")
            } catch (_: Exception) {
                false
            }
        }

        private fun runSu(cmd: String) {
            try {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                p.inputStream.bufferedReader().readText()
                p.waitFor()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun start(onDownlink: (ByteArray) -> Unit, onStatus: (Boolean, String) -> Unit): Boolean {
        return try {
            val apk = appContext.applicationInfo.sourceDir
            val port = ServerSocket(0).use { it.localPort }
            runSu("cp '$apk' /data/local/tmp/itell-gateway.apk && chmod 644 /data/local/tmp/itell-gateway.apk")
            val p = ProcessBuilder(
                "su", "-c",
                "CLASSPATH=/data/local/tmp/itell-gateway.apk app_process /system/bin com.itellios.gateway.ShellAudio $port"
            ).redirectErrorStream(true).start()
            process = p
            var sock: Socket? = null
            for (i in 0 until 40) {
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress("127.0.0.1", port), 250)
                    sock = s
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            if (sock == null) {
                p.destroy()
                onStatus(false, "پروسه صدای روت اجرا نشد")
                return false
            }
            sock.tcpNoDelay = true
            socket = sock
            out = DataOutputStream(sock.getOutputStream())
            running = true
            val input = DataInputStream(sock.getInputStream())
            Thread {
                try {
                    while (running) {
                        // ShellAudio writes frames with DataOutputStream.writeInt (big-endian).
                        val n = input.readInt()
                        if (n <= 0 || n > 64000) break
                        val buf = ByteArray(n)
                        input.readFully(buf)
                        onDownlink(buf)
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            onStatus(true, "صدای تماس از مسیر روت منتقل می‌شود")
            true
        } catch (e: Exception) {
            onStatus(false, "اجرای مسیر روت ناموفق بود: ${e.message}")
            false
        }
    }

    override fun writeUplink(pcm16k: ByteArray) {
        val o = out ?: return
        try {
            synchronized(this) {
                o.writeInt(pcm16k.size)
                o.write(pcm16k)
                o.flush()
            }
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        socket = null
        out = null
        process = null
    }
}

/**
 * Same helper as [RootAudioEngine], but the ShellAudio process is launched by the
 * iPhone over ADB (Wireless debugging) instead of `su`. The shell uid (2000) holds
 * CAPTURE_AUDIO_OUTPUT, so call audio works without root once ADB is paired.
 */
class AdbAgentAudioEngine(
    private val appContext: Context,
    private val requestAgent: (Int) -> Unit
) : AudioEngine {
    override val label = "adb-shell"
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    @Volatile private var running = false

    override fun start(onDownlink: (ByteArray) -> Unit, onStatus: (Boolean, String) -> Unit): Boolean {
        val port = try {
            ServerSocket(0).use { it.localPort }
        } catch (e: Exception) {
            onStatus(false, "پیدا کردن پورت محلی ناموفق بود")
            return false
        }
        running = true
        Thread {
            try {
                requestAgent(port)
                var sock: Socket? = null
                for (i in 0 until 100) {
                    if (!running) break
                    try {
                        val s = Socket()
                        s.connect(InetSocketAddress("127.0.0.1", port), 250)
                        sock = s
                        break
                    } catch (_: Exception) {
                        try {
                            Thread.sleep(150)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                if (sock == null) {
                    if (running) onStatus(false, "عامل صدای ADB اجرا نشد؛ اتصال Wireless Debugging را بررسی کنید")
                    return@Thread
                }
                sock.tcpNoDelay = true
                socket = sock
                out = DataOutputStream(sock.getOutputStream())
                val input = DataInputStream(sock.getInputStream())
                Thread {
                    try {
                        while (running) {
                            // ShellAudio writes frames with DataOutputStream.writeInt (big-endian).
                            val n = input.readInt()
                            if (n <= 0 || n > 64000) break
                            val buf = ByteArray(n)
                            input.readFully(buf)
                            onDownlink(buf)
                        }
                    } catch (_: Exception) {
                    }
                    if (running) onStatus(false, "مسیر صدای ADB قطع شد")
                }.apply {
                    isDaemon = true
                    start()
                }
                onStatus(true, "صدای تماس از مسیر Wireless Debugging (ADB) منتقل می‌شود")
            } catch (e: Exception) {
                if (running) onStatus(false, "اجرای مسیر ADB ناموفق بود: ${e.message}")
            }
        }.apply {
            isDaemon = true
            start()
        }
        return true
    }

    override fun writeUplink(pcm16k: ByteArray) {
        val o = out ?: return
        try {
            synchronized(this) {
                o.writeInt(pcm16k.size)
                o.write(pcm16k)
                o.flush()
            }
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        out = null
    }
}

/**
 * Helper executed as root: `app_process ... com.itellios.gateway.ShellAudio <port>`.
 * Uses only framework APIs so it can run from this APK's classes.dex.
 */
class ShellAudio {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val port = args.firstOrNull()?.toIntOrNull() ?: return
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress("127.0.0.1", port))
                val socket = server.accept()
                socket.tcpNoDelay = true
                val out = DataOutputStream(socket.getOutputStream())
                val input = DataInputStream(socket.getInputStream())

                // Qualcomm: route a voice-communication track into the uplink path.
                try {
                    val audioSystem = Class.forName("android.media.AudioSystem")
                    val setParams = audioSystem.getMethod("setParameters", String::class.java)
                    setParams.invoke(null, "incall_music_enabled=true")
                } catch (_: Throwable) {
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_DOWNLINK,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 3200)
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    socket.close()
                    return
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(16000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(3200)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                rec.startRecording()
                track.play()

                val running = AtomicBoolean(true)
                Thread {
                    try {
                        while (running.get()) {
                            val len = input.readInt()
                            if (len <= 0 || len > 64000) break
                            val buf = ByteArray(len)
                            input.readFully(buf)
                            track.write(buf, 0, buf.size)
                        }
                    } catch (_: Exception) {
                    }
                    running.set(false)
                }.apply {
                    isDaemon = true
                    start()
                }

                val buf = ByteArray(640)
                while (running.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) break
                    out.writeInt(n)
                    out.write(buf, 0, n)
                    out.flush()
                }
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                try {
                    rec.release()
                } catch (_: Exception) {
                }
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                try {
                    track.release()
                } catch (_: Exception) {
                }
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }
}
