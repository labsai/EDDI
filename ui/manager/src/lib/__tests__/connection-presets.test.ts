import { describe, expect, it } from "vitest";
import { CONNECTION_PRESETS, applyPreset } from "../connection-presets";
import { emptyConnection, toStoredConnection } from "@eddi/app-kit/lib/api/connections";
import {
  MAX_THUMBPRINT_CHARS,
  isEntraTokenUrl,
  isThumbprint,
  validateConnection,
} from "@eddi/app-kit/lib/connection-validation";

const preset = (id: string) => {
  const found = CONNECTION_PRESETS.find((p) => p.id === id);
  if (!found) throw new Error(`preset ${id} missing`);
  return found;
};

describe("connection presets", () => {
  it("loads the JSON presets, each with a known auth type", () => {
    const ids = CONNECTION_PRESETS.map((p) => p.id);
    expect(ids).toContain("google-service-account");
    expect(ids).toContain("entra-app-certificate");
  });

  it("never carries a literal secret — every key is a vault reference", () => {
    for (const p of CONNECTION_PRESETS) {
      const key = p.connection.oauth?.privateKey;
      if (key) expect(key).toMatch(/^\$\{vault:[^}]+\}$/);
      expect(p.connection.oauth?.clientSecret ?? null).toBeNull();
    }
  });

  it("Google: a JWT bearer service account that validates as soon as it has a name", () => {
    const draft = applyPreset(preset("google-service-account"), {
      name: "google",
      description: "",
    });
    expect(draft.authType).toBe("OAUTH2_JWT_BEARER");
    expect(draft.binding).toBe("SERVICE");
    const stored = toStoredConnection(draft);
    // A blank client id is sent as null — the key file names the account.
    expect(stored.oauth?.clientId).toBeNull();
    expect(stored.oauth?.clientSecret).toBeNull();
    expect(stored.oauth?.authorizationUrl).toBeNull();
    expect(validateConnection(stored)).toEqual({});
  });

  it("Entra: private_key_jwt on client credentials, still asking for the client id", () => {
    const draft = applyPreset(preset("entra-app-certificate"), {
      name: "entra",
      description: "kept",
    });
    expect(draft.description).toBe("kept");
    expect(draft.authType).toBe("OAUTH2_CLIENT_CREDENTIALS");
    const stored = toStoredConnection(draft);
    expect(stored.oauth?.clientAuthMethod).toBe("private_key_jwt");
    expect(stored.oauth?.clientSecret).toBeNull();
    expect(stored.oauth?.privateKey).toBe("${vault:entra-app-private-key}");
    expect(validateConnection(stored)["oauth.clientId"]).toBe("clientIdRequired");
  });

  it("Entra: a new connection signs PS256 with an x5t#S256 header, as Entra's certificate-credentials page asks", () => {
    // Only new connections made from the template: the backend default, and so
    // every stored connection without the field, stays RS256.
    const stored = toStoredConnection(applyPreset(preset("entra-app-certificate"), { name: "e", description: "" }));
    expect(stored.oauth?.clientAssertionAlgorithm).toBe("PS256");
    expect(stored.oauth?.certificateThumbprintHeader).toBe("x5t#S256");
  });

  it("Google: the grant assertion is always RS256, so its template names no algorithm", () => {
    const stored = toStoredConnection(applyPreset(preset("google-service-account"), { name: "g", description: "" }));
    expect(stored.oauth?.clientAssertionAlgorithm ?? null).toBeNull();
  });
});

describe("signed-JWT conversion and validation", () => {
  it("a blank JWT bearer connection asks for its private key, not a client secret or id", () => {
    const errors = validateConnection(
      toStoredConnection({ ...emptyConnection("OAUTH2_JWT_BEARER"), name: "g" }),
    );
    expect(errors["oauth.privateKey"]).toBe("secretMustBeReference");
    expect(errors["oauth.clientSecret"]).toBeUndefined();
    expect(errors["oauth.clientId"]).toBeUndefined();
  });

  it("switching back to client_secret_basic drops the private key and thumbprint from what is sent", () => {
    const draft = applyPreset(preset("entra-app-certificate"), { name: "e", description: "" });
    const stored = toStoredConnection({
      ...draft,
      oauth: { ...draft.oauth, clientAuthMethod: "client_secret_basic", clientSecret: "${vault:s}" },
    });
    expect(stored.oauth?.privateKey).toBeNull();
    expect(stored.oauth?.certificateThumbprint).toBeNull();
    expect(stored.oauth?.clientSecret).toBe("${vault:s}");
  });

  it("checks the thumbprint length against its header", () => {
    const sha256Hex = "AB".repeat(32);
    const sha1Hex = "0123456789abcdef0123456789abcdef01234567";
    expect(isThumbprint(sha256Hex, "x5t#S256")).toBe(true);
    expect(isThumbprint(sha256Hex.match(/../g)!.join(":"), "x5t#S256")).toBe(true);
    expect(isThumbprint(sha1Hex, "x5t#S256")).toBe(false);
    expect(isThumbprint(sha1Hex, "x5t")).toBe(true);
    // 43 base64url characters are 32 bytes.
    expect(isThumbprint("q83vASNFZ4mrze8BI0VniavN7wEjRWeJq83vASNFZ4k", "x5t#S256")).toBe(true);
    expect(isThumbprint("not a thumbprint", "x5t#S256")).toBe(false);
  });

  it("reads a thumbprint exactly as the backend does", () => {
    const sha256B64 = "q83vASNFZ4mrze8BI0VniavN7wEjRWeJq83vASNFZ4k";
    // Trailing padding decodes the same, until the value passes the backend's
    // 128-character cap, which refuses it before parsing.
    expect(isThumbprint(sha256B64 + "=", "x5t#S256")).toBe(true);
    expect(
      isThumbprint(sha256B64 + "=".repeat(MAX_THUMBPRINT_CHARS - sha256B64.length), "x5t#S256"),
    ).toBe(true);
    expect(isThumbprint(sha256B64 + "=".repeat(86), "x5t#S256")).toBe(false);
    // Only colons and spaces are separators; a tab inside the value is not.
    const sha256Hex = "AB".repeat(32);
    expect(isThumbprint(`${sha256Hex.slice(0, 32)} ${sha256Hex.slice(32)}`, "x5t#S256")).toBe(true);
    expect(isThumbprint(`${sha256Hex.slice(0, 32)}\t${sha256Hex.slice(32)}`, "x5t#S256")).toBe(false);
    // Surrounding whitespace is trimmed, as Java's strip() does.
    expect(isThumbprint(`\t${sha256Hex}\n`, "x5t#S256")).toBe(true);
  });

  it("Entra needs the certificate thumbprint; a provider identified by kid does not", () => {
    const entra = applyPreset(preset("entra-app-certificate"), { name: "e", description: "" });
    const withId = {
      ...entra,
      oauth: { ...entra.oauth, clientId: "app-id", certificateThumbprint: "" },
    };
    expect(validateConnection(toStoredConnection(withId))["oauth.certificateThumbprint"]).toBe(
      "thumbprintRequiredEntra",
    );

    const kidProvider = {
      ...withId,
      oauth: { ...withId.oauth, tokenUrl: "https://idp.example.com/oauth2/token" },
    };
    expect(
      validateConnection(toStoredConnection(kidProvider))["oauth.certificateThumbprint"],
    ).toBeUndefined();

    const filled = {
      ...withId,
      oauth: { ...withId.oauth, certificateThumbprint: "AB".repeat(32) },
    };
    expect(
      validateConnection(toStoredConnection(filled))["oauth.certificateThumbprint"],
    ).toBeUndefined();
  });

  it("recognises Entra token hosts and nothing that only resembles one", () => {
    expect(isEntraTokenUrl("https://login.microsoftonline.com/tid/oauth2/v2.0/token")).toBe(true);
    expect(isEntraTokenUrl("https://LOGIN.microsoftonline.us/tid/oauth2/v2.0/token")).toBe(true);
    expect(isEntraTokenUrl("https://login.microsoftonline.com.evil.example/token")).toBe(false);
    expect(isEntraTokenUrl("not a url")).toBe(false);
    expect(isEntraTokenUrl(undefined)).toBe(false);
  });
});
