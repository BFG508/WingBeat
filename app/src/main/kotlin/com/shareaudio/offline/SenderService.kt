package com.shareaudio.offline

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Arrays
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SenderService : Service() {

    /** Startup failure with an English [message] for diagnostics and a Spanish [uiMessage] for the user. */
    private class SenderStartException(message: String, val uiMessage: String) : Exception(message)

    companion object {
        const val EXTRA_CODE = "c"
        const val EXTRA_DATA = "d"
        private const val PREF_SAVED_PIN = "saved_pin"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        @Volatile var isRunning = false
        @Volatile var isSilent = true
        @Volatile var peerConnected = false
        @Volatile var audioLevel = 0
        @Volatile var currentPin = ""
        @Volatile var statusMessage = "Detenido"
        @Volatile var hotspotSsid = ""
        @Volatile var hotspotPass = ""

        private var hotspotRes: WifiManager.LocalOnlyHotspotReservation? = null

        fun startAutoHotspot(ctx: Context, onReady: () -> Unit) {
            if (hotspotRes != null) {
                onReady()
                return
            }
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm == null) {
                onReady()
                return
            }
            val hasHotspotPerm = if (Build.VERSION.SDK_INT >= 33) {
                ctx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
            } else {
                ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            }
            if (!hasHotspotPerm) {
                hotspotSsid = ""
                hotspotPass = ""
                onReady()
                return
            }
            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        hotspotRes = res
                        var s: String? = null
                        var p: String? = null
                        if (Build.VERSION.SDK_INT >= 30) {
                            val cfg = res.softApConfiguration
                            s = if (Build.VERSION.SDK_INT >= 33 && cfg.wifiSsid != null) {
                                cfg.wifiSsid.toString()
                            } else {
                                @Suppress("DEPRECATION")
                                cfg.ssid
                            }
                            p = cfg.passphrase
                        } else {
                            @Suppress("DEPRECATION")
                            val wc = res.wifiConfiguration
                            if (wc != null) {
                                @Suppress("DEPRECATION")
                                s = wc.SSID
                                @Suppress("DEPRECATION")
                                p = wc.preSharedKey
                            }
                        }
                        hotspotSsid = stripQuotes(s)
                        hotspotPass = stripQuotes(p)
                        onReady()
                    }

                    override fun onStopped() {
                        stopAutoHotspot()
                    }

                    override fun onFailed(reason: Int) {
                        hotspotSsid = ""
                        hotspotPass = ""
                        onReady()
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (_: Throwable) {
                hotspotSsid = ""
                hotspotPass = ""
                onReady()
            }
        }

        fun rotatePin(ctx: Context): Boolean {
            val newPin = NetworkUtils.generatePin()
            val ok = !isRunning || AudioEngine.nativeSenderRotatePin(newPin)
            if (ok) {
                SecurePrefs.putSecret(ctx, PREF_SAVED_PIN, newPin)
                currentPin = newPin
            }
            return ok
        }

        fun resetSavedPin(ctx: Context) {
            SecurePrefs.remove(ctx, PREF_SAVED_PIN)
        }

        fun stopAutoHotspot() {
            val r = hotspotRes
            hotspotRes = null
            hotspotSsid = ""
            hotspotPass = ""
            if (r != null) {
                try {
                    r.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun stripQuotes(s: String?): String {
            if (s == null || s == "null") return ""
            val t = s.trim()
            return if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
                t.substring(1, t.length - 1)
            } else {
                t
            }
        }
    }

    private var mp: MediaProjection? = null
    private var rec: AudioRecord? = null
    private var dSock: DatagramSocket? = null
    private var hSock: ServerSocket? = null
    private var wl: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var hsPool: ExecutorService? = null
    private var acceptThread: Thread? = null
    private var discThread: Thread? = null
    private var capThread: Thread? = null

    @Volatile private var stopReq = false
    private val sessionGen = AtomicInteger(0)
    private var sid: ByteArray? = null
    private var pkBytes: ByteArray? = null
    @Volatile private var activeIp: InetAddress? = null
    @Volatile private var activeStartMs: Long = 0L
    private val rateLimiter = HandshakeRateLimiter()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || AudioEngine.ACTION_STOP == intent.action) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Invariant #1 (Android 14+): startForeground with MEDIA_PROJECTION BEFORE getMediaProjection
        AudioEngine.startFg(
            this, 1, "sa_send", "Emisor de WingBeat",
            "Emisor de WingBeat", "Compartiendo audio cifrado",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
        )
        if (isRunning) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT < 29) {
            statusMessage = "Emitir requiere Android 10 o superior"
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        if (code != Activity.RESULT_OK || data == null) {
            statusMessage = "Permiso denegado"
            stopSelf()
            return START_NOT_STICKY
        }

        val myGen = sessionGen.incrementAndGet()
        stopReq = false
        isRunning = true
        audioLevel = 0
        isSilent = true
        peerConnected = false
        activeIp = null
        rateLimiter.clearAll()
        AudioEngine.nativeSetSenderGain(AudioEngine.secondaryVol / 100f)

        val pin = try {
            var stored = SecurePrefs.getSecret(this, PREF_SAVED_PIN)
            if (!NetworkUtils.isValidPin(stored)) {
                stored = NetworkUtils.generatePin()
                SecurePrefs.putSecret(this, PREF_SAVED_PIN, stored)
            }
            stored
        } catch (t: Throwable) {
            statusMessage = "Error al preparar el PIN (${t.javaClass.simpleName})"
            stopSelf()
            return START_NOT_STICKY
        }

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WB::S").apply {
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val wifiMode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(wifiMode, "WB::WifiS").apply {
                    acquire()
                }
            }
        } catch (_: Exception) {
        }

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        mp = mpm?.getMediaProjection(code, data)
        if (mp == null) {
            statusMessage = "Error MediaProjection"
            stopSelf()
            return START_NOT_STICKY
        }
        mp?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (!stopReq) statusMessage = "Captura detenida"
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        try {
            // Rust starts UDP + generates ML-KEM-768 keypair internally; only public key + SID cross JNI
            val pkAndSid = AudioEngine.nativeSenderStart(AudioEngine.AUDIO_PORT, pin)
                ?: throw SenderStartException(
                    "Failed to start post-quantum Rust engine",
                    "No se pudo iniciar el motor Rust poscuántico"
                )
            if (pkAndSid.size != NetworkUtils.PK_BYTES + NetworkUtils.SID_BYTES) {
                throw SenderStartException("Invalid public key length", "Longitud de clave pública no válida")
            }
            pkBytes = pkAndSid.copyOfRange(0, NetworkUtils.PK_BYTES)
            sid = pkAndSid.copyOfRange(NetworkUtils.PK_BYTES, pkAndSid.size)
            currentPin = pin

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SenderStartException("RECORD_AUDIO permission not granted", "Permiso de grabación no concedido")
            }
            val createdRec = createPlaybackCaptureRecord(mp!!)
            if (createdRec.state != AudioRecord.STATE_INITIALIZED) {
                try { createdRec.release() } catch (_: Exception) {}
                throw SenderStartException(
                    "AudioRecord playback capture failed to initialize",
                    "No se pudo inicializar la captura de audio en este dispositivo"
                )
            }
            rec = createdRec

            dSock = DatagramSocket(null).apply {
                broadcast = true
                reuseAddress = true
                bind(InetSocketAddress(AudioEngine.DISCOVERY_PORT))
            }
            hSock = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(AudioEngine.HANDSHAKE_PORT))
            }
            rec?.startRecording()
            if (!stopReq) statusMessage = "Esperando conexión"
            startThreads(myGen)
        } catch (e: SenderStartException) {
            statusMessage = "Error: ${e.uiMessage}"
            stopSelf()
        } catch (t: Throwable) {
            statusMessage = "Error al iniciar la emisión (${t.javaClass.simpleName})"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun createPlaybackCaptureRecord(projection: MediaProjection): AudioRecord {
        if (Build.VERSION.SDK_INT < 29) {
            throw SenderStartException("Playback capture requires Android 10+", "Emitir requiere Android 10 o superior")
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SenderStartException("RECORD_AUDIO permission not granted", "Permiso de grabación no concedido")
        }
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AudioEngine.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            AudioEngine.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val buf = if (minBuf > 0) maxOf(minBuf, AudioEngine.PCM_BYTES * 2) else AudioEngine.PCM_BYTES * 4
        return AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(buf)
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
    }

    private fun startThreads(myGen: Int) {
        val pool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "WB-PQ-Client").apply { isDaemon = true }
        }
        hsPool = pool

        acceptThread = Thread({
            while (!stopReq && sessionGen.get() == myGen) {
                val hs = hSock ?: break
                if (hs.isClosed) break
                try {
                    val c = hs.accept()
                    val ip = c.inetAddress
                    if (!NetworkUtils.isPrivateIp(ip)) {
                        c.close()
                        continue
                    }
                    val now = System.currentTimeMillis()
                    if (rateLimiter.isLockedOut(ip, now)) {
                        c.close()
                        continue
                    }
                    try {
                        pool.execute { handleHandshakeClient(c, ip, myGen) }
                    } catch (_: Throwable) {
                        c.close()
                    }
                } catch (_: Exception) {
                }
            }
        }, "WB-PQ-Accept").apply {
            isDaemon = true
            start()
        }

        discThread = Thread({
            val b = ByteArray(256)
            var last = 0L
            while (!stopReq && sessionGen.get() == myGen) {
                val ds = dSock ?: break
                if (ds.isClosed) break
                try {
                    val p = DatagramPacket(b, b.size)
                    ds.receive(p)
                    val now = System.currentTimeMillis()
                    if (!NetworkUtils.isPrivateIp(p.address) || now - last < 500L) continue
                    val msg = String(p.data, p.offset, p.length, Charsets.UTF_8).trim()
                    if (msg == AudioEngine.DISCOVER_MSG) {
                        last = now
                        val r = AudioEngine.HERE_MSG.toByteArray(Charsets.UTF_8)
                        ds.send(DatagramPacket(r, r.size, p.address, p.port))
                    }
                } catch (_: Exception) {
                }
            }
        }, "WB-Disc").apply {
            isDaemon = true
            start()
        }

        capThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val pcmBuf = ByteArray(AudioEngine.PCM_BYTES)
            var lastAudio = System.currentTimeMillis()
            while (!stopReq && sessionGen.get() == myGen) {
                val ar = rec ?: break
                val n = ar.read(pcmBuf, 0, AudioEngine.PCM_BYTES, AudioRecord.READ_BLOCKING)
                if (stopReq || sessionGen.get() != myGen || n < 0) break
                if (n == 0) continue
                val res = AudioEngine.nativeSendAudio(pcmBuf, n)
                val hasPeer = (res ushr 8) != 0
                peerConnected = hasPeer
                val lvl = res and 0xFF
                audioLevel = lvl
                val now = System.currentTimeMillis()
                if (lvl > 0) {
                    lastAudio = now
                    isSilent = false
                } else if (now - lastAudio > 1800) {
                    isSilent = true
                }
                if (!hasPeer && activeIp != null && now - activeStartMs > 5000L) {
                    activeIp = null
                } else if (hasPeer) {
                    activeStartMs = now
                }

                if (!stopReq && sessionGen.get() == myGen) {
                    statusMessage = when {
                        !hasPeer && isSilent -> "Esperando conexión (sin sonido)"
                        !hasPeer -> "Esperando conexión"
                        isSilent -> "Conectado · sin sonido (posible DRM)"
                        else -> "Transmitiendo audio"
                    }
                }
            }
        }, "WB-Cap").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun handleHandshakeClient(c: Socket, ip: InetAddress, myGen: Int) {
        c.use { sock ->
            try {
                sock.tcpNoDelay = true
                sock.soTimeout = 2000
                val pk = pkBytes ?: return
                val sessionSid = sid ?: return

                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                val input = DataInputStream(BufferedInputStream(sock.getInputStream()))

                // Zero-oracle server hello: NO PIN-derived tag sent before client proves knowledge
                val kdfSalt = NetworkUtils.randomBytes(NetworkUtils.SALT_BYTES)
                val sNonce = NetworkUtils.randomBytes(NetworkUtils.NONCE_BYTES)
                out.write(NetworkUtils.HANDSHAKE_MAGIC)
                out.writeInt(pk.size)
                out.write(pk)
                out.write(sessionSid)
                out.write(kdfSalt)
                out.write(sNonce)
                out.flush()

                val ctLen = input.readInt()
                if (ctLen != NetworkUtils.CT_BYTES) return
                val ct = ByteArray(ctLen)
                input.readFully(ct)
                val udpPort = input.readInt()
                val cNonce = ByteArray(NetworkUtils.NONCE_BYTES)
                input.readFully(cNonce)
                val clientTag = ByteArray(NetworkUtils.TAG_BYTES)
                input.readFully(clientTag)
                if (udpPort !in 1..65535) {
                    out.writeByte(0)
                    out.flush()
                    return
                }

                val now = System.currentTimeMillis()
                val busy = activeIp != null && (now - activeStartMs <= 5000L) && activeIp != ip
                if (busy) {
                    out.writeByte(2)
                    out.flush()
                    return
                }
                if (stopReq || sessionGen.get() != myGen) return

                val serverTag = AudioEngine.nativeSenderHandshakeAccept(
                    ip.address, udpPort, kdfSalt, sNonce, cNonce, ct, clientTag
                )
                if (serverTag == null) {
                    rateLimiter.registerFailure(ip, now)
                    out.writeByte(0)
                    out.flush()
                    return
                }
                rateLimiter.clearSuccess(ip)
                activeIp = ip
                activeStartMs = now
                out.writeByte(1)
                out.write(serverTag)
                out.flush()
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        sessionGen.incrementAndGet()
        stopReq = true
        isRunning = false
        audioLevel = 0
        isSilent = true
        peerConnected = false
        currentPin = ""
        stopAutoHotspot()
        activeIp = null
        pkBytes?.let { Arrays.fill(it, 0.toByte()) }
        pkBytes = null
        sid?.let { Arrays.fill(it, 0.toByte()) }
        sid = null
        rateLimiter.clearAll()

        if (!statusMessage.startsWith("Error") && !statusMessage.startsWith("Permiso")) {
            statusMessage = "Detenido"
        }

        hsPool?.shutdownNow()
        hsPool = null
        acceptThread?.interrupt(); acceptThread = null
        discThread?.interrupt(); discThread = null
        capThread?.interrupt(); capThread = null

        AudioEngine.nativeSenderStop()
        rec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        rec = null
        mp?.let { try { it.stop() } catch (_: Exception) {} }
        mp = null
        dSock?.let { try { it.close() } catch (_: Exception) {} }
        dSock = null
        hSock?.let { try { it.close() } catch (_: Exception) {} }
        hSock = null
        wl?.let { if (it.isHeld) try { it.release() } catch (_: Exception) {} }
        wl = null
        wifiLock?.let { if (it.isHeld) try { it.release() } catch (_: Exception) {} }
        wifiLock = null
        super.onDestroy()
    }
}
