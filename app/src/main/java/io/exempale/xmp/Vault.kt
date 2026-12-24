package io.exempale.xmp

import androidx.core.content.edit

import android.content.Context
import android.security.keystore.*
import android.util.Base64
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

class Vault(context: Context, private val slot: String = "auth") {
    private val prefs = context.getSharedPreferences("private", 0)
    private val alias = "xmp.ym"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey
            ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes("GCM")
                        .setEncryptionPaddings("NoPadding")
                        .build()
                )
                generateKey()
            }
    }

    fun save(s: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(s.toByteArray()), Base64.NO_WRAP)
        // The caller must know if persistence failed before confirming sign-in.
        check(storeEncryptedValue(encoded)) { "Не удалось сохранить аккаунт" }
    }

    // SharedPreferences.edit(commit = true) returns Unit and loses the disk write result.
    @android.annotation.SuppressLint("UseKtx")
    private fun storeEncryptedValue(encoded: String): Boolean {
        return prefs.edit().putString(slot, encoded).commit()
    }

    fun clear() {
        prefs.edit { remove(slot) }
    }

    fun read(): String? {
        val bytes = Base64.decode(prefs.getString(slot, null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }
}
