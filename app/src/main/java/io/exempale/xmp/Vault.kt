package io.exempale.xmp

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
        check(
            prefs
                .edit()
                .putString(
                    slot,
                    Base64.encodeToString(
                        cipher.iv + cipher.doFinal(s.toByteArray()),
                        Base64.NO_WRAP,
                    ),
                )
                .commit()
        )
    }

    fun clear() {
        prefs.edit().remove(slot).apply()
    }

    fun read(): String? {
        val bytes = Base64.decode(prefs.getString(slot, null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }
}
