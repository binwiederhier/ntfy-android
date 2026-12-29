package io.heckel.ntfy.account

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.heckel.ntfy.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts the account token before it is written to disk.
 */
interface TokenCipher {
    fun encrypt(plain: String): String

    /** Returns null if the value cannot be decrypted (anymore), e.g. after the app data was restored on another phone. */
    fun decrypt(encrypted: String): String?
}

/**
 * AES-GCM with a key that lives in the Android Keystore and never leaves it, so the token on disk is useless
 * without this phone: a copy of the app data (backup, restore on a new phone) comes up logged out.
 *
 * If the Keystore doesn't work (it is flaky on a few devices), the token is stored as is, like the passwords
 * under "Manage users" always were. Logging in must not depend on it.
 */
class KeystoreTokenCipher : TokenCipher {
    override fun encrypt(plain: String): String {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX_KEYSTORE + Base64.encodeToString(encrypted, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Keystore unavailable, storing the token without encryption", e)
            PREFIX_PLAIN + plain
        }
    }

    override fun decrypt(encrypted: String): String? {
        if (encrypted.startsWith(PREFIX_PLAIN)) {
            return encrypted.removePrefix(PREFIX_PLAIN)
        } else if (!encrypted.startsWith(PREFIX_KEYSTORE)) {
            return null
        }
        return try {
            val bytes = Base64.decode(encrypted.removePrefix(PREFIX_KEYSTORE), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to decrypt the token", e)
            null
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(spec) }.generateKey()
    }

    companion object {
        private const val TAG = "NtfyTokenCipher"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ntfy_account_token" // Do not change
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val PREFIX_KEYSTORE = "ks1:" // Do not change
        private const val PREFIX_PLAIN = "plain:" // Do not change
    }
}
