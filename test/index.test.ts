// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { installMockBridge, uninstallMockBridge } from "@wefterjs/core/testing";
import { WefterBridgeError } from "@wefterjs/core";
import { Biometric } from "../src/index.js";

afterEach(() => {
  uninstallMockBridge();
});

describe("Biometric.isAvailable", () => {
  it("resolves with what the native side reports when available", async () => {
    installMockBridge({
      biometric: (method) => {
        if (method === "isAvailable") return { available: true, biometryType: "faceId" };
        throw new Error(`unexpected method ${method}`);
      },
    });

    const result = await Biometric.isAvailable();

    expect(result).toEqual({ available: true, biometryType: "faceId" });
  });

  it("resolves (does not reject) when biometrics aren't available", async () => {
    installMockBridge({
      biometric: () => ({ available: false, code: "NONE_ENROLLED", message: "No fingerprint enrolled" }),
    });

    const result = await Biometric.isAvailable();

    expect(result.available).toBe(false);
    expect(result.code).toBe("NONE_ENROLLED");
  });

  it("forwards allowDeviceCredential in the payload", async () => {
    installMockBridge({
      biometric: (_method, payload) => {
        expect(payload).toEqual({ allowDeviceCredential: true });
        return { available: true };
      },
    });

    await Biometric.isAvailable({ allowDeviceCredential: true });
  });
});

describe("Biometric.authenticate", () => {
  it("resolves with success on a granted prompt", async () => {
    installMockBridge({
      biometric: (method) => {
        if (method === "authenticate") return { success: true };
        throw new Error(`unexpected method ${method}`);
      },
    });

    const result = await Biometric.authenticate({ title: "Sign in" });

    expect(result).toEqual({ success: true });
  });

  it("forwards prompt options in the payload, without leaking timeoutMs into it", async () => {
    installMockBridge({
      biometric: (_method, payload) => {
        expect(payload).toEqual({ title: "Sign in", subtitle: "Confirm it's you" });
        return { success: true };
      },
    });

    await Biometric.authenticate({ title: "Sign in", subtitle: "Confirm it's you", timeoutMs: 5000 });
  });

  it("surfaces a denial as a WefterBridgeError the app can branch on", async () => {
    installMockBridge({
      biometric: () => {
        throw new Error("Authentication was canceled");
      },
    });

    await expect(Biometric.authenticate()).rejects.toBeInstanceOf(WefterBridgeError);
    await expect(Biometric.authenticate()).rejects.toMatchObject({
      code: "MOCK_ERROR",
      message: "Authentication was canceled",
    });
  });
});

describe("Biometric secrets", () => {
  /** A bridge that records calls and answers each with `results[method]`. */
  function recordCalls(results: Record<string, unknown>) {
    const calls: Array<[string, unknown]> = [];
    installMockBridge({
      biometric: (method, payload) => {
        calls.push([method, payload]);
        return results[method];
      },
    });
    return calls;
  }

  it("stores a secret, without leaking timeoutMs into the payload", async () => {
    const calls = recordCalls({ setSecret: { success: true } });

    const result = await Biometric.setSecret({ key: "session", value: "s3cret", title: "Turn on", timeoutMs: 5000 });

    expect(result).toEqual({ success: true });
    expect(calls).toEqual([["setSecret", { key: "session", value: "s3cret", title: "Turn on" }]]);
  });

  it("returns the stored secret, or null when there is none", async () => {
    const calls = recordCalls({ getSecret: { value: "s3cret" } });
    expect(await Biometric.getSecret({ key: "session", title: "Unlock" })).toEqual({ value: "s3cret" });
    expect(calls).toEqual([["getSecret", { key: "session", title: "Unlock" }]]);

    recordCalls({ getSecret: { value: null } });
    expect(await Biometric.getSecret({ key: "session" })).toEqual({ value: null });
  });

  it("checks and removes a secret by key", async () => {
    const calls = recordCalls({ hasSecret: { exists: true }, removeSecret: { success: true } });

    expect(await Biometric.hasSecret({ key: "session" })).toEqual({ exists: true });
    expect(await Biometric.removeSecret({ key: "session" })).toEqual({ success: true });
    expect(calls).toEqual([
      ["hasSecret", { key: "session" }],
      ["removeSecret", { key: "session" }],
    ]);
  });

  it("waits longer than the bridge's default timeout for the user", async () => {
    vi.useFakeTimers();
    try {
      installMockBridge({ biometric: () => new Promise(() => {}) });
      let settled = false;
      const pending = Biometric.getSecret({ key: "session" }).catch((error) => {
        settled = true;
        return error;
      });

      await vi.advanceTimersByTimeAsync(59_000);
      expect(settled).toBe(false);
      await vi.advanceTimersByTimeAsync(2_000);
      expect(await pending).toMatchObject({ code: "TIMEOUT" });
    } finally {
      vi.useRealTimers();
    }
  });

  it("forwards strongOnly in the availability check", async () => {
    const calls = recordCalls({ isAvailable: { available: true } });
    await Biometric.isAvailable({ strongOnly: true });
    expect(calls).toEqual([["isAvailable", { strongOnly: true }]]);
  });
});
