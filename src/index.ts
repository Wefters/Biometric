/**
 * Authenticates the user with Face ID, Touch ID or the device's biometrics, optionally falling back to the
 * device passcode. Can also keep small secrets that the device only decrypts after a biometric check.
 */

import { invokeNative } from "@wefterjs/core";

/** Kind of biometric sensor available. */
export type BiometryType = "touchId" | "faceId" | "opticId" | "none";

/**
 * `allowDeviceCredential` also counts the device passcode as available. `strongOnly` counts only biometrics
 * secure enough for {@link Biometric.setSecret}, which leaves out face unlock on many Android phones; it
 * takes precedence over `allowDeviceCredential`.
 */
export interface BiometricAvailabilityOptions {
  allowDeviceCredential?: boolean;
  strongOnly?: boolean;
}

/**
 * Whether authentication can be used. When it cannot, `code` and `message` say why (for example no
 * biometrics enrolled).
 */
export interface BiometricAvailability {
  available: boolean;
  biometryType?: BiometryType;
  code?: string;
  message?: string;
}

/**
 * Text for the system prompt, whether the passcode may be used instead, and how long to wait for the user
 * (default one minute).
 */
export interface AuthenticateOptions {
  title?: string;
  subtitle?: string;
  cancelText?: string;
  allowDeviceCredential?: boolean;
  timeoutMs?: number;
}

/** Returned when the user authenticated. A failure or cancellation rejects instead. */
export interface AuthenticateResult {
  success: true;
}

/** Text for the system prompt shown before a secret is stored or read, and how long to wait (default one minute). */
export interface SecretPromptOptions {
  title?: string;
  subtitle?: string;
  cancelText?: string;
  timeoutMs?: number;
}

/** The secret a call is about: a name of at most 255 characters. */
export interface SecretKeyOptions {
  key: string;
}

/** A secret to store under `key`, of at most 8192 bytes. */
export interface SetSecretOptions extends SecretKeyOptions, SecretPromptOptions {
  value: string;
}

/** The secret to read. */
export interface GetSecretOptions extends SecretKeyOptions, SecretPromptOptions {}

/** The secret, or `null` when none is stored under the key. */
export interface GetSecretResult {
  value: string | null;
}

/** Whether a readable secret is stored under the key. */
export interface HasSecretResult {
  exists: boolean;
}

/** Returned when a secret was stored or removed. */
export interface SecretWriteResult {
  success: true;
}

/** The prompt waits for the user, so it needs longer than the bridge's default timeout. */
const DEFAULT_PROMPT_TIMEOUT_MS = 60_000;

/** Calls a method that shows a prompt, keeping `timeoutMs` out of the payload. */
function invokeWithPrompt<T>(method: string, options: { timeoutMs?: number }): Promise<T> {
  const { timeoutMs, ...payload } = options;
  return invokeNative("biometric", method, payload, { timeoutMs: timeoutMs ?? DEFAULT_PROMPT_TIMEOUT_MS });
}

/** The Biometric plugin. */
export const Biometric = {
  /** Whether biometric (or passcode) authentication can be used, and which sensor the device has. */
  isAvailable(options: BiometricAvailabilityOptions = {}): Promise<BiometricAvailability> {
    return invokeNative("biometric", "isAvailable", options);
  },
  /**
   * Shows the system authentication prompt.
   *
   * @throws {WefterBridgeError} When the user cancels or authentication fails.
   */
  authenticate(options: AuthenticateOptions = {}): Promise<AuthenticateResult> {
    return invokeWithPrompt("authenticate", options);
  },
  /**
   * Shows the biometric prompt, then stores `value` under `key`, replacing any previous value. The device's
   * secure hardware releases it only after another biometric check; the passcode is not accepted.
   *
   * Adding or resetting biometrics on the device makes the secret unreadable for good, so keep another way
   * to sign in.
   *
   * @throws {WefterBridgeError} When the user cancels, strong biometrics are not available, or the key or
   *   value is invalid.
   */
  setSecret(options: SetSecretOptions): Promise<SecretWriteResult> {
    return invokeWithPrompt("setSecret", options);
  },
  /**
   * Shows the biometric prompt and returns the secret stored under `key`. Without one, returns `null`
   * and shows no prompt.
   *
   * @throws {WefterBridgeError} With code `SECRET_INVALIDATED` when the device's biometrics changed since the
   *   secret was stored. It is deleted then. Also when the user cancels or authentication fails.
   */
  getSecret(options: GetSecretOptions): Promise<GetSecretResult> {
    return invokeWithPrompt("getSecret", options);
  },
  /** Whether a secret is stored under `key` and, as far as the device can tell, still readable. No prompt. */
  hasSecret(options: SecretKeyOptions): Promise<HasSecretResult> {
    return invokeNative("biometric", "hasSecret", options);
  },
  /** Deletes the secret stored under `key`. Shows no prompt, and a missing secret is not an error. */
  removeSecret(options: SecretKeyOptions): Promise<SecretWriteResult> {
    return invokeNative("biometric", "removeSecret", options);
  },
};
