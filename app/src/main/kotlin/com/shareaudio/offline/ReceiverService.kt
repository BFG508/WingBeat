package com.shareaudio.offline

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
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
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReceiverService : Service() {

    companion object {
        const val EXTRA_IP = "ip"
        const val EXTRA_PIN = "pin"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        @Volatile var delayMs = 5
        @Volatile var audioLevel = 0
        @Volatile var rttMs = 0
        @Volatile var jitterMs = 0
        @Volatile var bufMs = 0
        @Volatile var pktPerSec = 0
        @Volatile var trackUnderruns = 0
        @Volatile var isRunning = false
        @Volatile var audioActive = false
        @Volatile var statusMessage = "Desconectado"

        private var wifiCb: ConnectivityManager.NetworkCallback? = null

        fun connectToHotspot(
            ctx: Context,
            ssid: String,
            pass: String,
            onOk: (String) -> Unit,
            onFail: () -> Unit
        ) {
            disconnectHotspot(ctx)
            val h = Handler(Looper.getMainLooper())
            if (ssid.isEmpty() || Build.VERSION.SDK_INT < 29) {
                h.post(onFail)
                return
            }
            connectToHotspotApi29(ctx, ssid, pass, h, onOk, onFail)
        }

        private fun connectToHotspotApi29(
            ctx: Context,
            ssid: String,
            pass: String,
            h: Handler,
            onOk: (String) -> Unit,
            onFail: () -> Unit
        ) {
            if (Build.VERSION.SDK_INT < 29) {
                h.post(onFail)
                return
            }
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm == null) {
                h.post(onFail)
                return
            }
            try {
                val nb = WifiNetworkSpecifier.Builder().setSsid(ssid)
                if (pass.length in 8..63) nb.setWpa2Passphrase(pass)
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(nb.build())
                    .build()
                val fired = AtomicBoolean(false)
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(net: Network) {
                        try {
                            cm.bindProcessToNetwork(net)
                        } catch (_: Exception) {
                        }
                        var gwIp = ""
                        try {
                            val lp = cm.getLinkProperties(net)
                            if (lp != null) {
                                for (ri in lp.routes) {
                                    val gw = ri.gateway
                                    if (gw != null && NetworkUtils.isPrivateIp(gw)) {
                                        gwIp = gw.hostAddress ?: ""
                                        break
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        }
                        val resolved = gwIp
                        if (fired.compareAndSet(false, true)) h.post { onOk(resolved) }
                    }

                    override fun onUnavailable() {
                        if (fired.compareAndSet(false, true)) h.post(onFail)
                    }
                }
                wifiCb = cb
                cm.requestNetwork(req, cb, 20_000)
            } catch (_: Throwable) {
                wifiCb = null
                h.post(onFail)
            }
        }

        fun disconnectHotspot(ctx: Context) {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val cb = wifiCb
            wifiCb = null
            if (cm != null) {
                try {
                    cm.bindProcessToNetwork(null)
                } catch (_: Exception) {
                }
                if (cb != null) {
                    try {
                        cm.unregisterNetworkCallback(cb)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private var wl: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioManager: AudioManager? = null
    private var ctrlThread: Thread? = null
    private var playThread: Thread? = null
    @Volatile private var playStopReq = false
    private val trackResetReq = AtomicBoolean(false)
    private val ignoreInitialRoute = AtomicBoolean(true)
    @Volatile private var activeHandshakeSocket: Socket? = null
    @Volatile private var stopReq = false
    private val sessionGen = AtomicInteger(0)
    @Volatile private var pinChars: CharArray? = null

    private val routeCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (ignoreInitialRoute.compareAndSet(true, false)) return
            if (isRunning) trackResetReq.set(true)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (isRunning) trackResetReq.set(true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || AudioEngine.ACTION_STOP == intent.action) {
            stopSelf()
            return START_NOT_STICKY
        }
        AudioEngine.startFg(
            this, 2, "sa_recv", "Receptor de WingBeat",
            "Receptor de WingBeat", "Escuchando audio cifrado",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
        )
        if (isRunning) return START_NOT_STICKY

        val ip = NetworkUtils.parseIpv4Strict(intent.getStringExtra(EXTRA_IP))
        val pin = intent.getStringExtra(EXTRA_PIN)?.trim() ?: ""
        if (ip == null || !NetworkUtils.isPrivateIp(ip)) {
            statusMessage = "Error: IP local no válida"
            stopSelf()
            return START_NOT_STICKY
        }
        if (!NetworkUtils.isValidPin(pin)) {
            statusMessage = "Error: PIN no válido"
            stopSelf()
            return START_NOT_STICKY
        }

        val localUdp = AudioEngine.nativeReceiverOpen()
        if (localUdp <= 0) {
            statusMessage = "Error al abrir socket nativo"
            stopSelf()
            return START_NOT_STICKY
        }

        val myGen = sessionGen.incrementAndGet()
        pinChars = pin.toCharArray()
        stopReq = false
        isRunning = true
        audioLevel = 0
        rttMs = 0
        jitterMs = 0
        bufMs = 0
        pktPerSec = 0
        trackUnderruns = 0
        audioActive = false
        trackResetReq.set(false)
        AudioEngine.nativeSetDelayMs(delayMs)
        AudioEngine.nativeSetReceiverGain(AudioEngine.secondaryVol / 100f)
        statusMessage = "Conectando..."

        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        ignoreInitialRoute.set(true)
        try {
            audioManager?.registerAudioDeviceCallback(routeCallback, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WB::R").apply {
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
                wifiLock = wm.createWifiLock(wifiMode, "WB::WifiR").apply {
                    acquire()
                }
            }
        } catch (_: Exception) {
        }

        ctrlThread = Thread({
            var activated = false
            var localPort = localUdp
            var silentTicks = 0
            val stats = IntArray(6)

            while (!stopReq && sessionGen.get() == myGen) {
                if (!activated) {
                    if (localPort <= 0) localPort = AudioEngine.nativeReceiverOpen()
                    var waitMs = 1500L
                    try {
                        Socket().use { sock ->
                            activeHandshakeSocket = sock
                            sock.tcpNoDelay = true
                            sock.connect(InetSocketAddress(ip, AudioEngine.HANDSHAKE_PORT), 2000)
                            sock.soTimeout = 3000
                            val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
                            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

                            val magic = ByteArray(4)
                            input.readFully(magic)
                            if (!magic.contentEquals(NetworkUtils.HANDSHAKE_MAGIC)) {
                                throw IOException("Incompatible protocol")
                            }
                            val pkLen = input.readInt()
                            if (pkLen != NetworkUtils.PK_BYTES) throw IOException("Bad PK")
                            val pk = ByteArray(pkLen)
                            val sid = ByteArray(NetworkUtils.SID_BYTES)
                            val kdfSalt = ByteArray(NetworkUtils.SALT_BYTES)
                            val sNonce = ByteArray(NetworkUtils.NONCE_BYTES)
                            input.readFully(pk)
                            input.readFully(sid)
                            input.readFully(kdfSalt)
                            input.readFully(sNonce)

                            val curPin = pinChars ?: return@use
                            val clientBlob = AudioEngine.nativeReceiverHandshakeBegin(
                                ip.address, AudioEngine.AUDIO_PORT, localPort,
                                String(curPin), pk, sid, kdfSalt, sNonce
                            ) ?: throw IOException("Rust post-quantum handshake failed")

                            val ctLen = NetworkUtils.CT_BYTES
                            val cNonceOff = ctLen
                            val cTagOff = cNonceOff + NetworkUtils.NONCE_BYTES
                            if (clientBlob.size != cTagOff + NetworkUtils.TAG_BYTES) {
                                throw IOException("Bad handshake blob")
                            }

                            out.writeInt(ctLen)
                            out.write(clientBlob, 0, ctLen)
                            out.writeInt(localPort)
                            out.write(clientBlob, cNonceOff, NetworkUtils.NONCE_BYTES)
                            out.write(clientBlob, cTagOff, NetworkUtils.TAG_BYTES)
                            out.flush()

                            when (val reply = input.readByte().toInt()) {
                                1 -> {
                                    val serverTag = ByteArray(NetworkUtils.TAG_BYTES)
                                    input.readFully(serverTag)
                                    if (!stopReq && AudioEngine.nativeReceiverHandshakeFinish(serverTag)) {
                                        activated = true
                                        silentTicks = 0
                                        startPlaybackLoop(myGen)
                                        statusMessage = "Conectado · esperando audio"
                                    } else if (!stopReq) {
                                        statusMessage = "Autenticación fallida"
                                        waitMs = 2000L
                                    }
                                }
                                2 -> {
                                    if (!stopReq) statusMessage = "Emisor ocupado con otro receptor"
                                    waitMs = 2500L
                                }
                                0 -> {
                                    if (!stopReq) statusMessage = "PIN incorrecto o bloqueo 60 s"
                                    waitMs = 2500L
                                }
                                else -> {
                                    if (!stopReq) statusMessage = "Respuesta no válida ($reply)"
                                }
                            }
                        }
                    } catch (_: Exception) {
                        if (!stopReq && !activated && sessionGen.get() == myGen) {
                            statusMessage = "Conectando..."
                        }
                    } finally {
                        activeHandshakeSocket = null
                    }
                    if (!activated && !stopReq && sessionGen.get() == myGen) {
                        try {
                            Thread.sleep(waitMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } else {
                    AudioEngine.nativeGetReceiverStats(stats)
                    audioLevel = stats[0]
                    pktPerSec = stats[1]
                    bufMs = stats[2]
                    val rejected = stats[3]
                    rttMs = stats[4]
                    jitterMs = stats[5]
                    audioActive = pktPerSec > 0

                    if (audioActive) {
                        silentTicks = 0
                        if (!stopReq && sessionGen.get() == myGen) {
                            statusMessage = if (rttMs > 0) {
                                "Conectado · $bufMs ms · RTT $rttMs ms"
                            } else {
                                "Conectado · $bufMs ms"
                            }
                        }
                    } else {
                        silentTicks++
                        if (silentTicks >= 16) {
                            stopPlaybackLoop()
                            AudioEngine.nativeReceiverStop()
                            if (stopReq || sessionGen.get() != myGen) break
                            localPort = AudioEngine.nativeReceiverOpen()
                            activated = false
                            audioActive = false
                            silentTicks = 0
                            statusMessage = "Reconectando..."
                            continue
                        }
                        if (!stopReq && sessionGen.get() == myGen) {
                            statusMessage = if (rejected > 0) "Paquetes rechazados" else "Esperando audio..."
                        }
                    }
                    try {
                        Thread.sleep(250)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "WB-RecvCtrl").apply {
            isDaemon = true
            start()
        }
        return START_NOT_STICKY
    }

    private fun buildTrack(bufBytes: Int, performanceMode: Int): AudioTrack? {
        return try {
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AudioEngine.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(performanceMode)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                try { t.release() } catch (_: Exception) {}
                null
            } else {
                t.play()
                t
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun createLowLatencyTrack(): AudioTrack? {
        val rawMin = AudioTrack.getMinBufferSize(
            AudioEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = if (rawMin > 0) maxOf(rawMin, AudioEngine.PCM_BYTES * 2) else AudioEngine.PCM_BYTES * 4
        return buildTrack(bufBytes, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            ?: buildTrack(bufBytes, AudioTrack.PERFORMANCE_MODE_NONE)
    }

    private fun nativeBurstFrames(): Int {
        val raw = audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull() ?: 192
        val clamped = raw.coerceIn(96, 384)
        return (clamped / 48) * 48
    }

    private fun startPlaybackLoop(myGen: Int) {
        stopPlaybackLoop()
        playStopReq = false
        trackResetReq.set(false)
        val quantumFrames = nativeBurstFrames()
        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val pcmShorts = ShortArray(quantumFrames * 2) // aligned to device FastMixer burst
            var ticks = 0
            var track = createLowLatencyTrack()
            try {
                while (!stopReq && !playStopReq && sessionGen.get() == myGen) {
                    if (trackResetReq.compareAndSet(true, false) && track != null) {
                        try { track.stop() } catch (_: Exception) {}
                        try { track.release() } catch (_: Exception) {}
                        track = null
                    }
                    val curTrack = track
                    if (curTrack == null) {
                        try { Thread.sleep(80) } catch (_: InterruptedException) { break }
                        track = createLowLatencyTrack()
                        continue
                    }
                    val samples = AudioEngine.nativeReceiverRender(pcmShorts)
                    if (samples <= 0) {
                        try { Thread.sleep(4) } catch (_: InterruptedException) { break }
                        continue
                    }
                    val written = curTrack.write(pcmShorts, 0, samples, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        try { curTrack.stop() } catch (_: Exception) {}
                        try { curTrack.release() } catch (_: Exception) {}
                        track = null
                        continue
                    }
                    ticks++
                    if (ticks >= 125) {
                        ticks = 0
                        try {
                            trackUnderruns = curTrack.underrunCount
                        } catch (_: Exception) {
                        }
                    }
                }
            } finally {
                track?.let {
                    try { it.stop() } catch (_: Exception) {}
                    try { it.release() } catch (_: Exception) {}
                }
            }
        }, "WB-AudioPlay").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun stopPlaybackLoop() {
        playStopReq = true
        playThread?.let { t ->
            t.interrupt()
            try { t.join(300) } catch (_: InterruptedException) {}
        }
        playThread = null
    }

    override fun onDestroy() {
        sessionGen.incrementAndGet()
        stopReq = true
        stopPlaybackLoop()
        isRunning = false
        audioLevel = 0
        rttMs = 0
        jitterMs = 0
        bufMs = 0
        pktPerSec = 0
        trackUnderruns = 0
        audioActive = false
        try { audioManager?.unregisterAudioDeviceCallback(routeCallback) } catch (_: Exception) {}
        audioManager = null
        pinChars?.let { Arrays.fill(it, '\u0000') }
        pinChars = null

        if (!statusMessage.startsWith("Error")) statusMessage = "Desconectado"

        activeHandshakeSocket?.let { try { it.close() } catch (_: Exception) {} }
        activeHandshakeSocket = null
        ctrlThread?.interrupt()
        ctrlThread = null

        AudioEngine.nativeReceiverStop()
        disconnectHotspot(this)
        wl?.let { if (it.isHeld) try { it.release() } catch (_: Exception) {} }
        wl = null
        wifiLock?.let { if (it.isHeld) try { it.release() } catch (_: Exception) {} }
        wifiLock = null
        super.onDestroy()
    }
}
