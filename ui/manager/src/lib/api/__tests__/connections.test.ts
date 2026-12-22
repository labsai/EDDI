import { describe, it, expect, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import {
  CONNECTIONS_DISABLED,
  CONNECTIONS_FORBIDDEN,
  ConnectionsError,
  authorizeConnection,
  deleteConnection,
  disconnectConnection,
  emptyConnection,
  getEnrichedConnectionDescriptors,
  isConnectionErrorCode,
  listMyConnections,
  parseConnectionResourceUri,
  toStoredConnection,
  type ConnectionConfiguration,
} from "@eddi/app-kit/lib/api/connections";
import { parseResourceUri } from "@eddi/app-kit/lib/api/agents";

describe("parseConnectionResourceUri", () => {
  it("parses an eddi:// resource URI", () => {
    expect(
      parseConnectionResourceUri(
        "eddi://ai.labs.connection/connectionstore/connections/conn1?version=3",
      ),
    ).toEqual({ id: "conn1", version: 3 });
  });

  it("parses a Location header path", () => {
    expect(
      parseConnectionResourceUri("/connectionstore/connections/new-42?version=2"),
    ).toEqual({ id: "new-42", version: 2 });
  });

  it("defaults a missing version to 1", () => {
    expect(
      parseConnectionResourceUri("/connectionstore/connections/conn9"),
    ).toEqual({ id: "conn9", version: 1 });
  });
});

describe("parseConnectionResourceUri is the shared parser", () => {
  it("is literally `parseResourceUri`, not a third copy of it", () => {
    // Three character-for-character copies existed. A URI-shape fix applied to
    // one and not the others resolves the wrong id — a save against the wrong
    // revision, with every copy's own tests still green.
    expect(parseConnectionResourceUri).toBe(parseResourceUri);
  });
});

describe("toStoredConnection — the document sent, built from the type", () => {
  const base: ConnectionConfiguration = {
    name: "x",
    authType: "STATIC",
    binding: "SERVICE",
    allowUnverifiedPrincipal: false,
    baseUrlAllowlist: ["https://api.example.com"],
  };

  it("drops an illegal token timeout a non-OAuth type cannot show, and keeps a legal one", () => {
    expect(toStoredConnection({ ...base, timeoutMs: 600000 }).timeoutMs).toBeNull();
    expect(toStoredConnection({ ...base, timeoutMs: 8000 }).timeoutMs).toBe(8000);
    expect(
      toStoredConnection({ ...base, authType: "OAUTH2_CLIENT_CREDENTIALS", timeoutMs: 600000 }).timeoutMs,
    ).toBe(600000);
  });

  it("keeps only the STATIC fields when the type is STATIC", () => {
    // The failure this prevents: switching BASIC → STATIC used to carry the
    // username and a `${vault:…}` passwordRef into a document whose flow reads
    // neither — a credential pointer the connection has no reason to hold.
    const stored = toStoredConnection({
      ...base,
      authType: "STATIC",
      staticAuth: {
        headerName: "Authorization",
        valueTemplate: "Bearer ${vault:k}",
        username: "left-over",
        passwordRef: "${vault:left-over}",
      },
    });
    expect(stored.staticAuth).toEqual({
      headerName: "Authorization",
      valueTemplate: "Bearer ${vault:k}",
    });
    expect(stored.oauth).toBeNull();
  });

  it("keeps only the BASIC fields when the type is BASIC", () => {
    const stored = toStoredConnection({
      ...base,
      authType: "BASIC",
      staticAuth: {
        headerName: "Authorization",
        username: "svc",
        passwordRef: "${vault:pw}",
        valueTemplate: "Bearer ${vault:left-over}",
      },
    });
    expect(stored.staticAuth).toEqual({
      headerName: "Authorization",
      username: "svc",
      passwordRef: "${vault:pw}",
    });
  });

  it("drops the authorization URL from a client-credentials connection", () => {
    // The field is not even rendered for this type, so an author cannot see or
    // clear what would otherwise be saved.
    const stored = toStoredConnection({
      ...base,
      authType: "OAUTH2_CLIENT_CREDENTIALS",
      oauth: {
        authorizationUrl: "https://auth.example.com/authorize",
        tokenUrl: "https://auth.example.com/token",
        clientId: "id",
        clientSecret: "${vault:s}",
      },
    });
    expect(stored.oauth?.authorizationUrl).toBeNull();
    expect(stored.oauth?.tokenUrl).toBe("https://auth.example.com/token");
    expect(stored.staticAuth).toBeNull();
  });

  it("sends the client assertion algorithm only when the client signs with a key", () => {
    const signing = {
      ...base,
      authType: "OAUTH2_CLIENT_CREDENTIALS" as const,
      oauth: {
        tokenUrl: "https://login.example.com/token",
        clientId: "id",
        clientAuthMethod: "private_key_jwt",
        privateKey: "${vault:k}",
      },
    };
    // Absent in the draft: the backend's default, written out.
    expect(toStoredConnection(signing).oauth?.clientAssertionAlgorithm).toBe("RS256");
    expect(
      toStoredConnection({ ...signing, oauth: { ...signing.oauth, clientAssertionAlgorithm: "PS256" } })
        .oauth?.clientAssertionAlgorithm,
    ).toBe("PS256");
    // A PS256 left behind by a switch to a client secret is dropped: the backend
    // refuses it on a connection that signs nothing.
    const switched = toStoredConnection({
      ...signing,
      oauth: {
        ...signing.oauth,
        clientAuthMethod: "client_secret_basic",
        clientSecret: "${vault:s}",
        clientAssertionAlgorithm: "PS256",
      },
    });
    expect(switched.oauth?.clientAssertionAlgorithm).toBeNull();
  });

  it("forces PKCE on for a user-login connection", () => {
    const stored = toStoredConnection({
      ...base,
      authType: "OAUTH2_AUTHORIZATION_CODE",
      oauth: { tokenUrl: "https://a.example.com/t", usePkce: false },
    });
    expect(stored.oauth?.usePkce).toBe(true);
  });

  it("derives the binding rather than trusting the draft", () => {
    const stored = toStoredConnection({
      ...base,
      authType: "OAUTH2_AUTHORIZATION_CODE",
      binding: "SERVICE",
      oauth: { tokenUrl: "https://a.example.com/t" },
    });
    expect(stored.binding).toBe("PER_USER");
  });

  it("clears the unverified-principal flag off a non-per-user connection", () => {
    // The backend refuses it there rather than ignoring it, and a flag whose
    // name promises to loosen an identity check reads as a live decision.
    const stored = toStoredConnection({
      ...base,
      authType: "STATIC",
      allowUnverifiedPrincipal: true,
      staticAuth: { headerName: "A", valueTemplate: "${vault:k}" },
    });
    expect(stored.allowUnverifiedPrincipal).toBe(false);
  });

  it("trims the name, so a trailing space typed into the wizard is not sent to be refused", () => {
    // The backend judges the name untrimmed and refuses whitespace; a stored
    // name never carries any, so this is a no-op on every loaded document.
    expect(toStoredConnection({ ...base, name: "  jira " }).name).toBe("jira");
    expect(toStoredConnection({ ...base, name: "jira" }).name).toBe("jira");
  });

  it("keeps a loaded CALLER_SUPPLIED binding and sends only the header name", () => {
    // The drift this pins: deriving the binding from the type alone rewrote
    // every caller-supplied document to SERVICE — and then sent an empty
    // valueTemplate the backend refuses on that binding.
    const stored = toStoredConnection({
      ...base,
      authType: "STATIC",
      binding: "CALLER_SUPPLIED",
      staticAuth: {
        headerName: "x-api-key",
        valueTemplate: null,
        username: null,
        passwordRef: null,
      },
    });
    expect(stored.binding).toBe("CALLER_SUPPLIED");
    expect(stored.staticAuth).toEqual({ headerName: "x-api-key" });
    expect(stored.staticAuth).not.toHaveProperty("valueTemplate");
    expect(stored.oauth).toBeNull();
  });

  it("drops a template the draft still holds once the binding is caller-supplied", () => {
    // The editor keeps the typed template so a mis-click is reversible; the
    // document must not carry it.
    const stored = toStoredConnection({
      ...base,
      authType: "STATIC",
      binding: "CALLER_SUPPLIED",
      staticAuth: { headerName: "x-api-key", valueTemplate: "Bearer ${vault:k}" },
    });
    expect(stored.staticAuth).toEqual({ headerName: "x-api-key" });
  });

  it("corrects CALLER_SUPPLIED to SERVICE on a type that cannot carry it", () => {
    const stored = toStoredConnection({
      ...base,
      authType: "BASIC",
      binding: "CALLER_SUPPLIED",
      staticAuth: { headerName: "A", username: "svc", passwordRef: "${vault:pw}" },
    });
    expect(stored.binding).toBe("SERVICE");
  });
});

describe("emptyConnection", () => {
  it("derives PER_USER for the user-login flow and SERVICE for the rest", () => {
    expect(emptyConnection("OAUTH2_AUTHORIZATION_CODE").binding).toBe("PER_USER");
    expect(emptyConnection("OAUTH2_CLIENT_CREDENTIALS").binding).toBe("SERVICE");
    expect(emptyConnection("STATIC").binding).toBe("SERVICE");
    expect(emptyConnection("BASIC").binding).toBe("SERVICE");
  });

  it("builds a caller-supplied STATIC connection with a header name and no value slot", () => {
    const conn = emptyConnection("STATIC", "CALLER_SUPPLIED");
    expect(conn.binding).toBe("CALLER_SUPPLIED");
    expect(conn.staticAuth).toEqual({ headerName: "Authorization" });
    // And refuses the pairing on a type that cannot carry it.
    expect(emptyConnection("BASIC", "CALLER_SUPPLIED").binding).toBe("SERVICE");
  });

  it("carries only the auth block its type uses", () => {
    const staticConn = emptyConnection("STATIC");
    expect(staticConn.staticAuth).not.toBeNull();
    expect(staticConn.oauth).toBeNull();

    const oauthConn = emptyConnection("OAUTH2_CLIENT_CREDENTIALS");
    expect(oauthConn.oauth).not.toBeNull();
    expect(oauthConn.staticAuth).toBeNull();
  });

  it("keeps PKCE on for the user-login flow — it is not switchable", () => {
    expect(emptyConnection("OAUTH2_AUTHORIZATION_CODE").oauth?.usePkce).toBe(true);
  });

  it("leaves an authorization URL slot only where the flow has one", () => {
    expect(emptyConnection("OAUTH2_AUTHORIZATION_CODE").oauth?.authorizationUrl).toBe("");
    expect(emptyConnection("OAUTH2_CLIENT_CREDENTIALS").oauth?.authorizationUrl).toBeNull();
  });

  it("never sets a tenant — the backend refuses anything but the default", () => {
    expect(emptyConnection("STATIC").tenantId).toBeUndefined();
  });
});

describe("isConnectionErrorCode", () => {
  it("recognises the closed set the callback can return", () => {
    expect(isConnectionErrorCode("invalid_state")).toBe(true);
    expect(isConnectionErrorCode("authorization_declined")).toBe(true);
    expect(isConnectionErrorCode("missing_code")).toBe(true);
    expect(isConnectionErrorCode("connection_removed")).toBe(true);
    expect(isConnectionErrorCode("exchange_failed")).toBe(true);
  });

  it("rejects anything else, including a null parameter", () => {
    expect(isConnectionErrorCode("server_error")).toBe(false);
    expect(isConnectionErrorCode(null)).toBe(false);
  });
});

describe("getEnrichedConnectionDescriptors", () => {
  it("enriches each descriptor from its config", async () => {
    const rows = await getEnrichedConnectionDescriptors();
    const jira = rows.find((r) => r.connectionName === "jira");
    expect(jira).toBeDefined();
    expect(jira?.authType).toBe("OAUTH2_AUTHORIZATION_CODE");
    expect(jira?.binding).toBe("PER_USER");
    expect(jira?.origins).toEqual(["https://api.atlassian.com"]);
    expect(jira?.unreadable).toBe(false);
  });

  it("keeps a row whose config cannot be read, and marks it", async () => {
    // A connection an admin cannot see is one they cannot delete either, so it
    // degrades to a flagged row instead of vanishing from the list.
    server.use(
      http.get("*/connectionstore/connections/:id", ({ request }) => {
        // `/descriptors` is not an id. `server.use` PREPENDS, so without this
        // the override answers the descriptor listing too and the failure looks
        // like the enrichment breaking rather than the listing never happening.
        if (new URL(request.url).pathname.endsWith("/descriptors")) return;
        return HttpResponse.json({ error: "boom" }, { status: 500 });
      }),
    );
    const rows = await getEnrichedConnectionDescriptors();
    expect(rows.length).toBeGreaterThan(0);
    expect(rows.every((r) => r.unreadable)).toBe(true);
    expect(rows[0]!.authType).toBe("unknown");
  });

  it("keeps only the latest version of a duplicated id", async () => {
    server.use(
      http.get("*/connectionstore/connections/descriptors", () =>
        HttpResponse.json([
          {
            resource:
              "eddi://ai.labs.connection/connectionstore/connections/conn1?version=1",
            name: "jira",
            description: "old",
            createdOn: 1,
            lastModifiedOn: 1,
          },
          {
            resource:
              "eddi://ai.labs.connection/connectionstore/connections/conn1?version=4",
            name: "jira",
            description: "new",
            createdOn: 1,
            lastModifiedOn: 2,
          },
        ]),
      ),
    );
    const rows = await getEnrichedConnectionDescriptors();
    expect(rows).toHaveLength(1);
    expect(rows[0]!.version).toBe(4);
  });
});

describe("the per-user routes translate their refusals into codes", () => {
  it("turns a 404 on /connections/mine into 'linking is disabled'", async () => {
    // The backend answers a disabled feature with 404 (its 503 body was dropped
    // by the exception mapper), and a bare 404 would render as "not found" on a
    // page that is very much found.
    server.use(
      http.get("*/connections/mine", () => new HttpResponse(null, { status: 404 })),
    );
    await expect(listMyConnections()).rejects.toMatchObject({
      code: CONNECTIONS_DISABLED,
      status: 404,
    });
  });

  it("passes a 503 through as an outage — never as the feature being off", async () => {
    // These routes do not answer 503 on purpose (the backend switched to 404
    // precisely because a 503 body never arrived). One that does arrive is a
    // proxy or a store that is down, and calling that "switched off" rendered
    // a definitive statement about the deployment over a transient failure.
    server.use(
      http.get(
        "*/connections/mine",
        () => new HttpResponse("upstream unavailable", { status: 503 }),
      ),
    );
    await expect(listMyConnections()).rejects.toMatchObject({
      code: undefined,
      status: 503,
      message: "upstream unavailable",
    });
  });

  it("turns a 403 into 'no verified identity'", async () => {
    server.use(
      http.get("*/connections/mine", () => new HttpResponse(null, { status: 403 })),
    );
    await expect(listMyConnections()).rejects.toMatchObject({
      code: CONNECTIONS_FORBIDDEN,
      status: 403,
    });
  });

  it("passes any other failure through with the backend's own message", async () => {
    server.use(
      http.get(
        "*/connections/mine",
        () => new HttpResponse("The grant store is unreachable", { status: 500 }),
      ),
    );
    await expect(listMyConnections()).rejects.toMatchObject({
      code: undefined,
      status: 500,
      message: "The grant store is unreachable",
    });
  });

  it("raises a ConnectionsError, so a caller can branch on the code", async () => {
    server.use(
      http.get("*/connections/mine", () => new HttpResponse(null, { status: 404 })),
    );
    await expect(listMyConnections()).rejects.toBeInstanceOf(ConnectionsError);
  });
});

describe("authorizeConnection", () => {
  it("passes returnTo through and returns the provider URL", async () => {
    let seen: string | null = null;
    server.use(
      http.post("*/connections/:name/authorize", ({ request }) => {
        seen = new URL(request.url).searchParams.get("returnTo");
        return HttpResponse.json({ authorizationUrl: "https://provider.example/auth" });
      }),
    );
    const result = await authorizeConnection("jira", "/manage/linked-accounts");
    expect(seen).toBe("/manage/linked-accounts");
    expect(result.authorizationUrl).toBe("https://provider.example/auth");
  });

  it("does not claim the feature is off when the connection is missing", async () => {
    // Both facts arrive as a 404 on this route. Reporting a deleted connection
    // as "linking is switched off" sends the operator to check a setting that
    // is already correct.
    server.use(
      http.post(
        "*/connections/:name/authorize",
        () => new HttpResponse("No connection named 'jira'.", { status: 404 }),
      ),
    );
    await expect(authorizeConnection("jira", "/x")).rejects.toMatchObject({
      code: undefined,
      status: 404,
      message: "No connection named 'jira'.",
    });
  });

  it("passes a 503 through with its status, so the caller can offer a retry", async () => {
    server.use(
      http.post(
        "*/connections/:name/authorize",
        () => new HttpResponse(null, { status: 503 }),
      ),
    );
    await expect(authorizeConnection("jira", "/x")).rejects.toMatchObject({
      code: undefined,
      status: 503,
    });
  });

  it("never sends the authorize request with credentials omitted — the nonce cookie depends on it", async () => {
    // The response carries a `Set-Cookie` nonce binding the flow to this
    // browser, and the callback refuses without it. `fetch` stores that cookie
    // under the default "same-origin" mode (or "include"); a `credentials:
    // "omit"` added to the shared client for any other reason would drop it
    // silently, and every link attempt would then fail at the callback with
    // `invalid_state` and nothing explaining why. Pinned here rather than in
    // the client's own tests because this is the one call that cares.
    const fetchSpy = vi.spyOn(globalThis, "fetch");
    server.use(
      http.post("*/connections/:name/authorize", () =>
        HttpResponse.json({ authorizationUrl: "https://provider.example/auth" }),
      ),
    );
    try {
      await authorizeConnection("jira", "/manage/connections");
      const call = fetchSpy.mock.calls.find(([input]) =>
        String(input).includes("/connections/jira/authorize"),
      );
      expect(call).toBeDefined();
      const init = call![1] as RequestInit | undefined;
      expect(init?.credentials ?? "same-origin").not.toBe("omit");
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it("encodes a connection name that needs it", async () => {
    let path: string | null = null;
    server.use(
      http.post("*/connections/:name/authorize", ({ request }) => {
        path = new URL(request.url).pathname;
        return HttpResponse.json({ authorizationUrl: "https://provider.example/auth" });
      }),
    );
    await authorizeConnection("acme prod", "/manage/connections");
    expect(path).toBe("/connections/acme%20prod/authorize");
  });
});

describe("disconnectConnection", () => {
  it("resolves on the backend's 204", async () => {
    await expect(disconnectConnection("jira")).resolves.toBeUndefined();
  });

  it("resolves even when the connection itself is gone", async () => {
    // Unlinking must never be harder than linking was: the case that matters
    // most is the one where an admin has already deleted the connection.
    server.use(
      http.delete(
        "*/connections/:name/grant",
        () => new HttpResponse(null, { status: 204 }),
      ),
    );
    await expect(disconnectConnection("deleted-long-ago")).resolves.toBeUndefined();
  });
});

describe("deleteConnection — soft by default (review 2026-10-02 #7)", () => {
  function captureDelete() {
    const urls: URL[] = [];
    server.use(
      http.delete("*/connectionstore/connections/:id", ({ request }) => {
        urls.push(new URL(request.url));
        return new HttpResponse(null, { status: 204 });
      }),
    );
    return urls;
  }

  it("sends permanent=false unless a hard delete is asked for", async () => {
    const urls = captureDelete();
    await deleteConnection("c1", 3);
    expect(urls[0]!.searchParams.get("permanent")).toBe("false");
    expect(urls[0]!.searchParams.get("version")).toBe("3");
  });

  it("sends permanent=true when asked", async () => {
    const urls = captureDelete();
    await deleteConnection("c1", 3, true);
    expect(urls[0]!.searchParams.get("permanent")).toBe("true");
  });
});

describe("SMIME_SIGNING documents", () => {
  it("an empty one carries only the signing block, and a stored one drops every other block", async () => {
    const { emptyConnection, toStoredConnection } = await import("@eddi/app-kit/lib/api/connections");
    const empty = emptyConnection("SMIME_SIGNING");
    expect(empty.binding).toBe("SERVICE");
    expect(empty.smimeSigning).toEqual({ certificate: "", password: null });
    expect(empty.staticAuth).toBeNull();

    const stored = toStoredConnection({
      ...empty,
      name: " cert ",
      staticAuth: { headerName: "Authorization", valueTemplate: "Bearer ${vault:k}" },
      oauth: { tokenUrl: "https://login.example.com/token" },
      smimeSigning: { certificate: "${vault:c}", password: "  " },
    });
    expect(stored.name).toBe("cert");
    expect(stored.staticAuth).toBeNull();
    expect(stored.oauth).toBeNull();
    expect(stored.smimeSigning).toEqual({ certificate: "${vault:c}", password: null });
  });

  it("another type stores no signing block", async () => {
    const { emptyConnection, toStoredConnection } = await import("@eddi/app-kit/lib/api/connections");
    const stored = toStoredConnection({ ...emptyConnection("STATIC"), smimeSigning: { certificate: "${vault:c}" } });
    expect(stored.smimeSigning).toBeNull();
  });
});
