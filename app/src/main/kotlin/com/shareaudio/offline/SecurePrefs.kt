package com.shareaudio.offline

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore (AES-256-GCM) storage for sensitive pairing data (PINs).
 * Never persists plaintext PINs to SharedPreferences XML.
 */
object SecurePrefs {

    private const val PREFS_NAME = "wingbeat_prefs"
    private const val KEY_ALIAS = "wingbeat_prefs_aes256"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENC_PREFIX = "ENC1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun ByteArray.wipe() {
        Arrays.fill(this, 0.toByte())
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return kg.generateKey()
    }

    fun putSecret(ctx: Context, key: String, value: String) {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (value.isEmpty()) {
            sp.edit().remove(key).apply()
            return
        }
        val plain = value.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain)
            val blob = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, blob, 0, iv.size)
            System.arraycopy(ct, 0, blob, iv.size, ct.size)
            val encoded = ENC_PREFIX + Base64.encodeToString(blob, Base64.NO_WRAP)
            sp.edit().putString(key, encoded).apply()
        } catch (_: Throwable) {
            // Do not fall back to plaintext storage.
            sp.edit().remove(key).apply()
        } finally {
            plain.wipe()
        }
    }

    fun getSecret(ctx: Context, key: String): String {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = sp.getString(key, "") ?: ""
        if (raw.isEmpty()) return ""
        if (!raw.startsWith(ENC_PREFIX)) {
            // Purge any legacy plaintext secret from disk.
            sp.edit().remove(key).apply()
            return ""
        }
        return try {
            val blob = Base64.decode(raw.substring(ENC_PREFIX.length), Base64.NO_WRAP)
            if (blob.size <= IV_BYTES + 16) return ""
            val iv = blob.copyOfRange(0, IV_BYTES)
            val ct = blob.copyOfRange(IV_BYTES, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            val plain = cipher.doFinal(ct)
            try {
                String(plain, Charsets.UTF_8)
            } finally {
                plain.wipe()
            }
        } catch (_: Throwable) {
            sp.edit().remove(key).apply()
            ""
        }
    }

    fun remove(ctx: Context, vararg keys: String) {
        val ed = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        for (k in keys) ed.remove(k)
        ed.apply()
    }
}
