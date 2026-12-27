package com.shareaudio.offline

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : Activity() {

    companion object {
        private const val REQ_BT_PERM = 100
        private const val REQ_SEND_PERM = 101
        private const val REQ_PROJ = 102
        private const val REQ_BT_ENABLE = 103
        private const val REQ_CAM_PERM = 104
        private const val REQ_QR_SCAN = 105
        private const val PREF_SAVED_PEER_IP = "saved_peer_ip"
        private const val PREF_SAVED_PEER_PIN = "saved_peer_pin"
        private const val PREF_SAVED_PEER_NAME = "saved_peer_name"
    }

    private var btAdapter: BluetoothAdapter? = null
    private lateinit var titleView: TextView
    private lateinit var wingsView: WingsView
    private lateinit var rootContainer: LinearLayout
    private lateinit var stageView: FrameLayout
    private lateinit var btnPrimary: View
    private lateinit var btnBluetooth: View
    private lateinit var btnSecondary: View
    private lateinit var tvPrimarySub: TextView
    private lateinit var tvSecondarySub: TextView
    private lateinit var tvSessionInfo: TextView
    private lateinit var tvDelayVal: TextView
    private lateinit var tvPriVol: TextView
    private lateinit var tvSecVol: TextView
    private lateinit var volPrimary: VerticalVolumeBar
    private lateinit var volSecondary: VerticalVolumeBar
    private lateinit var priVolCol: LinearLayout
    private lateinit var secVolCol: LinearLayout
    private lateinit var sessionStrip: LinearLayout
    private lateinit var senderActionScroll: HorizontalScrollView
    private lateinit var syncRow: LinearLayout
    private var btRadiusDp = 42
    private var sideRadiusDp = 32
    private var lastBtnVisualKey = ""
    private var primaryManuallyDisconnected = false
    private var audioManager: AudioManager? = null
    private lateinit var prefs: SharedPreferences

    private var primaryDeviceName = ""
    private var secondaryPeerName = ""
    private var primaryVol = 80
    private var wingBeatActive = true
    private var leftUnfolded = false
    private var rightUnfolded = false

    private val ui = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            refreshState()
            ui.postDelayed(this, 250)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                if (!isBtOn()) {
                    val stillConnected = getConnectedAudioOutputs()
                    if (primaryDeviceName.isNotEmpty() && primaryDeviceName !in stillConnected) {
                        primaryDeviceName = ""
                        setLeftWing(false)
                    }
                }
                refreshState()
            }
        }
    }

    private val audioDevCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val addedSupported = addedDevices?.any {
                BluetoothHelper.isSupportedOutputDeviceType(it.type) &&
                    (!BluetoothHelper.isBluetoothOutputType(it.type) || isActive())
            } == true
            if (addedSupported) {
                primaryManuallyDisconnected = false
                detectActivePrimaryHeadset()
            }
            refreshState()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val connected = getConnectedAudioOutputs()
            if (primaryDeviceName.isNotEmpty() && primaryDeviceName !in connected) {
                primaryDeviceName = ""
                setLeftWing(false)
            }
            refreshState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 30) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = AltairTheme.BG
            @Suppress("DEPRECATION")
            window.navigationBarColor = AltairTheme.BG
        }

        val bm = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        btAdapter = bm?.adapter
        wingBeatActive = isBtOn()
        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        prefs = getSharedPreferences("wingbeat_prefs", MODE_PRIVATE)

        ReceiverService.delayMs = prefs.getInt("delay_ms", 5).coerceIn(0, 500)
        AudioEngine.nativeSetDelayMs(ReceiverService.delayMs)
        AudioEngine.secondaryVol = prefs.getInt("sec_vol", 80).coerceIn(0, 100)
        AudioEngine.nativeSetSenderGain(AudioEngine.secondaryVol / 100f)
        AudioEngine.nativeSetReceiverGain(AudioEngine.secondaryVol / 100f)
        primaryVol = readSystemMediaVolumePct()

        val outerScroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(AltairTheme.BG)
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    val l = insets.systemWindowInsetLeft
                    @Suppress("DEPRECATION")
                    val t = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    val r = insets.systemWindowInsetRight
                    @Suppress("DEPRECATION")
                    val b = insets.systemWindowInsetBottom
                    if (Build.VERSION.SDK_INT >= 28) {
                        val cut = insets.displayCutout
                        v.setPadding(
                            maxOf(l, cut?.safeInsetLeft ?: 0),
                            maxOf(t, cut?.safeInsetTop ?: 0),
                            maxOf(r, cut?.safeInsetRight ?: 0),
                            maxOf(b, cut?.safeInsetBottom ?: 0)
                        )
                    } else {
                        v.setPadding(l, t, r, b)
                    }
                }
                insets
            }
        }

        val centerWrap = FrameLayout(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(16))
        }
        rootContainer = root

        // Top wordmark (clean, zero clutter below WingBeat)
        titleView = AltairTheme.lbl(this, "WingBeat", 26f, AltairTheme.TXT, bold = true).apply {
            gravity = Gravity.CENTER
        }
        root.addView(titleView, lp(0, dp(4), 0, 0))

        // Center stage with WingsView + [volPrimary | Principal | Bluetooth | Secundario | volSecondary]
        val stage = FrameLayout(this)
        stageView = stage
        wingsView = WingsView(this)
        stage.addView(
            wingsView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        // Leftmost: Principal Volume Bar (48dp touch width on standard phones, responsive)
        priVolCol = colCenter()
        volPrimary = VerticalVolumeBar(this, "Volumen principal") { applyPrimaryVol(it) }.apply {
            setValue(primaryVol)
        }
        priVolCol.addView(volPrimary, LinearLayout.LayoutParams(dp(48), dp(96)))
        tvPriVol = AltairTheme.lbl(this, "$primaryVol%", 10f, AltairTheme.LAV, bold = true, tabular = true)
        priVolCol.addView(tvPriVol, lpW(0, dp(4), 0, 0))
        btnRow.addView(priVolCol, LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT))

        // Principal headset
        val leftCol = colCenter()
        btnPrimary = PrimaryIconView(this).apply {
            background = AltairTheme.pill(this@MainActivity, AltairTheme.CARD, AltairTheme.STROKE, 32)
        }
        leftCol.addView(btnPrimary, LinearLayout.LayoutParams(dp(64), dp(64)))
        leftCol.addView(AltairTheme.lbl(this, "Principal", 12f, AltairTheme.TXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }, lpW(0, dp(8), 0, 0))
        tvPrimarySub = AltairTheme.lbl(this, "Sin conectar", 10f, AltairTheme.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        leftCol.addView(tvPrimarySub, lpW(0, dp(2), 0, 0))
        btnRow.addView(leftCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // Center Bluetooth toggle
        val midCol = colCenter()
        btnBluetooth = BluetoothIconView(this).apply {
            background = AltairTheme.pill(this@MainActivity, AltairTheme.CARD, AltairTheme.STROKE_IN, 42)
        }
        midCol.addView(btnBluetooth, LinearLayout.LayoutParams(dp(84), dp(84)))
        midCol.addView(AltairTheme.lbl(this, "Bluetooth", 12f, AltairTheme.LAV, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }, lpW(0, dp(8), 0, 0))
        btnRow.addView(midCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f))

        // Secondary peer
        val rightCol = colCenter()
        btnSecondary = SecondaryIconView(this).apply {
            background = AltairTheme.pill(this@MainActivity, AltairTheme.CARD, AltairTheme.STROKE, 32)
        }
        rightCol.addView(btnSecondary, LinearLayout.LayoutParams(dp(64), dp(64)))
        rightCol.addView(AltairTheme.lbl(this, "Secundario", 12f, AltairTheme.TXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }, lpW(0, dp(8), 0, 0))
        tvSecondarySub = AltairTheme.lbl(this, "Sin conectar", 10f, AltairTheme.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        rightCol.addView(tvSecondarySub, lpW(0, dp(2), 0, 0))
        btnRow.addView(rightCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // Rightmost: Secundario Volume Bar (48dp touch width on standard phones, responsive)
        secVolCol = colCenter()
        volSecondary = VerticalVolumeBar(this, "Volumen secundario") { applySecondaryVol(it) }.apply {
            setValue(AudioEngine.secondaryVol)
        }
        secVolCol.addView(volSecondary, LinearLayout.LayoutParams(dp(48), dp(96)))
        tvSecVol = AltairTheme.lbl(this, "${AudioEngine.secondaryVol}%", 10f, AltairTheme.LAV, bold = true, tabular = true)
        secVolCol.addView(tvSecVol, lpW(0, dp(4), 0, 0))
        btnRow.addView(secVolCol, LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT))

        stage.addView(
            btnRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        )
        root.addView(stage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Compact live session strip
        sessionStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = AltairTheme.pill(this@MainActivity, AltairTheme.CARD, AltairTheme.STROKE, 16)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
        }
        tvSessionInfo = AltairTheme.lbl(this, "", 12f, AltairTheme.LAV, bold = true, tabular = true).apply {
            gravity = Gravity.CENTER
        }
        sessionStrip.addView(tvSessionInfo)

        val senderActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(AltairTheme.miniBtn(this@MainActivity, "Mostrar QR", ::showQrDialog))
            addView(AltairTheme.miniBtn(this@MainActivity, "Probar sonido", ::playSyncTestPulse), lpW(dp(8), 0, 0, 0))
            addView(AltairTheme.miniBtn(this@MainActivity, "Nuevo PIN", ::rotateSenderPin), lpW(dp(8), 0, 0, 0))
        }
        senderActionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(
                senderActionRow,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
            )
        }
        sessionStrip.addView(senderActionScroll, lpW(0, dp(8), 0, 0))

        syncRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(
                AltairTheme.miniBtn(this@MainActivity, "-5 ms", { stepDelay(-5) }, { stepDelay(-25) })
            )
            tvDelayVal = AltairTheme.lbl(this@MainActivity, "5 ms", 13f, AltairTheme.TXT, bold = true, tabular = true)
            addView(tvDelayVal, lpW(dp(16), 0, dp(16), 0))
            addView(
                AltairTheme.miniBtn(this@MainActivity, "+5 ms", { stepDelay(5) }, { stepDelay(25) })
            )
        }
        sessionStrip.addView(syncRow, lp(0, dp(8), 0, 0))
        root.addView(sessionStrip, lp(0, 0, 0, dp(12)))

        // Bottom 4th button: full-width Instrucciones
        val btnGuide = Button(this).apply {
            text = "Instrucciones"
            setTextColor(AltairTheme.LAV)
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTypeface(null, Typeface.BOLD)
            background = AltairTheme.pill(this@MainActivity, AltairTheme.CARD, AltairTheme.STROKE_IN, 16)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                pulse(it)
                showGuide()
            }
        }
        root.addView(
            btnGuide,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        centerWrap.addView(
            root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_HORIZONTAL
            )
        )
        outerScroll.addView(
            centerWrap,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        setContentView(outerScroll)
        applyResponsiveMetrics()

        btnBluetooth.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            pulse(it)
            onBluetoothPressed()
        }
        btnPrimary.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            pulse(it)
            onPrimaryPressed()
        }
        btnSecondary.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            pulse(it)
            onSecondaryPressed()
        }

        detectActivePrimaryHeadset()
        refreshState()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(btReceiver, filter)
        }
        audioManager?.registerAudioDeviceCallback(audioDevCallback, ui)
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
        try { audioManager?.unregisterAudioDeviceCallback(audioDevCallback) } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
    }

    private fun isBtOn(): Boolean = BluetoothHelper.isBluetoothEnabled(btAdapter)
    private fun isActive(): Boolean = isBtOn() && wingBeatActive
    private fun hasBtConnectPerm(): Boolean = BluetoothHelper.hasConnectPermission(this)

    private fun readSystemMediaVolumePct(): Int {
        val am = audioManager ?: return primaryVol
        val max = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        return ((am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f) / max).roundToInt().coerceIn(0, 100)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveMetrics()
        refreshState()
    }

    private fun applyResponsiveMetrics() {
        val cfg = resources.configuration
        val wDp = cfg.screenWidthDp
        val hDp = cfg.screenHeightDp
        val isUltraCompact = wDp < 320 || hDp < 360
        val isCompact = !isUltraCompact && (wDp < 360 || hDp < 440)
        val isLarge = wDp >= 600 && hDp >= 520

        val btSizeDp = when {
            isUltraCompact -> 58
            isCompact -> 70
            isLarge -> 96
            else -> 84
        }
        val sideSizeDp = when {
            isUltraCompact -> 46
            isCompact -> 54
            isLarge -> 72
            else -> 64
        }
        btRadiusDp = btSizeDp / 2
        sideRadiusDp = sideSizeDp / 2
        lastBtnVisualKey = ""

        val btSize = dp(btSizeDp)
        val sideSize = dp(sideSizeDp)
        val volW = dp(when {
            isUltraCompact -> 38
            isCompact -> 44
            isLarge -> 52
            else -> 48
        })
        val volH = dp(when {
            isUltraCompact -> 68
            isCompact -> 80
            isLarge -> 112
            else -> 96
        })
        val stageMinH = dp(when {
            isUltraCompact -> 120
            isCompact -> 148
            isLarge -> 240
            else -> 200
        })
        val padH = dp(when {
            isUltraCompact -> 8
            isCompact -> 10
            isLarge -> 24
            else -> 16
        })
        val padT = dp(if (isUltraCompact || isCompact) 10 else 20)
        val padB = dp(if (isUltraCompact || isCompact) 10 else 16)
        titleView.textSize = when {
            isUltraCompact -> 20f
            isCompact -> 23f
            isLarge -> 28f
            else -> 26f
        }

        val maxW = if (wDp > 560) dp(560) else FrameLayout.LayoutParams.MATCH_PARENT
        (rootContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = maxW
            lp.gravity = Gravity.CENTER_HORIZONTAL
            rootContainer.layoutParams = lp
        }
        rootContainer.setPadding(padH, padT, padH, padB)
        stageView.minimumHeight = stageMinH

        (btnBluetooth.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = btSize
            lp.height = btSize
            btnBluetooth.layoutParams = lp
        }
        (btnPrimary.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = sideSize
            lp.height = sideSize
            btnPrimary.layoutParams = lp
        }
        (btnSecondary.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = sideSize
            lp.height = sideSize
            btnSecondary.layoutParams = lp
        }
        (volPrimary.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = volW
            lp.height = volH
            volPrimary.layoutParams = lp
        }
        (volSecondary.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = volW
            lp.height = volH
            volSecondary.layoutParams = lp
        }
        (priVolCol.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = volW
            priVolCol.layoutParams = lp
        }
        (secVolCol.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = volW
            secVolCol.layoutParams = lp
        }
    }

    private fun onBluetoothPressed() {
        if (btAdapter == null) {
            toast("Este dispositivo no tiene Bluetooth")
            return
        }
        if (!hasBtConnectPerm()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), REQ_BT_PERM)
            return
        }
        if (!isBtOn()) {
            wingBeatActive = true
            if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ENABLE)
                } catch (_: SecurityException) {
                    toast("Permiso Bluetooth necesario")
                }
            }
        } else if (wingBeatActive) {
            stopService(Intent(this, SenderService::class.java))
            stopService(Intent(this, ReceiverService::class.java))
            primaryDeviceName = ""
            primaryManuallyDisconnected = true
            secondaryPeerName = ""
            wingBeatActive = false
            setLeftWing(false)
            setRightWing(false)
            toast("WingBeat desactivado")
            refreshState()
        } else {
            wingBeatActive = true
            primaryManuallyDisconnected = false
            detectActivePrimaryHeadset()
            toast("WingBeat activado")
            refreshState()
        }
    }

    private fun onPrimaryPressed() {
        val connected = getConnectedAudioOutputs()
        if (!isActive() && connected.isEmpty()) {
            shake(btnPrimary)
            toast("Activa primero el botón central de Bluetooth o conecta auriculares con cable/USB")
            return
        }
        if (isBtOn() && !hasBtConnectPerm()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), REQ_BT_PERM)
            return
        }
        if (primaryDeviceName.isNotEmpty()) {
            val actions = arrayOf("Cambiar dispositivo", "Desconectar")
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Principal: $primaryDeviceName")
                .setItems(actions) { _, which ->
                    if (which == 0) {
                        showPrimaryDevicePicker(primaryDeviceName)
                    } else {
                        primaryDeviceName = ""
                        primaryManuallyDisconnected = true
                        setLeftWing(false)
                        refreshState()
                    }
                }.showStyled()
        } else {
            showPrimaryDevicePicker(null)
        }
    }

    private fun getConnectedAudioOutputs(): Set<String> =
        BluetoothHelper.getConnectedAudioOutputNames(audioManager, isBtOn())

    private fun ensureNormalMediaRouting() = BluetoothHelper.ensureNormalMediaRouting(audioManager)

    private fun applyHeadsetDelayProfile(deviceName: String) {
        val loaded = BluetoothHelper.loadDelayForHeadset(prefs, deviceName)
        ReceiverService.delayMs = loaded
        AudioEngine.nativeSetDelayMs(loaded)
        if (::tvDelayVal.isInitialized) {
            tvDelayVal.text = "$loaded ms"
        }
    }

    @Suppress("MissingPermission")
    private fun showPrimaryDevicePicker(excludeName: String?) {
        val connected = getConnectedAudioOutputs()
        val rawNames = ArrayList<String>()
        val labels = ArrayList<String>()
        for (cn in connected) {
            if (cn != excludeName && cn !in rawNames) {
                rawNames.add(cn)
                labels.add("$cn (conectado)")
            }
        }
        val bonded = if (isBtOn() && hasBtConnectPerm()) {
            try { btAdapter?.bondedDevices } catch (_: SecurityException) { null }
        } else {
            null
        }
        if (bonded != null) {
            for (d in bonded) {
                val n = d.name
                if (!n.isNullOrBlank() && n != excludeName && n !in rawNames) {
                    rawNames.add(n)
                    labels.add("$n (sin conectar)")
                }
            }
        }
        if (rawNames.isEmpty()) {
            toast(if (excludeName != null) "No hay otros dispositivos emparejados" else "No hay auriculares Bluetooth emparejados")
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Dispositivo principal")
            .setItems(labels.toTypedArray()) { _, which ->
                val picked = rawNames[which]
                if (picked in connected) {
                    ensureNormalMediaRouting()
                    primaryManuallyDisconnected = false
                    primaryDeviceName = picked
                    applyHeadsetDelayProfile(picked)
                    setLeftWing(true)
                } else {
                    primaryDeviceName = ""
                    setLeftWing(false)
                    toast("Conecta primero estos auriculares por Bluetooth")
                }
                refreshState()
            }.showStyled()
    }

    private fun onSecondaryPressed() {
        if (SenderService.isRunning || ReceiverService.isRunning) {
            val actions = arrayOf("Cambiar dispositivo", "Desconectar")
            val label = when {
                secondaryPeerName.isNotEmpty() -> secondaryPeerName
                SenderService.isRunning -> "Emisor activo"
                else -> "Receptor activo"
            }
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Secundario: $label")
                .setItems(actions) { _, which ->
                    val prev = secondaryPeerName
                    stopService(Intent(this, SenderService::class.java))
                    stopService(Intent(this, ReceiverService::class.java))
                    secondaryPeerName = ""
                    setRightWing(false)
                    refreshState()
                    if (which == 0) showSecondaryOptions(prev)
                }.showStyled()
            return
        }
        showSecondaryOptions(null)
    }

    private fun showSecondaryOptions(excludePeer: String?) {
        val savedPin = SecurePrefs.getSecret(this, PREF_SAVED_PEER_PIN)
        val savedIp = prefs.getString(PREF_SAVED_PEER_IP, "") ?: ""
        val savedName = prefs.getString(PREF_SAVED_PEER_NAME, "") ?: ""
        val hasSaved = NetworkUtils.isValidPin(savedPin) && NetworkUtils.isPrivateIpStr(savedIp)

        val opts = ArrayList<String>()
        if (hasSaved) opts.add("Reconectar con ${savedName.ifEmpty { savedIp }}")
        opts.add("Escanear código QR (conexión instantánea)")
        opts.add("Emitir a otro móvil (zona wifi automática)")
        opts.add("Conectar manualmente (IP y PIN)")
        if (hasSaved) opts.add("Olvidar sincronización guardada")

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Dispositivo secundario")
            .setItems(opts.toTypedArray()) { _, which ->
                val sel = opts[which]
                when {
                    sel.startsWith("Reconectar con ") -> reconnectSavedPeer(savedIp, savedPin, savedName)
                    sel.startsWith("Escanear") -> launchQrScanner()
                    sel.startsWith("Emitir") -> confirmAutoHotspotNotice()
                    sel.startsWith("Conectar") -> scanAndConnectDialog(excludePeer)
                    else -> {
                        SecurePrefs.remove(this, PREF_SAVED_PEER_IP, PREF_SAVED_PEER_PIN, PREF_SAVED_PEER_NAME)
                        SenderService.resetSavedPin(this)
                        toast("Sincronización guardada eliminada")
                    }
                }
            }.showStyled()
    }

    private fun reconnectSavedPeer(fallbackIp: String, pin: String, name: String) {
        val cancelled = AtomicBoolean(false)
        val pd = AltairTheme.showLoadingDialog(this, "Reconectando con ${name.ifEmpty { fallbackIp }}...")
        pd.setOnCancelListener { cancelled.set(true) }
        Thread({
            var targetIp = fallbackIp
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 900
                    val q = AudioEngine.DISCOVER_MSG.toByteArray(Charsets.UTF_8)
                    val targets = NetworkUtils.getBroadcasts().toMutableList()
                    val gw = NetworkUtils.parseIpv4Strict(NetworkUtils.getGatewayIp(this))
                    if (gw != null && gw !in targets) targets.add(gw)
                    for (t in targets) {
                        try { s.send(DatagramPacket(q, q.size, t, AudioEngine.DISCOVERY_PORT)) } catch (_: Exception) {}
                    }
                    val b = ByteArray(128)
                    val r = DatagramPacket(b, b.size)
                    s.receive(r)
                    val reply = String(r.data, r.offset, r.length, Charsets.UTF_8).trim()
                    if (reply == AudioEngine.HERE_MSG && NetworkUtils.isPrivateIp(r.address)) {
                        targetIp = r.address.hostAddress ?: targetIp
                    }
                }
            } catch (_: Exception) {
            }
            val finalIp = targetIp
            runOnUiThread {
                safeDismiss(pd)
                if (isFinishing || isDestroyed || cancelled.get()) return@runOnUiThread
                startReceiverNow(finalIp, pin, name)
            }
        }, "WB-QuickReconnect").start()
    }

    private fun launchQrScanner() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAM_PERM)
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, QrScannerActivity::class.java), REQ_QR_SCAN)
    }

    private fun confirmAutoHotspotNotice() {
        if (Build.VERSION.SDK_INT < 29) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Android 10 requerido para emitir")
                .setMessage("La captura de audio interno (AudioPlaybackCapture) solo está disponible en Android 10 o superior. Este móvil puede conectarse como receptor mediante código QR o IP y PIN.")
                .setPositiveButton("Entendido", null)
                .showStyled()
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Activar zona wifi automática")
            .setMessage("WingBeat encenderá una zona wifi privada (sin datos móviles) y mostrará un código QR para que el otro móvil se conecte al instante.")
            .setPositiveButton("Activar y emitir") { _, _ -> startSenderPermissionsAndHotspot() }
            .setNegativeButton("Cancelar", null)
            .showStyled()
    }

    private fun startSenderPermissionsAndHotspot() {
        val m = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            m.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                m.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                m.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            m.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (m.isNotEmpty()) {
            requestPermissions(m.toTypedArray(), REQ_SEND_PERM)
            return
        }
        launchSenderCapture()
    }

    private fun launchSenderCapture() {
        SenderService.startAutoHotspot(this) {
            if (isFinishing || isDestroyed) return@startAutoHotspot
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val capIntent = if (Build.VERSION.SDK_INT >= 34) {
                try {
                    mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } catch (_: Throwable) {
                    mpm.createScreenCaptureIntent()
                }
            } else {
                mpm.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            startActivityForResult(capIntent, REQ_PROJ)
        }
    }

    private fun rotateSenderPin() {
        if (SenderService.rotatePin(this)) {
            refreshState()
            toast("PIN rotado. Muestra el nuevo código QR para reconectar.")
        } else {
            toast("No se pudo rotar el PIN")
        }
    }

    private fun showQrDialog() {
        val ips = NetworkUtils.getLocalIps()
        val ip = ips.firstOrNull() ?: ""
        val pin = SenderService.currentPin
        if (ip.isEmpty() || !NetworkUtils.isValidPin(pin)) {
            toast("Esperando la IP y el PIN del emisor")
            return
        }
        val model = (Build.MODEL ?: "WingBeat").trim()
        val payload = NetworkUtils.encodeQrPayload(
            QrPairingPayload(SenderService.hotspotSsid, SenderService.hotspotPass, ip, pin, model)
        )
        try {
            val dm = resources.displayMetrics
            val sz = minOf(dp(240), (minOf(dm.widthPixels, dm.heightPixels) * 0.50f).roundToInt())
                .coerceAtLeast(dp(140))
            val bm = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sz, sz)
            val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.RGB_565)
            for (x in 0 until sz) {
                for (y in 0 until sz) {
                    bmp.setPixel(x, y, if (bm.get(x, y)) 0xFF16052E.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            val box = colCenter().apply {
                setPadding(dp(16), dp(16), dp(16), dp(8))
                addView(ImageView(this@MainActivity).apply {
                    setImageBitmap(bmp)
                    background = AltairTheme.pill(this@MainActivity, 0xFFFFFFFF.toInt(), 0, 12)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                })
                addView(
                    AltairTheme.lbl(
                        this@MainActivity,
                        "PIN: ${pin.substring(0, 3)} ${pin.substring(3)}  ·  IP: $ip",
                        13f, AltairTheme.LAV, bold = true, tabular = true
                    ),
                    lpW(0, dp(12), 0, 0)
                )
            }
            val scrollBox = ScrollView(this).apply { addView(box) }
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Escanea desde el otro móvil")
                .setView(scrollBox)
                .setPositiveButton("Cerrar", null)
                .showStyled()
        } catch (_: Exception) {
            toast("Error al generar el código QR")
        }
    }

    private fun handleQrResult(raw: String) {
        val parsed = NetworkUtils.parseQrPayload(raw)
        if (parsed == null) {
            toast("Código QR no válido")
            return
        }
        if (parsed.ssid.isNotEmpty() && parsed.pass.isNotEmpty()) {
            if (Build.VERSION.SDK_INT < 29) {
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Conectar manualmente al Wi-Fi")
                    .setMessage("En Android 8 y 9 conéctate primero a esta red desde Ajustes:\n\nRed: ${parsed.ssid}\nClave: ${parsed.pass}")
                    .setPositiveButton("Ya estoy conectado") { _, _ ->
                        startReceiverNow(parsed.ip, parsed.pin, parsed.deviceName)
                    }
                    .setNeutralButton("Abrir Wi-Fi") { _, _ ->
                        try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
                    }
                    .setNegativeButton("Cancelar", null)
                    .showStyled()
                return
            }
            val pd = AltairTheme.showLoadingDialog(this, "Conectando a la red wifi del emisor...")
            pd.setOnCancelListener { ReceiverService.disconnectHotspot(this) }
            ReceiverService.connectToHotspot(
                this, parsed.ssid, parsed.pass,
                onOk = { gwIp ->
                    safeDismiss(pd)
                    val targetIp = if (NetworkUtils.isPrivateIpStr(gwIp)) gwIp else parsed.ip
                    startReceiverNow(targetIp, parsed.pin, parsed.deviceName)
                },
                onFail = {
                    safeDismiss(pd)
                    toast("No se pudo conectar a la zona wifi. Conéctate manualmente e inténtalo de nuevo.")
                }
            )
        } else {
            startReceiverNow(parsed.ip, parsed.pin, parsed.deviceName)
        }
    }

    private fun safeDismiss(d: Dialog?) {
        if (d != null && !isFinishing && !isDestroyed && d.isShowing) {
            try { d.dismiss() } catch (_: Exception) {}
        }
    }

    private fun startReceiverNow(ip: String, pin: String, peerName: String) {
        secondaryPeerName = peerName.ifEmpty { ip }
        prefs.edit()
            .putString(PREF_SAVED_PEER_IP, ip)
            .putString(PREF_SAVED_PEER_NAME, secondaryPeerName)
            .apply()
        SecurePrefs.putSecret(this, PREF_SAVED_PEER_PIN, pin)
        startForegroundService(
            Intent(this, ReceiverService::class.java)
                .putExtra(ReceiverService.EXTRA_IP, ip)
                .putExtra(ReceiverService.EXTRA_PIN, pin)
        )
        refreshState()
    }

    private fun scanAndConnectDialog(excludePeer: String?) {
        val cancelled = AtomicBoolean(false)
        val pd = AltairTheme.showLoadingDialog(this, "Buscando emisores WingBeat cercanos...")
        pd.setOnCancelListener { cancelled.set(true) }
        Thread({
            val found = ArrayList<String>()
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 1300
                    val q = AudioEngine.DISCOVER_MSG.toByteArray(Charsets.UTF_8)
                    val targets = NetworkUtils.getBroadcasts().toMutableList()
                    val gw = NetworkUtils.parseIpv4Strict(NetworkUtils.getGatewayIp(this))
                    if (gw != null && gw !in targets) targets.add(gw)
                    for (t in targets) {
                        try { s.send(DatagramPacket(q, q.size, t, AudioEngine.DISCOVERY_PORT)) } catch (_: Exception) {}
                    }
                    val b = ByteArray(128)
                    val end = System.currentTimeMillis() + 1400L
                    while (System.currentTimeMillis() < end && !cancelled.get()) {
                        try {
                            val r = DatagramPacket(b, b.size)
                            s.receive(r)
                            val reply = String(r.data, r.offset, r.length, Charsets.UTF_8).trim()
                            if (reply == AudioEngine.HERE_MSG && NetworkUtils.isPrivateIp(r.address)) {
                                val ip = r.address.hostAddress ?: continue
                                if (ip != excludePeer && ip !in found) found.add(ip)
                            }
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            }
            runOnUiThread {
                safeDismiss(pd)
                if (isFinishing || isDestroyed || cancelled.get()) return@runOnUiThread
                showConnectPicker(found)
            }
        }, "WB-Scan").start()
    }

    private fun showConnectPicker(found: List<String>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val etIp = AltairTheme.input(this, "IP del emisor (ej. 192.168.43.1)", InputType.TYPE_CLASS_TEXT, 45)
        val gw = NetworkUtils.getGatewayIp(this)
        when {
            found.isNotEmpty() -> etIp.setText(found[0])
            gw.isNotEmpty() -> etIp.setText(gw)
        }
        box.addView(etIp, lp(0, 0, 0, dp(12)))

        val etPin = AltairTheme.input(this, "PIN de 6 dígitos", InputType.TYPE_CLASS_NUMBER, 6).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        box.addView(etPin, lp(0, 0, 0, dp(4)))

        val subtitle = if (found.isEmpty()) {
            "Introduce la IP y el PIN del emisor:"
        } else {
            "Emisor encontrado: ${found.joinToString(", ")}"
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Conectar secundario")
            .setMessage(subtitle)
            .setView(box)
            .setPositiveButton("Conectar") { _, _ ->
                val ip = etIp.text.toString().trim()
                val pin = etPin.text.toString().trim()
                if (!NetworkUtils.isPrivateIpStr(ip)) {
                    toast("IP local no válida")
                    return@setPositiveButton
                }
                if (!NetworkUtils.isValidPin(pin)) {
                    toast("El PIN debe tener 6 dígitos")
                    return@setPositiveButton
                }
                startReceiverNow(ip, pin, "")
            }
            .setNegativeButton("Cancelar", null)
            .showStyled()
    }

    private fun detectActivePrimaryHeadset() {
        val connected = getConnectedAudioOutputs()
        if (connected.isNotEmpty() && !primaryManuallyDisconnected) {
            ensureNormalMediaRouting()
            primaryDeviceName = connected.first()
            applyHeadsetDelayProfile(primaryDeviceName)
            setLeftWing(true)
        }
    }

    private fun setLeftWing(open: Boolean) {
        if (leftUnfolded == open) return
        leftUnfolded = open
        wingsView.animateLeft(open)
    }

    private fun setRightWing(open: Boolean) {
        if (rightUnfolded == open) return
        rightUnfolded = open
        wingsView.animateRight(open)
    }

    private fun refreshState() {
        val bt = isActive()
        val connected = getConnectedAudioOutputs()
        if (primaryDeviceName.isEmpty() && connected.isNotEmpty() && !primaryManuallyDisconnected) {
            primaryDeviceName = connected.first()
            applyHeadsetDelayProfile(primaryDeviceName)
            setLeftWing(true)
        } else if (primaryDeviceName.isNotEmpty() && primaryDeviceName !in connected) {
            primaryDeviceName = ""
            setLeftWing(false)
        }
        if (!volPrimary.isDragging) {
            val sysPct = readSystemMediaVolumePct()
            if (sysPct != primaryVol) {
                primaryVol = sysPct
                volPrimary.setValue(sysPct)
                tvPriVol.text = "$sysPct%"
            }
        }

        val secOn = SenderService.isRunning || ReceiverService.isRunning
        val visualKey = "$bt|$leftUnfolded|$rightUnfolded|$secOn|$btRadiusDp|$sideRadiusDp"
        if (visualKey != lastBtnVisualKey) {
            lastBtnVisualKey = visualKey
            btnBluetooth.background = AltairTheme.pill(
                this, if (bt) AltairTheme.VIOLET else AltairTheme.CARD,
                if (bt) AltairTheme.GLOW else AltairTheme.STROKE_IN, btRadiusDp
            )
            btnPrimary.background = AltairTheme.pill(
                this, if (leftUnfolded) AltairTheme.VIOLET_DK else AltairTheme.CARD,
                if (leftUnfolded) AltairTheme.LAV else AltairTheme.STROKE, sideRadiusDp
            )
            btnSecondary.background = AltairTheme.pill(
                this,
                if (rightUnfolded) AltairTheme.VIOLET_DK else if (secOn) AltairTheme.TILE else AltairTheme.CARD,
                if (rightUnfolded) AltairTheme.LAV else AltairTheme.STROKE, sideRadiusDp
            )
        }

        tvPrimarySub.text = when {
            primaryDeviceName.isNotEmpty() -> cut(primaryDeviceName, 14)
            !bt -> if (btAdapter == null) "Cable / USB" else "BT apagado"
            else -> "Elegir"
        }
        tvPrimarySub.setTextColor(if (leftUnfolded) AltairTheme.LAV else AltairTheme.MUTED)

        when {
            SenderService.isRunning -> {
                setRightWing(SenderService.peerConnected)
                wingsView.setAudioLevel(SenderService.audioLevel)
                tvSecondarySub.text = if (SenderService.peerConnected) "Conectado" else "Esperando"
                tvSecondarySub.setTextColor(if (SenderService.peerConnected) AltairTheme.LAV else AltairTheme.MUTED)
                val ipTxt = NetworkUtils.getLocalIps().firstOrNull() ?: "—"
                val p = SenderService.currentPin
                val pinTxt = if (p.length == 6) "${p.substring(0, 3)} ${p.substring(3)}" else "—"
                tvSessionInfo.text = "IP: $ipTxt  ·  PIN: $pinTxt\n${SenderService.statusMessage}"
                tvSessionInfo.setTextColor(
                    if (SenderService.peerConnected && SenderService.isSilent) AltairTheme.AMBER else AltairTheme.LAV
                )
                sessionStrip.visibility = View.VISIBLE
                senderActionScroll.visibility = View.VISIBLE
                syncRow.visibility = View.GONE
            }
            ReceiverService.isRunning -> {
                setRightWing(ReceiverService.audioActive)
                wingsView.setAudioLevel(ReceiverService.audioLevel)
                tvSecondarySub.text = if (ReceiverService.audioActive) "Escuchando" else "Conectando"
                tvSecondarySub.setTextColor(if (ReceiverService.audioActive) AltairTheme.LAV else AltairTheme.MUTED)
                val meta = if (ReceiverService.audioActive) {
                    " · Jitter ${ReceiverService.jitterMs} ms · PQ"
                } else {
                    ""
                }
                tvSessionInfo.text = ReceiverService.statusMessage + meta
                tvSessionInfo.setTextColor(AltairTheme.LAV)
                tvDelayVal.text = "${ReceiverService.delayMs} ms"
                sessionStrip.visibility = View.VISIBLE
                senderActionScroll.visibility = View.GONE
                syncRow.visibility = View.VISIBLE
            }
            else -> {
                setRightWing(false)
                wingsView.setAudioLevel(0)
                tvSecondarySub.text = "Enlazar"
                tvSecondarySub.setTextColor(AltairTheme.MUTED)
                sessionStrip.visibility = View.GONE
                senderActionScroll.visibility = View.GONE
                syncRow.visibility = View.GONE
            }
        }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN &&
            (e.keyCode == KeyEvent.KEYCODE_VOLUME_UP || e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            val delta = if (e.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 7 else -7
            applyPrimaryVol(primaryVol + delta)
            applySecondaryVol(AudioEngine.secondaryVol + delta)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun applyPrimaryVol(pct: Int) {
        primaryVol = pct.coerceIn(0, 100)
        volPrimary.setValue(primaryVol)
        tvPriVol.text = "$primaryVol%"
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((primaryVol / 100f) * max).roundToInt()
        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) } catch (_: Exception) {}
    }

    private fun applySecondaryVol(pct: Int) {
        val clamped = pct.coerceIn(0, 100)
        AudioEngine.secondaryVol = clamped
        volSecondary.setValue(clamped)
        tvSecVol.text = "$clamped%"
        val g = clamped / 100f
        AudioEngine.nativeSetSenderGain(g)
        AudioEngine.nativeSetReceiverGain(g)
        prefs.edit().putInt("sec_vol", clamped).apply()
    }

    private fun playSyncTestPulse() {
        Thread({
            try {
                val sr = 48000
                val frames = 2880 // 60 ms stereo 880 Hz chime
                val pcm = ByteArray(frames * 4)
                for (i in 0 until frames) {
                    val env = 0.5 * (1.0 - cos(2.0 * PI * i / (frames - 1)))
                    val s = (sin(2.0 * PI * 880.0 * i / sr) * env * 14000.0).roundToInt().toShort()
                    val lo = (s.toInt() and 0xFF).toByte()
                    val hi = ((s.toInt() shr 8) and 0xFF).toByte()
                    pcm[i * 4] = lo
                    pcm[i * 4 + 1] = hi
                    pcm[i * 4 + 2] = lo
                    pcm[i * 4 + 3] = hi
                }
                val at = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                at.write(pcm, 0, pcm.size)
                at.play()
                Thread.sleep(160)
                at.stop()
                at.release()
            } catch (_: Exception) {
            }
        }, "WB-TestChime").start()
    }

    private fun stepDelay(delta: Int) {
        val next = (ReceiverService.delayMs + delta).coerceIn(0, 500)
        ReceiverService.delayMs = next
        AudioEngine.nativeSetDelayMs(next)
        tvDelayVal.text = "$next ms"
        BluetoothHelper.saveDelayForHeadset(prefs, primaryDeviceName, next)
    }

    private fun showGuide() = InstructionsDialog.show(this)

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        when {
            rc == REQ_BT_PERM && hasBtConnectPerm() -> onBluetoothPressed()
            rc == REQ_CAM_PERM && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> launchQrScanner()
            rc == REQ_SEND_PERM && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> launchSenderCapture()
            else -> toast("Permiso necesario para continuar")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(rc: Int, res: Int, d: Intent?) {
        when {
            rc == REQ_BT_ENABLE -> {
                detectActivePrimaryHeadset()
                refreshState()
            }
            rc == REQ_QR_SCAN && res == RESULT_OK && d != null -> {
                d.getStringExtra(QrScannerActivity.EXTRA_QR)?.let(::handleQrResult)
            }
            rc == REQ_PROJ && res == RESULT_OK && d != null -> {
                startForegroundService(
                    Intent(this, SenderService::class.java)
                        .putExtra(SenderService.EXTRA_CODE, res)
                        .putExtra(SenderService.EXTRA_DATA, d)
                )
                refreshState()
                ui.postDelayed(::showQrDialog, 350)
            }
            rc == REQ_PROJ -> {
                SenderService.stopAutoHotspot()
                toast("Captura cancelada")
            }
        }
    }

    private fun AlertDialog.Builder.showStyled(): AlertDialog = showWingBeatStyled(this@MainActivity)

    private fun pulse(v: View) {
        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90)
            .withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(140).start() }
            .start()
    }

    private fun shake(v: View) {
        v.animate().translationX(dp(6).toFloat()).setDuration(55).withEndAction {
            v.animate().translationX(-dp(6).toFloat()).setDuration(55).withEndAction {
                v.animate().translationX(0f).setDuration(55).start()
            }.start()
        }.start()
    }

    private fun cut(s: String, max: Int): String = if (s.length <= max) s else s.substring(0, max - 1) + "…"
    private fun dp(v: Int): Int = AltairTheme.dp(this, v)
    private fun lp(l: Int, t: Int, r: Int, b: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(l, t, r, b)
        }
    private fun lpW(l: Int, t: Int, r: Int, b: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(l, t, r, b)
        }
    private fun colCenter() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
