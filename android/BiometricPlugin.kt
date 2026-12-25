package dev.wefter.bridge

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher
import org.json.JSONObject

/** Biometric authentication with AndroidX `BiometricPrompt`, and secrets only it can unlock. */
class BiometricPlugin(context: Context, dispatcher: BridgeDispatcher) :
        WefterPlugin(context, dispatcher) {

        private val activity: FragmentActivity
                get() = context as FragmentActivity

        private val secrets = BiometricSecretStore(context)

        /** Whether a prompt is on screen. Used on the main thread only. */
        private var promptOpen = false

        /**
         * Whether biometrics (or, with `allowDeviceCredential`, the screen lock) can be used. Reasons for
         * unavailability are reported in the result rather than as an error.
         */
        @WefterMethod
        fun isAvailable(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val authenticators =
                        if (payload.optBoolean("strongOnly", false)) BIOMETRIC_STRONG
                        else authenticatorsFor(payload.optBoolean("allowDeviceCredential", false))
                val availability = BiometricManager.from(activity).canAuthenticate(authenticators)

                if (availability == BiometricManager.BIOMETRIC_SUCCESS) {
                        resolve(callback, JSONObject().put("available", true))
                        return
                }

                val (code, message) = describeUnavailable(availability)
                resolve(
                        callback,
                        JSONObject()
                                .put("available", false)
                                .put("code", code)
                                .put("message", message)
                )
        }

        /**
         * Shows the system biometric prompt. Rejects when the user cancels or authentication fails; a single
         * unrecognised attempt lets the user try again.
         */
        @WefterMethod
        fun authenticate(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val authenticators = authenticatorsFor(payload.optBoolean("allowDeviceCredential", false))
                showPrompt(payload, authenticators, null, callback) {
                        resolve(callback, JSONObject().put("success", true))
                }
        }

        /** Shows the prompt, then encrypts `value` and stores it under `key`. */
        @WefterMethod
        fun setSecret(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val key = validateKey(payload, callback) ?: return
                val value = payload.opt("value") as? String
                if (value == null) {
                        reject(callback, "VALUE_REQUIRED", "A string value is required.")
                        return
                }
                val bytes = value.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_VALUE_LENGTH) {
                        reject(callback, "VALUE_TOO_LARGE", "Value must not exceed $MAX_VALUE_LENGTH bytes.")
                        return
                }
                // Checked first: the Keystore can't create the key while no biometrics are enrolled.
                if (!checkAvailable(BIOMETRIC_STRONG, callback)) return

                val cipher =
                        try {
                                secrets.encryptCipher(key)
                        } catch (e: Exception) {
                                reject(callback, "WRITE_FAILED", e.message ?: "Could not access the secure keystore.")
                                return
                        }

                showPrompt(payload, BIOMETRIC_STRONG, cipher, callback) { unlocked ->
                        try {
                                secrets.write(key, unlocked!!, bytes)
                                resolve(callback, JSONObject().put("success", true))
                        } catch (e: Exception) {
                                reject(callback, "WRITE_FAILED", e.message ?: "Could not store the secret.")
                        }
                }
        }

        /** Shows the prompt, then decrypts the secret stored under `key`; `null` without a prompt when there is none. */
        @WefterMethod
        fun getSecret(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val key = validateKey(payload, callback) ?: return

                val cipher =
                        try {
                                if (!secrets.isStored(key)) {
                                        resolve(callback, JSONObject().put("value", JSONObject.NULL))
                                        return
                                }
                                secrets.decryptCipher(key)
                        } catch (e: Exception) {
                                reject(callback, "READ_FAILED", e.message ?: "Could not access the secure keystore.")
                                return
                        }
                if (cipher == null) {
                        secrets.remove(key)
                        reject(
                                callback,
                                "SECRET_INVALIDATED",
                                "The device's biometrics changed, so the secret can no longer be read."
                        )
                        return
                }

                showPrompt(payload, BIOMETRIC_STRONG, cipher, callback) { unlocked ->
                        try {
                                val value = String(secrets.read(key, unlocked!!), Charsets.UTF_8)
                                resolve(callback, JSONObject().put("value", value))
                        } catch (e: Exception) {
                                reject(callback, "READ_FAILED", e.message ?: "Could not read the secret.")
                        }
                }
        }

        /** Whether a secret that can still be decrypted is stored under `key`. */
        @WefterMethod
        fun hasSecret(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val key = validateKey(payload, callback) ?: return
                try {
                        val exists = secrets.isStored(key) && secrets.decryptCipher(key) != null
                        resolve(callback, JSONObject().put("exists", exists))
                } catch (e: Exception) {
                        reject(callback, "READ_FAILED", e.message ?: "Could not access the secure keystore.")
                }
        }

        /** Deletes the secret stored under `key` and its encryption key. A missing secret is not an error. */
        @WefterMethod
        fun removeSecret(payload: JSONObject, callback: (Result<Any>) -> Unit) {
                val key = validateKey(payload, callback) ?: return
                try {
                        secrets.remove(key)
                        resolve(callback, JSONObject().put("success", true))
                } catch (e: Exception) {
                        reject(callback, "REMOVE_FAILED", e.message ?: "Could not remove the secret.")
                }
        }

        /**
         * Shows the system prompt and calls [onSuccess] once the user is recognised, with [cipher] unlocked by
         * the secure hardware when one was given. Rejects the call in every other case.
         *
         * Only one prompt can be open. Android would keep showing the first one and give its result to the
         * second call, leaving the first without an answer. The second call is rejected rather than replacing
         * the open prompt, because cancelling a prompt that is still appearing can crash Android 15 itself.
         */
        private fun showPrompt(
                payload: JSONObject,
                authenticators: Int,
                cipher: Cipher?,
                callback: (Result<Any>) -> Unit,
                onSuccess: (Cipher?) -> Unit
        ) {
                val title = payload.optString("title").ifBlank { WefterText.get(context, "biometric.title") }
                val subtitle = payload.optString("subtitle", "").takeIf { it.isNotBlank() }
                val cancelText = payload.optString("cancelText").ifBlank { WefterText.get(context, "dialog.cancel") }

                if (!checkAvailable(authenticators, callback)) return

                activity.runOnUiThread {
                        if (promptOpen) {
                                reject(callback, "PROMPT_OPEN", "Another biometric prompt is already open.")
                                return@runOnUiThread
                        }
                        // In the background Android shows no prompt and never says so, so the call would hang.
                        if (activity.supportFragmentManager.isStateSaved) {
                                reject(callback, "USER_CANCELED", "Authentication was canceled")
                                return@runOnUiThread
                        }

                        val executor = ContextCompat.getMainExecutor(activity)

                        val promptCallback =
                                object : BiometricPrompt.AuthenticationCallback() {
                                        override fun onAuthenticationSucceeded(
                                                result: BiometricPrompt.AuthenticationResult
                                        ) {
                                                promptOpen = false
                                                onSuccess(result.cryptoObject?.cipher)
                                        }

                                        override fun onAuthenticationError(
                                                errorCode: Int,
                                                errString: CharSequence
                                        ) {
                                                promptOpen = false
                                                val userInitiated =
                                                        errorCode ==
                                                                BiometricPrompt
                                                                        .ERROR_USER_CANCELED ||
                                                                errorCode ==
                                                                        BiometricPrompt
                                                                                .ERROR_NEGATIVE_BUTTON ||
                                                                errorCode ==
                                                                        BiometricPrompt
                                                                                .ERROR_CANCELED
                                                val lockedOut =
                                                        errorCode ==
                                                                BiometricPrompt.ERROR_LOCKOUT ||
                                                                errorCode ==
                                                                        BiometricPrompt
                                                                                .ERROR_LOCKOUT_PERMANENT

                                                when {
                                                        userInitiated ->
                                                                reject(
                                                                        callback,
                                                                        "USER_CANCELED",
                                                                        "Authentication was canceled"
                                                                )
                                                        lockedOut ->
                                                                reject(
                                                                        callback,
                                                                        "LOCKED_OUT",
                                                                        errString.toString()
                                                                )
                                                        else ->
                                                                reject(
                                                                        callback,
                                                                        "AUTH_ERROR",
                                                                        errString.toString()
                                                                )
                                                }
                                        }

                                        override fun onAuthenticationFailed() {}
                                }

                        val builder =
                                BiometricPrompt.PromptInfo.Builder()
                                        .setTitle(title)
                                        .apply { subtitle?.let { setSubtitle(it) } }
                                        .setAllowedAuthenticators(authenticators)

                        if ((authenticators and DEVICE_CREDENTIAL) == 0) {
                                builder.setNegativeButtonText(cancelText)
                        }

                        val prompt = BiometricPrompt(activity, executor, promptCallback)
                        promptOpen = true
                        if (cipher == null) prompt.authenticate(builder.build())
                        else prompt.authenticate(builder.build(), BiometricPrompt.CryptoObject(cipher))
                }
        }

        /** Whether [authenticators] can be used now. Rejects the call when they can't. */
        private fun checkAvailable(authenticators: Int, callback: (Result<Any>) -> Unit): Boolean {
                val availability = BiometricManager.from(activity).canAuthenticate(authenticators)
                if (availability == BiometricManager.BIOMETRIC_SUCCESS) return true
                val (code, message) = describeUnavailable(availability)
                reject(callback, code, message)
                return false
        }

        /** The trimmed `key` from the payload, or `null` after rejecting the call when it is missing or too long. */
        private fun validateKey(payload: JSONObject, callback: (Result<Any>) -> Unit): String? {
                val key = (payload.opt("key") as? String)?.trim().orEmpty()
                if (key.isEmpty()) {
                        reject(callback, "KEY_REQUIRED", "A non-empty key is required.")
                        return null
                }
                if (key.length > MAX_KEY_LENGTH) {
                        reject(callback, "KEY_TOO_LONG", "Key must not exceed $MAX_KEY_LENGTH characters.")
                        return null
                }
                return key
        }

        /** The authenticator types to allow. */
        private fun authenticatorsFor(allowDeviceCredential: Boolean): Int =
                if (allowDeviceCredential) {
                        BIOMETRIC_STRONG or BIOMETRIC_WEAK or DEVICE_CREDENTIAL
                } else {
                        BIOMETRIC_STRONG or BIOMETRIC_WEAK
                }

        /** Error code and message explaining why authentication is unavailable. */
        private fun describeUnavailable(availability: Int): Pair<String, String> =
                when (availability) {
                        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                                "NO_HARDWARE" to "This device has no biometric hardware."
                        BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
                                "HW_UNAVAILABLE" to "Biometric hardware is currently unavailable."
                        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                                "NONE_ENROLLED" to
                                        "No fingerprint or face is enrolled on this device."
                        BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED ->
                                "SECURITY_UPDATE_REQUIRED" to
                                        "A security update is required before biometrics can be used."
                        BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED ->
                                "UNSUPPORTED" to
                                        "Biometric authentication is not supported on this device."
                        else -> "UNAVAILABLE" to "Biometric authentication is not available."
                }

        private companion object {
                const val MAX_KEY_LENGTH = 255
                const val MAX_VALUE_LENGTH = 8192
        }
}
