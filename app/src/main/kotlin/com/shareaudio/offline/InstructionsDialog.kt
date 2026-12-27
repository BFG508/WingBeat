package com.shareaudio.offline

import android.app.Activity
import android.app.AlertDialog
import android.content.Context

fun AlertDialog.Builder.showWingBeatStyled(ctx: Context): AlertDialog = create().also {
    it.show()
    it.window?.setBackgroundDrawable(AltairTheme.pill(ctx, AltairTheme.CARD, AltairTheme.STROKE, 20))
}

object InstructionsDialog {
    fun show(activity: Activity) {
        val msg = "1. Bluetooth (centro)\n" +
            "Activa o desactiva el Bluetooth del móvil.\n\n" +
            "2. Principal (izquierda)\n" +
            "Elige tus auriculares Bluetooth. Al conectarlos se despliega el ala izquierda y se carga su perfil de retardo.\n\n" +
            "3. Secundario (derecha)\n" +
            "• Emitir enciende una zona wifi privada sin datos móviles y genera un código QR cifrado.\n" +
            "• Escanear QR enlaza ambos móviles en un paso con intercambio poscuántico ML-KEM-768 y cifrado ChaCha20-Poly1305.\n" +
            "• Tras el primer enlace puedes usar Reconectar en un toque si compartís la misma red local.\n\n" +
            "4. Volumen, sincronización y DRM\n" +
            "• Cada dispositivo tiene su barra vertical de volumen. Los botones físicos ajustan ambos a la vez manteniendo la diferencia.\n" +
            "• Motor Rust seguro (paquetes de 5 ms, cero unsafe en el núcleo) + AudioTrack de baja latencia con buffer adaptativo al jitter, controlador PI normalizado, ocultación PLC en pérdidas, interpolación cúbica y retardo guardado por auricular (-5/+5 ms; mantén pulsado para -25/+25 ms).\n" +
            "• Compatible con Android 8.0+ como receptor y Android 10+ como emisor y receptor, con auriculares Bluetooth, cable 3.5 mm o USB-C.\n" +
            "• Netflix y Movistar+ pueden bloquear la captura por DRM. Spotify, VLC y YouTube funcionan sin bloqueo."
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Instrucciones de WingBeat")
            .setMessage(msg)
            .setPositiveButton("Entendido", null)
            .showWingBeatStyled(activity)
    }
}
