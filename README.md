# @wefterjs/biometric

Official Wefter plugin for native biometric authentication on Android (BiometricPrompt) and iOS (LocalAuthentication).

## Features

- Check hardware presence and user enrollment for Face ID, Touch ID, or Optic ID.
- Display native OS authentication dialogs with configurable titles and cancel buttons.
- Support optional fallback to device PIN, pattern, or passcode credentials.
- Configurable authentication timeout protection.
- Store small secrets that the device's secure hardware releases only after a biometric check.

## Installation and setup

Install the plugin package in your Wefter application:

```bash
wefter add @wefterjs/biometric
wefter sync
```

### Native permissions and dependencies

When synchronized:

- Android automatically receives the `android.permission.USE_BIOMETRIC` permission and the `androidx.biometric:biometric:1.1.0` Gradle dependency.
- iOS automatically configures the `NSFaceIDUsageDescription` key in `Info.plist`.

## JavaScript API reference

Import `Biometric` from `@wefterjs/biometric`:

```ts
import { Biometric } from "@wefterjs/biometric";
```

### Check biometric availability

Verify if biometric authentication hardware exists, is enrolled, and is currently available:

```ts
const status = await Biometric.isAvailable({
  allowDeviceCredential: true, // Allow device PIN or passcode as alternative
});

if (status.available) {
  console.log("Supported biometry type:", status.biometryType);
  // "touchId", "faceId", "opticId", or "none"
} else {
  console.log("Biometrics unavailable:", status.message, status.code);
}
```

### Authenticate user

Prompt the user to authenticate using biometric sensors:

```ts
try {
  const result = await Biometric.authenticate({
    title: "Verify your identity",
    subtitle: "Confirm biometric credentials to access your account",
    cancelText: "Cancel",
    allowDeviceCredential: true,
    timeoutMs: 30000,
  });

  if (result.success) {
    console.log("Authentication confirmed");
  }
} catch (error) {
  console.error("Authentication cancelled or failed:", error);
}
```

The call resolves with `{ success: true }` upon successful identity confirmation. If the user cancels the prompt, fails too many attempts, or times out, the returned Promise rejects with a `WefterBridgeError`.

Show one prompt at a time. While one is open, another call that needs a prompt rejects with code `PROMPT_OPEN` on Android; on iOS it replaces the open prompt, whose call rejects with `USER_CANCELED`.

### Store a secret behind biometrics

`authenticate` only tells your JavaScript that the user was recognised. To protect something, such as the token that signs the user in, store it as a secret: it stays encrypted by the device's secure hardware until the user passes a biometric check, so a changed script or a copied file can't skip the prompt.

```ts
const { available } = await Biometric.isAvailable({ strongOnly: true });

if (available) {
  await Biometric.setSecret({ key: "session", value: token, title: "Turn on fingerprint sign-in" });
}

// At the next start:
const { exists } = await Biometric.hasSecret({ key: "session" });

if (exists) {
  try {
    const { value } = await Biometric.getSecret({ key: "session", title: "Unlock" });
    // Send `value` to your server, or decrypt local data with it.
  } catch (error) {
    if (error instanceof WefterBridgeError && error.code === "SECRET_INVALIDATED") {
      // The user added or reset a fingerprint or face. Ask for the password, then store a new secret.
    }
  }
}

await Biometric.removeSecret({ key: "session" });
```

| Method | Prompt | Result |
| --- | --- | --- |
| `setSecret({ key, value, ...prompt })` | Yes | `{ success: true }`. Replaces a previous value. |
| `getSecret({ key, ...prompt })` | Only when a secret is stored | `{ value }`, with `null` when none is stored. |
| `hasSecret({ key })` | No | `{ exists }`. |
| `removeSecret({ key })` | No | `{ success: true }`, also when none was stored. |

`...prompt` is any of `title`, `subtitle`, `cancelText` and `timeoutMs`. A key has at most 255 characters and a value at most 8192 bytes.

Failed calls reject with a `WefterBridgeError`, whose `code` is one of:

- `SECRET_INVALIDATED`: the enrolled biometrics changed since the secret was stored. It has been deleted.
- `USER_CANCELED`, `LOCKED_OUT`, `AUTH_FAILED` or `AUTH_ERROR`: the prompt did not succeed. The secret is kept.
- `NONE_ENROLLED`, `NO_HARDWARE`, `HW_UNAVAILABLE` and the other codes of `isAvailable`: strong biometrics can't be used now.
- `KEY_REQUIRED`, `KEY_TOO_LONG`, `VALUE_REQUIRED` or `VALUE_TOO_LARGE`: invalid input.
- `WRITE_FAILED`, `READ_FAILED` or `REMOVE_FAILED`: the device's storage failed.

The device passcode never unlocks a secret, and a secret can be lost when biometrics change, so always keep another way in, such as a password. Once `getSecret` returns, the value is in your page's memory like any other data.

## Text

Without a `title` (Android) or reason (iOS), the prompt shows `biometric.title` / `biometric.reason` in the user's language; without `cancelText`, the shell's Cancel (`dialog.cancel`).

## Platform implementation notes

### Android

- Uses `androidx.biometric.BiometricPrompt` with `BiometricManager.Authenticators.BIOMETRIC_STRONG`.
- `strongOnly` accepts only `BIOMETRIC_STRONG`. Face unlock on many phones is weaker and doesn't count.
- Each secret is encrypted with AES-256-GCM under its own Android Keystore key, which needs a strong biometric check for every use (`CryptoObject`) and is invalidated when biometrics are enrolled.
- When `allowDeviceCredential` is true, adds `BIOMETRIC_WEAK` and `DEVICE_CREDENTIAL` flags to allow pattern, PIN, or password unlock.

### iOS

- Uses Apple's `LocalAuthentication` framework (`LAContext`).
- Validates policy using `deviceOwnerAuthenticationWithBiometrics` or `deviceOwnerAuthentication` based on the `allowDeviceCredential` option.
- Secrets are Keychain items with `.biometryCurrentSet` access control, for this device only. They need a device passcode to be set, and can outlive the app being uninstalled.
- Queries `biometryType` on `LAContext` to distinguish between Touch ID, Face ID, and Optic ID.

## License

[MIT](LICENSE) © 2026 Sandip Ghimire
