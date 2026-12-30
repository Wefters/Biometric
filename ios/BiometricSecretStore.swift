import Foundation
import LocalAuthentication
import Security

/// Secrets in the Keychain that the Secure Enclave releases only to a context the user has authenticated with
/// Face ID or Touch ID. They never leave the device, and iOS drops them when the enrolled biometrics change.
final class BiometricSecretStore {

    enum State {
        case stored
        case missing
        /// Stored before the enrolled biometrics changed.
        case invalidated
    }

    private let service = "dev.wefter.plugins.biometric"

    /// Remembers which secrets were stored, because iOS reports a dropped one the same way as one that never
    /// existed.
    private let storedNames = UserDefaults(suiteName: "dev.wefter.plugins.biometric")

    /// Looks the secret up without showing a prompt.
    func state(of key: String) -> State {
        let context = LAContext()
        context.interactionNotAllowed = true

        var query = baseQuery(key)
        query[kSecUseAuthenticationContext as String] = context
        query[kSecReturnData as String] = true

        // A protected item answers that it needs the user, which means it exists.
        if SecItemCopyMatching(query as CFDictionary, nil) != errSecItemNotFound { return .stored }
        return storedNames?.bool(forKey: key) == true ? .invalidated : .missing
    }

    /// Stores `value`, replacing any previous value.
    func write(_ key: String, _ value: Data, context: LAContext) -> OSStatus {
        guard let access = SecAccessControlCreateWithFlags(
            nil, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .biometryCurrentSet, nil
        ) else { return errSecParam }

        // Replaced instead of updated, so that the new item belongs to the biometrics enrolled now.
        let removed = remove(key)
        guard removed == errSecSuccess || removed == errSecItemNotFound else { return removed }

        var query = baseQuery(key)
        query[kSecValueData as String] = value
        query[kSecAttrAccessControl as String] = access
        query[kSecUseAuthenticationContext as String] = context
        let status = SecItemAdd(query as CFDictionary, nil)
        if status == errSecSuccess { storedNames?.set(true, forKey: key) }
        return status
    }

    /// Reads the secret with a context the user has just authenticated, so no second prompt is shown.
    func read(_ key: String, context: LAContext) -> (OSStatus, Data?) {
        var query = baseQuery(key)
        query[kSecUseAuthenticationContext as String] = context
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        return (status, item as? Data)
    }

    @discardableResult
    func remove(_ key: String) -> OSStatus {
        storedNames?.removeObject(forKey: key)
        return SecItemDelete(baseQuery(key) as CFDictionary)
    }

    /// Keychain query that identifies the item for `key` in this plugin's service.
    private func baseQuery(_ key: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
    }
}
