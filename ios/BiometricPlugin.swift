import Foundation
import LocalAuthentication
import Security

/// Biometric authentication with the LocalAuthentication framework, and secrets only it can unlock.
final class BiometricPlugin: WefterPlugin {

    private let secrets = BiometricSecretStore()
    private let maxKeyLength = 255
    private let maxValueLength = 8192

    /// Whether biometrics (or, with `allowDeviceCredential`, the passcode) can be used, and which sensor the
    /// device has. `strongOnly` rules out the passcode; every Apple sensor is strong enough. Reasons for unavailability are reported in the result rather than as an error.
    // @WefterMethod
    func isAvailable(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        let strongOnly = payload["strongOnly"] as? Bool ?? false
        let allowDeviceCredential = !strongOnly && payload["allowDeviceCredential"] as? Bool ?? false
        let context = LAContext()
        let policy: LAPolicy = allowDeviceCredential
            ? .deviceOwnerAuthentication
            : .deviceOwnerAuthenticationWithBiometrics

        var evalError: NSError?
        guard context.canEvaluatePolicy(policy, error: &evalError) else {
            let (code, message) = BiometricPlugin.describeUnavailable(evalError)
            resolve(callback, data: ["available": false, "code": code, "message": message])
            return
        }

        resolve(callback, data: [
            "available": true,
            "biometryType": BiometricPlugin.biometryTypeName(context.biometryType),
        ])
    }

    /// Shows the Face ID / Touch ID prompt. Rejects when the user cancels or authentication fails.
    // @WefterMethod
    func authenticate(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        let allowDeviceCredential = payload["allowDeviceCredential"] as? Bool ?? false
        showPrompt(payload, allowDeviceCredential: allowDeviceCredential, callback) { [weak self] _ in
            self?.resolve(callback, data: ["success": true])
        }
    }

    /// Shows the prompt, then stores `value` under `key` in the Keychain.
    // @WefterMethod
    func setSecret(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        guard let key = validatedKey(payload, callback) else { return }
        guard let value = payload["value"] as? String else {
            reject(callback, code: "VALUE_REQUIRED", message: "A string value is required.")
            return
        }
        guard value.utf8.count <= maxValueLength else {
            reject(callback, code: "VALUE_TOO_LARGE", message: "Value must not exceed \(maxValueLength) bytes.")
            return
        }

        showPrompt(payload, allowDeviceCredential: false, callback) { [weak self] context in
            guard let self = self else { return }
            let status = self.secrets.write(key, Data(value.utf8), context: context)
            if status == errSecSuccess {
                self.resolve(callback, data: ["success": true])
            } else {
                self.reject(callback, code: "WRITE_FAILED", message: "Could not write to Keychain (status \(status)).")
            }
        }
    }

    /// Shows the prompt, then reads the secret stored under `key`; `null` without a prompt when there is none.
    // @WefterMethod
    func getSecret(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        guard let key = validatedKey(payload, callback) else { return }

        switch secrets.state(of: key) {
        case .missing:
            resolve(callback, data: ["value": NSNull()])
            return
        case .invalidated:
            rejectInvalidated(key, callback)
            return
        case .stored:
            break
        }

        showPrompt(payload, allowDeviceCredential: false, callback) { [weak self] context in
            guard let self = self else { return }
            let (status, data) = self.secrets.read(key, context: context)
            if status == errSecSuccess, let data = data, let value = String(data: data, encoding: .utf8) {
                self.resolve(callback, data: ["value": value])
            } else if status == errSecItemNotFound {
                self.rejectInvalidated(key, callback)
            } else {
                self.reject(callback, code: "READ_FAILED", message: "Could not read from Keychain (status \(status)).")
            }
        }
    }

    /// Whether a readable secret is stored under `key`.
    // @WefterMethod
    func hasSecret(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        guard let key = validatedKey(payload, callback) else { return }
        resolve(callback, data: ["exists": secrets.state(of: key) == .stored])
    }

    /// Deletes the secret stored under `key`. A missing secret is not an error.
    // @WefterMethod
    func removeSecret(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        guard let key = validatedKey(payload, callback) else { return }
        let status = secrets.remove(key)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            reject(callback, code: "REMOVE_FAILED", message: "Could not remove Keychain item (status \(status)).")
            return
        }
        resolve(callback, data: ["success": true])
    }

    /// Deletes what is left of a secret the changed biometrics made unreadable, and rejects the call.
    private func rejectInvalidated(_ key: String, _ callback: @escaping (Result<Any, Error>) -> Void) {
        secrets.remove(key)
        reject(callback, code: "SECRET_INVALIDATED",
               message: "The device's biometrics changed, so the secret can no longer be read.")
    }

    /// The trimmed `key` from the payload, or `nil` after rejecting the call when it is missing or too long.
    private func validatedKey(_ payload: [String: Any], _ callback: @escaping (Result<Any, Error>) -> Void) -> String? {
        let key = (payload["key"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if key.isEmpty {
            reject(callback, code: "KEY_REQUIRED", message: "A non-empty key is required.")
            return nil
        }
        if key.count > maxKeyLength {
            reject(callback, code: "KEY_TOO_LONG", message: "Key must not exceed \(maxKeyLength) characters.")
            return nil
        }
        return key
    }

    /// Shows the system prompt and calls `onSuccess` with the authenticated context, on a background queue.
    /// Rejects the call in every other case.
    private func showPrompt(
        _ payload: [String: Any],
        allowDeviceCredential: Bool,
        _ callback: @escaping (Result<Any, Error>) -> Void,
        onSuccess: @escaping (LAContext) -> Void
    ) {
        let title = payload["title"] as? String
        let subtitle = payload["subtitle"] as? String
        let reason = subtitle ?? title ?? WefterText.get("biometric.reason")

        let context = LAContext()
        if let cancelText = payload["cancelText"] as? String {
            context.localizedCancelTitle = cancelText
        }

        let policy: LAPolicy = allowDeviceCredential
            ? .deviceOwnerAuthentication
            : .deviceOwnerAuthenticationWithBiometrics

        var evalError: NSError?
        guard context.canEvaluatePolicy(policy, error: &evalError) else {
            let (code, message) = BiometricPlugin.describeUnavailable(evalError)
            reject(callback, code: code, message: message)
            return
        }

        context.evaluatePolicy(policy, localizedReason: reason) { [weak self] success, authenticationError in
            guard let self = self else { return }
            if success {
                onSuccess(context)
            } else {
                let (code, message) = BiometricPlugin.describeFailure(authenticationError)
                self.reject(callback, code: code, message: message)
            }
        }
    }

    /// JavaScript name of a biometry type.
    private static func biometryTypeName(_ type: LABiometryType) -> String {
        switch type {
        case .faceID: return "faceId"
        case .touchID: return "touchId"
        case .opticID: return "opticId"
        default: return "none"
        }
    }

    /// Error code and message explaining why authentication is unavailable.
    private static func describeUnavailable(_ error: NSError?) -> (code: String, message: String) {
        guard let laError = error as? LAError else {
            return ("UNAVAILABLE", "Biometric authentication is not available on this device.")
        }

        switch laError.code {
        case .biometryNotAvailable:
            return ("HW_UNAVAILABLE", "Biometric hardware is currently unavailable.")
        case .biometryNotEnrolled:
            return ("NONE_ENROLLED", "No Face ID or Touch ID is enrolled on this device.")
        case .biometryLockout:
            return ("LOCKED_OUT", "Biometric authentication is temporarily locked. Use the device passcode to unlock it.")
        case .passcodeNotSet:
            return ("PASSCODE_NOT_SET", "Set a device passcode to use biometric authentication.")
        default:
            return ("UNAVAILABLE", laError.localizedDescription)
        }
    }

    /// Error code and message for a failed or cancelled authentication.
    private static func describeFailure(_ error: Error?) -> (code: String, message: String) {
        guard let laError = error as? LAError else {
            return ("AUTH_ERROR", error?.localizedDescription ?? "Biometric authentication failed.")
        }

        switch laError.code {
        case .userCancel, .systemCancel, .appCancel:
            return ("USER_CANCELED", "Authentication was canceled.")
        case .userFallback:
            return ("USER_CANCELED", "User chose to enter the device passcode instead.")
        case .biometryLockout:
            return ("LOCKED_OUT", "Too many attempts. Biometric authentication is temporarily locked.")
        case .authenticationFailed:
            return ("AUTH_FAILED", "Biometric authentication failed.")
        default:
            return ("AUTH_ERROR", laError.localizedDescription)
        }
    }
}
