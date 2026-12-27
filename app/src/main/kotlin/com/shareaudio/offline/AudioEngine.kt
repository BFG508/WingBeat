package com.shareaudio.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build

object AudioEngine {

    init {
        System.loadLibrary("wingbeat")
    }

    const val AUDIO_PORT = 50005
    const val DISCOVERY_PORT = 50006
    const val HANDSHAKE_PORT = 50007
    const val SAMPLE_RATE = 48000
    const val PCM_BYTES = 960 // 5 ms stereo 16-bit PCM (240 frames, 200 pkt/s)

    const val DISCOVER_MSG = "SHAREAUDIO_WHO_V2"
    const val HERE_MSG = "SHAREAUDIO_HERE_V2"
    const val ACTION_STOP = "com.shareaudio.offline.STOP"

    @Volatile
    var secondaryVol: Int = 80

    /** Starts the Rust sender engine and returns `pk[1184] || sid[8]` (1192 bytes). */
    @JvmStatic external fun nativeSenderStart(port: Int, pin: String): ByteArray?

    @JvmStatic external fun nativeSenderRotatePin(newPin: String): Boolean

    /** Validates client `WBM2` handshake inside Rust and returns `serverTag[32]` or null. */
    @JvmStatic external fun nativeSenderHandshakeAccept(
        ip4: ByteArray,
        udpPort: Int,
        kdfSalt: ByteArray,
        sNonce: ByteArray,
        cNonce: ByteArray,
        ct: ByteArray,
        clientTag: ByteArray
    ): ByteArray?

    @JvmStatic external fun nativeSendAudio(pcmBytes: ByteArray, len: Int): Int

    @JvmStatic external fun nativeSenderStop()

    @JvmStatic external fun nativeReceiverOpen(): Int

    /** Encapsulates ML-KEM-768 and derives `WBM2` keys inside Rust. Returns `ct || cNonce || clientTag` (1136 B). */
    @JvmStatic external fun nativeReceiverHandshakeBegin(
        senderIp4: ByteArray,
        senderAudioPort: Int,
        localUdpPort: Int,
        pin: String,
        pk: ByteArray,
        sid: ByteArray,
        kdfSalt: ByteArray,
        sNonce: ByteArray
    ): ByteArray?

    /** Verifies `serverTag[32]` inside Rust and starts UDP threads + playback handle for AudioTrack. */
    @JvmStatic external fun nativeReceiverHandshakeFinish(serverTag: ByteArray): Boolean

    /** Renders stereo interleaved PCM i16 frames from Rust into `outPcm` with zero heap allocs. */
    @JvmStatic external fun nativeReceiverRender(outPcm: ShortArray): Int

    @JvmStatic external fun nativeSetDelayMs(ms: Int)

    @JvmStatic external fun nativeSetSenderGain(gain: Float)

    @JvmStatic external fun nativeSetReceiverGain(gain: Float)

    @JvmStatic external fun nativeGetReceiverStats(out6: IntArray)

    @JvmStatic external fun nativeReceiverStop()

    fun startFg(
        s: Service,
        id: Int,
        chId: String,
        chName: String,
        title: String,
        text: String,
        fgType: Int
    ) {
        val nm = s.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.createNotificationChannel(
            NotificationChannel(chId, chName, NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            s, 0, Intent(s, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            s, id, Intent(s, s::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val stopAct = Notification.Action.Builder(null, "Detener", stopPi).build()
        val n = Notification.Builder(s, chId)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(pi)
            .addAction(stopAct)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            s.startForeground(id, n, fgType)
        } else {
            s.startForeground(id, n)
        }
    }
}
