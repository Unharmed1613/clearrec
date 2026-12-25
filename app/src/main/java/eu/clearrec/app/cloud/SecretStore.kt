package eu.clearrec.app.cloud

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.core.content.edit
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface Secrets {
    /** Null also if it can no longer be read. */
    fun get(name: String): String?
    fun set(name: String, value: String?)
}

/** Encrypted with a key that never leaves the phone. */
class SecretStore(private val preferences: SharedPreferences) : Secrets {
    override fun get(name: String): String? {
        val saved = preferences.getString(name, null) ?: return null
        return try {
            val bytes = Base64.getDecoder().decode(saved)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            cipher.updateAAD(name.toByteArray())
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
        } catch (e: Exception) {
            // For example after the key was lost with a system update.
            if (e !is GeneralSecurityException && e !is ProviderException && e !is IllegalArgumentException) throw e
            Log.w("SecretStore", "Not readable", e)
            null
        }
    }

    override fun set(name: String, value: String?) = preferences.edit(commit = true) {
        if (value == null) {
            remove(name)
        } else {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(name.toByteArray())
            putString(name, Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(value.toByteArray())))
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, purposes)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "cloud"
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
