package dev.wefter.bridge

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets encrypted with AES-GCM, each under its own Android Keystore key. The Keystore refuses to use such a
 * key until a strong biometric check has unlocked that one [Cipher], so nothing in the app's process, and no
 * copy of its files, can decrypt a secret without the user. Only the ciphertext is written to private shared
 * preferences.
 */
internal class BiometricSecretStore(private val context: Context) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }

    fun isStored(name: String): Boolean = prefs.contains(hash(name))

    /** A cipher to pass to the prompt and then to [write]. */
    fun encryptCipher(name: String): Cipher {
        // The current key is kept while it works: replacing it would lose the stored secret if the user cancels.
        existingKey(name)?.let { key -> initCipher { init(Cipher.ENCRYPT_MODE, key) } }?.let {
            return it
        }
        // What the lost key encrypted is unreadable, and must not be tried with the new key.
        if (isStored(name)) remove(name)
        val key = createKey(alias(name))
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    /**
     * A cipher to pass to the prompt and then to [read], or `null` when the secret can never be decrypted
     * again: the enrolled biometrics changed, or the file was restored from another device's backup.
     */
    fun decryptCipher(name: String): Cipher? {
        val key = existingKey(name) ?: return null
        val iv = stored(name).copyOfRange(0, IV_BYTES)
        return initCipher { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv)) }
    }

    fun write(name: String, cipher: Cipher, value: ByteArray) {
        val encrypted = cipher.iv + cipher.doFinal(value)
        commit { putString(hash(name), Base64.encodeToString(encrypted, Base64.NO_WRAP)) }
    }

    fun read(name: String, cipher: Cipher): ByteArray {
        val encrypted = stored(name)
        return cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
    }

    fun remove(name: String) {
        commit { remove(hash(name)) }
        keyStore.deleteEntry(alias(name))
    }

    private fun stored(name: String): ByteArray {
        val encoded = prefs.getString(hash(name), null) ?: throw IOException("The secret was removed.")
        return Base64.decode(encoded, Base64.NO_WRAP)
    }

    private fun commit(change: SharedPreferences.Editor.() -> Unit) {
        if (!prefs.edit().apply(change).commit()) throw IOException("Could not write to storage.")
    }

    private fun existingKey(name: String): SecretKey? =
            try {
                keyStore.getKey(alias(name), null) as? SecretKey
            } catch (_: UnrecoverableKeyException) {
                // Some versions report a key lost with the screen lock here and not when it is used.
                null
            }

    /** `null` when the enrolled biometrics changed since the key was made. */
    private fun initCipher(init: Cipher.() -> Unit): Cipher? =
            try {
                Cipher.getInstance(TRANSFORMATION).apply(init)
            } catch (_: KeyPermanentlyInvalidatedException) {
                null
            }

    /** Creates the key, replacing one that no longer works. */
    private fun createKey(alias: String): SecretKey {
        val spec =
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setUserAuthenticationRequired(true)
                        .setInvalidatedByBiometricEnrollment(true)
        // Every use needs its own check. Before Android 11 that is the default, and only biometrics can do it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                .apply { init(spec.build()) }
                .generateKey()
    }

    private fun alias(name: String) = "$KEY_ALIAS_PREFIX${hash(name)}"

    /** Names are stored hashed, so they can't be read from the preferences file. */
    private fun hash(name: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(digest, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private companion object {
        const val PREFS_NAME = "wefter_biometric_secrets"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS_PREFIX = "wefter_biometric_secret_"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
