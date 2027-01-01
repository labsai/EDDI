import { api, isApiError } from "../api-client";
import { bindingFor, TIMEOUT_MS_MAX, TIMEOUT_MS_MIN } from "../connection-validation";
import { parseResourceUri, type AgentDescriptor } from "./agents";
import { seg, nameSeg } from "./path-segment";

/**
 * Connections — how EDDI authenticates to an external system.
 *
 * **Two route groups with different audiences, deliberately not folded together.**
 *
 * - `/connectionstore/connections` is `eddi-admin` only and manages
 *   *configuration*: versioned CRUD, exactly like every other config store.
 * - `/connections` is any authenticated user and manages *their own
 *   credentials*: start a link, list what they have linked, unlink.
 *
 * The split is the backend's, and it is load-bearing. Folding them together
 * would mean either admins-only account linking — which defeats the point of a
 * per-user connection — or an admin-scoped path any user can reach.
 *
 * ## What is deliberately absent
 *
 * There is no endpoint that returns a resolved credential and none that returns
 * a grant. A connection document carries only *references*, so reading one is
 * safe; a grant carries tokens, so it has no read surface at all. `/connections/mine`
 * returns a hand-enumerated view — name, status, expiry, scopes — never token
 * material. Nothing here should ever be extended to ask for more.
 *
 * ## Same-origin is a requirement, not a default
 *
 * `authorize` is answered with a `Set-Cookie` nonce that binds the flow to this
 * browser, and the provider's callback must arrive carrying it. That works
 * because the Manager is served from the backend's own origin (and, in dev,
 * through the Vite proxy, which is the same thing as far as the browser is
 * concerned).
 *
 * A cross-origin deployment cannot be made to work from this side alone. It
 * would need `credentials: "include"` here **and** CORS configured to allow
 * credentials **and** the backend's cookie relaxed from `SameSite=Lax` to
 * `SameSite=None; Secure` — browsers reject a `Lax` cookie set from a
 * cross-site XHR response. Without all three, every callback fails with
 * `invalid_state` and nothing explains why. Adding `credentials: "include"`
 * alone would look like a fix and change nothing.
 */

// ─── Types ──────────────────────────────────────────────────────

export const AUTH_TYPES = [
  "STATIC",
  "BASIC",
  "OAUTH2_CLIENT_CREDENTIALS",
  "OAUTH2_JWT_BEARER",
  "OAUTH2_AUTHORIZATION_CODE",
  // An S/MIME signing certificate for an email integration's outgoing mail. Not
  // an HTTP credential: only the email transport resolves it.
  "SMIME_SIGNING",
] as const;
export type AuthType = (typeof AUTH_TYPES)[number];

/**
 * Whose credential a connection resolves.
 *
 * - `SERVICE` — one grant, shared by everyone.
 * - `PER_USER` — the calling user's own grant, stored after an OAuth consent.
 * - `CALLER_SUPPLIED` — the calling user's own credential, handed to EDDI on
 *   the request itself (`X-EDDI-Connection-Credential: <name> <value>`) and
 *   never stored.
 * - `MAILBOX` — one grant per dedicated mailbox, linked by an administrator
 *   signing in as that mailbox and used only by the email channel's IMAP/SMTP
 *   login (Google Workspace).
 *
 * The backend couples this to `authType`, which leaves exactly one legal value
 * for every type but `STATIC` (`SERVICE` or `CALLER_SUPPLIED`) and
 * `OAUTH2_AUTHORIZATION_CODE` (`PER_USER` or `MAILBOX`). See `legalBindings`
 * in `connection-validation.ts`.
 */
export const BINDINGS = ["SERVICE", "PER_USER", "CALLER_SUPPLIED", "MAILBOX"] as const;
export type Binding = (typeof BINDINGS)[number];

export const CLIENT_AUTH_METHODS = [
  "client_secret_basic",
  "client_secret_post",
  "private_key_jwt",
] as const;

/** The JOSE header a `private_key_jwt` client's certificate thumbprint travels in. */
export const THUMBPRINT_HEADERS = ["x5t#S256", "x5t"] as const;

/**
 * The JWS `alg` a `private_key_jwt` client assertion is signed with: RS256
 * (PKCS#1 v1.5, the default) or PS256 (RSASSA-PSS, which Microsoft Entra's
 * certificate-credentials page names). Both need an RSA key.
 */
export const CLIENT_ASSERTION_ALGORITHMS = ["RS256", "PS256"] as const;

export interface StaticAuth {
  /**
   * `Authorization`, `X-Api-Key`, … Non-secret by nature. The one field a
   * `CALLER_SUPPLIED` connection carries: it owns the header name whoever
   * supplies its value.
   */
  headerName: string;
  /**
   * e.g. `Bearer ${vault:jira-token}`. STATIC only — and refused outright on a
   * `CALLER_SUPPLIED` binding, where a stored value would race the caller's.
   */
  valueTemplate?: string | null;
  /** BASIC only. An identifier, not a secret. */
  username?: string | null;
  /** BASIC only. Must be a `${vault:…}` reference. */
  passwordRef?: string | null;
}

export interface OAuthConfig {
  /** Null for `OAUTH2_CLIENT_CREDENTIALS`. */
  authorizationUrl?: string | null;
  tokenUrl?: string | null;
  clientId?: string | null;
  /** Must be a `${vault:…}` reference — never a literal. */
  clientSecret?: string | null;
  scopes?: string[] | null;
  /** Non-secret protocol parameters only (`prompt`, `audience`, …). */
  extraAuthParams?: Record<string, string> | null;
  /**
   * Required true for `OAUTH2_AUTHORIZATION_CODE` — the callback is a public
   * path, and without PKCE it is an authorization-code interception vector.
   * Round-tripped so a config survives a save, never offered as a switch.
   */
  usePkce?: boolean;
  clientAuthMethod?: string | null;
  discoveryUrl?: string | null;
  /**
   * `OAUTH2_JWT_BEARER`, and `private_key_jwt` client authentication. A
   * `${vault:…}` reference whose secret is a PKCS#8 PEM or a whole Google
   * service-account JSON key file — never a literal.
   */
  privateKey?: string | null;
  /** Optional `kid` header. Not a secret. */
  privateKeyId?: string | null;
  /** `OAUTH2_JWT_BEARER` only: the assertion's `aud`; defaults to the token URL. */
  audience?: string | null;
  /** `private_key_jwt` only: the certificate thumbprint, hex or base64url. */
  certificateThumbprint?: string | null;
  /** `x5t#S256` (default) or `x5t`. */
  certificateThumbprintHeader?: string | null;
  /** `private_key_jwt` only: `RS256` (default) or `PS256`. */
  clientAssertionAlgorithm?: string | null;
  /**
   * `MAILBOX` only, and required there: how a linked mailbox's provider account
   * is proven to be the mailbox address (`google-gmail-profile`).
   */
  accountCheck?: string | null;
}

/**
 * The `SMIME_SIGNING` block: the certificate and key an email integration
 * signs its mail with. Both are `${vault:…}` references — the certificate to a
 * base64 PKCS#12 keystore or to PEM text with the key and chain.
 */
export interface SmimeSigningConfig {
  certificate?: string | null;
  password?: string | null;
}

export interface ConnectionConfiguration {
  /** Referenced as `${connection:name}`. Immutable after create. */
  name: string;
  description?: string | null;
  authType: AuthType;
  binding: Binding;
  allowUnverifiedPrincipal: boolean;
  staticAuth?: StaticAuth | null;
  oauth?: OAuthConfig | null;
  /** `SMIME_SIGNING` only. */
  smimeSigning?: SmimeSigningConfig | null;
  /** Origins the credential may be sent to. Required, bare origins only. */
  baseUrlAllowlist: string[];
  timeoutMs?: number | null;
  /**
   * Present only when the backend sent one.
   *
   * Never written from here: the store refuses any tenant but `default` at the
   * write boundary, because the per-user endpoints are still scoped to it — a
   * grant filed under another tenant could be neither listed nor revoked. The
   * field is round-tripped so a document read back is not silently altered, and
   * the form does not surface it.
   */
  tenantId?: string;
}

export type ConnectionDescriptor = AgentDescriptor;

/** A grant's lifecycle state, as `/connections/mine` reports it. */
export const GRANT_STATUSES = [
  "ACTIVE",
  "EXPIRED",
  "REVOKED",
  "REFRESH_FAILED",
] as const;
export type GrantStatus = (typeof GRANT_STATUSES)[number];

/**
 * One linked account. Never carries token material — the backend enumerates
 * these fields by hand rather than serializing the grant entity.
 */
export interface LinkedAccount {
  connection: string;
  status: GrantStatus;
  /** ISO instant, or null when the provider issued no expiry. */
  expiresAt: string | null;
  scopes: string[] | null;
  connectedAt: string | null;
}

/**
 * The closed set of outcomes the callback can redirect back with.
 *
 * That is all there is. The provider's own `error_description` is not
 * forwarded — it is not even bound on the callback, precisely so that no later
 * change can start echoing attacker-influenceable text into a browser. There is
 * therefore no provider-supplied detail to fall back on and no "show technical
 * details" affordance to build: the Manager owns every word the user reads
 * here, and the operator-facing detail is in the server log.
 *
 * `invalid_state` is deliberately overloaded — unknown, expired, already-used
 * and failed-browser-binding are answered identically, because telling them
 * apart is a state-guessing oracle. One honest message has to cover all four.
 */
export const CONNECTION_ERROR_CODES = [
  "invalid_state",
  "authorization_declined",
  "missing_code",
  "connection_removed",
  "exchange_failed",
  // Mailbox links only (an administrator linking a dedicated mailbox).
  "mailbox_account_mismatch",
  "mailbox_account_unverified",
  "mailbox_is_own",
] as const;
export type ConnectionErrorCode = (typeof CONNECTION_ERROR_CODES)[number];

export function isConnectionErrorCode(
  value: string | null,
): value is ConnectionErrorCode {
  return (
    value !== null &&
    (CONNECTION_ERROR_CODES as readonly string[]).includes(value)
  );
}

// ─── Errors ─────────────────────────────────────────────────────

/**
 * Account linking is switched off on this deployment.
 *
 * A stable code rather than a sentence, for the reason `secrets.ts` gives: this
 * layer has no React context and cannot call `t()`, so it raises a code and the
 * UI translates it. Throwing English from here is how the vault came to fail in
 * English in all eleven locales.
 */
export const CONNECTIONS_DISABLED = "CONNECTIONS_DISABLED";

/** No verified identity — authorization is off, or the caller is anonymous. */
export const CONNECTIONS_FORBIDDEN = "CONNECTIONS_FORBIDDEN";

/** An error carrying a translatable code alongside its fallback message. */
export class ConnectionsError extends Error {
  constructor(
    message: string,
    readonly code?: string,
    readonly status?: number,
  ) {
    super(message);
    this.name = "ConnectionsError";
  }
}

/**
 * Re-throw a per-user route failure with a code the UI can translate.
 *
 * The 404 is the one worth converting. `requireEnabled()` answers a disabled
 * feature with 404 (not 503 — a 503 body is dropped by the backend's exception
 * mapper, so the sentence naming the setting never arrived), and a bare 404
 * would otherwise render as "not found" on a page that is very much found. The
 * same code covers a backend too old to have these routes at all, which is the
 * same fact from the user's side.
 *
 * A 503 is deliberately NOT converted. These routes never answer one; a 503
 * here is a proxy or a store that is down — an outage, which passes through
 * with its status so the panel can offer Retry. Mapping it to "linking is
 * switched off" rendered a definitive statement about the deployment's
 * configuration over what was a transient failure, with no way to retry.
 */
function asConnectionsError(
  error: unknown,
  action: string,
  { notFoundMeansDisabled = true }: { notFoundMeansDisabled?: boolean } = {},
): never {
  if (isApiError(error)) {
    if (error.status === 404 && notFoundMeansDisabled) {
      throw new ConnectionsError(
        "Account linking is not enabled on this deployment.",
        CONNECTIONS_DISABLED,
        error.status,
      );
    }
    if (error.status === 403 || error.status === 401) {
      throw new ConnectionsError(
        "Linking an account requires a signed-in user.",
        CONNECTIONS_FORBIDDEN,
        error.status,
      );
    }
    throw new ConnectionsError(error.message, undefined, error.status);
  }
  throw new ConnectionsError(
    error instanceof Error ? error.message : `Failed to ${action}`,
  );
}

// ─── Admin CRUD (eddi-admin) ────────────────────────────────────

const STORE = "/connectionstore/connections";

export function getConnectionDescriptors(
  limit = 20,
  index = 0,
  filter = "",
): Promise<ConnectionDescriptor[]> {
  const params = new URLSearchParams({
    limit: String(limit),
    index: String(index),
  });
  if (filter) params.set("filter", filter);
  return api.get<ConnectionDescriptor[]>(
    `${STORE}/descriptors?${params.toString()}`,
  );
}

/** The connection's current (newest) version — `GET /connectionstore/connections/{id}/currentversion`. */
export function getConnectionCurrentVersion(id: string): Promise<number> {
  return api.get<number>(`${STORE}/${seg(id)}/currentversion`);
}

export function getConnection(
  id: string,
  version?: number,
): Promise<ConnectionConfiguration> {
  const suffix = version !== undefined ? `?version=${version}` : "";
  return api.get<ConnectionConfiguration>(`${STORE}/${seg(id)}${suffix}`);
}

export function createConnection(
  config: ConnectionConfiguration,
): Promise<{ location: string }> {
  return api.post<{ location: string }>(STORE, config);
}

export function updateConnection(
  id: string,
  version: number,
  config: ConnectionConfiguration,
): Promise<{ location: string }> {
  return api.put(`${STORE}/${seg(id)}?version=${version}`, config);
}

/**
 * Delete a connection. SOFT by default, matching the backend default — a hard
 * delete is only sent when the user explicitly chose "Delete permanently".
 */
export function deleteConnection(
  id: string,
  version: number,
  permanent = false,
): Promise<void> {
  const params = new URLSearchParams({
    version: String(version),
    permanent: String(permanent),
  });
  return api.delete(`${STORE}/${seg(id)}?${params}`);
}

export function duplicateConnection(
  id: string,
  version: number,
): Promise<{ location: string }> {
  return api.post<{ location: string }>(`${STORE}/${seg(id)}?version=${version}`);
}

// ─── Per-user grants (any signed-in user) ───────────────────────

/**
 * Start an authorization-code flow for the calling user.
 *
 * The response carries the provider URL *and* a `Set-Cookie` nonce binding the
 * flow to this browser. The caller must then perform a **top-level navigation**
 * — not a popup, not an iframe: the cookie is `SameSite=Lax`, which admits a
 * top-level GET return and nothing else.
 *
 * @param returnTo where to send the browser afterwards. Same-origin only, and
 *   validated server-side; anything it refuses falls back to the deployment's
 *   default page (`/manage/connections`) rather than failing.
 */
export async function authorizeConnection(
  name: string,
  returnTo: string,
): Promise<{ authorizationUrl: string }> {
  try {
    return await api.post<{ authorizationUrl: string }>(
      `/connections/${nameSeg(name)}/authorize?returnTo=${encodeURIComponent(returnTo)}`,
    );
  } catch (error) {
    // A 404 here is ambiguous in a way it is not on `/connections/mine`: the
    // backend's `requireConnection` throws NotFoundException for "no connection
    // named X" from the same route that answers 404 when the feature is off.
    // Claiming "linking is switched off" for a connection an admin just deleted
    // sends the operator to check a setting that is already correct, so the
    // backend's own message is passed through instead.
    return asConnectionsError(error, "start linking", {
      notFoundMeansDisabled: false,
    });
  }
}

/** The calling user's linked accounts. Never includes tokens. */
export async function listMyConnections(): Promise<LinkedAccount[]> {
  try {
    return await api.get<LinkedAccount[]>("/connections/mine");
  } catch (error) {
    return asConnectionsError(error, "list linked accounts");
  }
}

/**
 * Unlink the calling user's own account.
 *
 * Resolves by name and does **not** require the connection to still exist. That
 * is the case that matters most: an admin deletes a connection while automatic
 * cleanup is failing, and the user must not be left holding a live refresh
 * token with no way to revoke it. Unlinking is never harder than linking was.
 *
 * Answers 204 whether or not a grant existed, so a successful call is not
 * evidence that one did.
 */
export async function disconnectConnection(name: string): Promise<void> {
  try {
    await api.delete<void>(
      `/connections/${nameSeg(name)}/grant`,
    );
  } catch (error) {
    return asConnectionsError(error, "unlink account");
  }
}

// ─── Dedicated-mailbox grants (eddi-admin) ──────────────────────

/**
 * One dedicated mailbox linked to a `MAILBOX` connection. Never carries token
 * material: the backend enumerates these fields by hand.
 */
export interface MailboxGrant {
  address: string;
  status: GrantStatus;
  /** False once the grant was rejected or revoked: the mailbox must be linked again. */
  usable: boolean;
  expiresAt: string | null;
  lastRefreshAt: string | null;
  scopes: string[] | null;
  connectedAt: string | null;
}

/** The mailboxes linked to one `MAILBOX` connection. `eddi-admin` only. */
export async function listMailboxGrants(name: string): Promise<MailboxGrant[]> {
  try {
    return await api.get<MailboxGrant[]>(`/connections/${nameSeg(name)}/mailbox-grants`);
  } catch (error) {
    return asConnectionsError(error, "list linked mailboxes");
  }
}

/**
 * Start linking a dedicated mailbox. As {@link authorizeConnection}, the caller
 * must then navigate the whole window to the returned URL, and sign in **as
 * the mailbox**: the callback stores the grant only when the provider account
 * is the address, and never for the administrator's own address.
 */
export async function authorizeMailbox(
  name: string,
  address: string,
  returnTo: string,
): Promise<{ authorizationUrl: string }> {
  try {
    return await api.post<{ authorizationUrl: string }>(
      `/connections/${nameSeg(name)}/mailbox-grants/authorize?returnTo=${encodeURIComponent(returnTo)}`,
      { address },
    );
  } catch (error) {
    return asConnectionsError(error, "start linking the mailbox", {
      notFoundMeansDisabled: false,
    });
  }
}

/** Unlink a dedicated mailbox. 204 whether or not a grant existed. */
export async function unlinkMailbox(name: string, address: string): Promise<void> {
  try {
    await api.post<void>(`/connections/${nameSeg(name)}/mailbox-grants/unlink`, { address });
  } catch (error) {
    return asConnectionsError(error, "unlink the mailbox");
  }
}

// ─── Helpers ────────────────────────────────────────────────────

/**
 * Re-exported under a connection-specific name so call sites read naturally.
 *
 * The parser itself is `parseResourceUri` from `agents.ts` — the shape is
 * store-agnostic (strip `eddi://`, take the last path segment, read `version`),
 * and this module previously carried a third character-for-character copy of
 * it. A URI-shape fix applied to one copy and not the others resolves the wrong
 * id or silently falls back to version 1, which is a save against the wrong
 * revision with a green test suite.
 */
export { parseResourceUri as parseConnectionResourceUri } from "./agents";

/** A descriptor enriched with the config-level facts the list renders. */
export type EnrichedConnectionDescriptor = ConnectionDescriptor & {
  id: string;
  version: number;
  /** The `name` a `${connection:…}` reference points at — not the descriptor's. */
  connectionName: string;
  authType: AuthType | "unknown";
  binding: Binding | "unknown";
  origins: string[];
  /** Null when the config could not be read; the card says so rather than lying. */
  unreadable: boolean;
  /**
   * The document this row was enriched from.
   *
   * Carried so the hook can seed the detail page's cache with it: the list
   * already paid for the GET, and throwing the body away means clicking a row
   * re-downloads what was in memory a moment ago. Absent when the read failed.
   */
  config?: ConnectionConfiguration;
};

/**
 * Fetch descriptors and enrich them from the full configs.
 *
 * Same shape as `getEnrichedChannelDescriptors`: deduplicate by id keeping the
 * latest version, then batch-fetch. A config that fails to read degrades to an
 * `unreadable` row rather than dropping out of the list — a connection the
 * admin cannot see is one they cannot delete either.
 */
export async function getEnrichedConnectionDescriptors(
  limit = 20,
  index = 0,
  filter = "",
): Promise<EnrichedConnectionDescriptor[]> {
  const descriptors = await getConnectionDescriptors(limit, index, filter);

  const grouped = new Map<
    string,
    ConnectionDescriptor & { id: string; version: number }
  >();
  for (const d of descriptors) {
    const { id, version } = parseResourceUri(d.resource);
    const existing = grouped.get(id);
    if (!existing || version > existing.version) {
      grouped.set(id, { ...d, id, version });
    }
  }

  return Promise.all(
    Array.from(grouped.values())
      .sort((a, b) => b.lastModifiedOn - a.lastModifiedOn)
      .map(async (d) => {
        try {
          const config = await getConnection(d.id, d.version);
          return {
            ...d,
            name: config.name || d.name,
            connectionName: config.name,
            authType: config.authType,
            binding: config.binding,
            origins: config.baseUrlAllowlist ?? [],
            unreadable: false,
            config,
          };
        } catch {
          return {
            ...d,
            connectionName: d.name,
            authType: "unknown" as const,
            binding: "unknown" as const,
            origins: [],
            unreadable: true,
          };
        }
      }),
  );
}

function isLegalTimeout(timeout: number | null | undefined): boolean {
  return (
    timeout === null ||
    timeout === undefined ||
    (Number.isInteger(timeout) && timeout >= TIMEOUT_MS_MIN && timeout <= TIMEOUT_MS_MAX)
  );
}

/**
 * The document to store, built from the auth type rather than from the draft.
 *
 * An editor keeps both auth blocks in its draft so a mis-clicked type switch is
 * reversible. Only the fields the chosen type actually uses may be *stored*,
 * and "the right block" is not enough granularity: `staticAuth` is used by both
 * STATIC and BASIC, so switching BASIC → STATIC and saving kept `username` and
 * a `${vault:…}` `passwordRef` on a connection whose flow reads neither.
 *
 * That is not cosmetic. It persists a pointer to a credential the connection
 * has no reason to hold, shows it in the raw panel, and re-arms it if the type
 * is ever switched back — a value the author never re-confirmed. The same
 * applies to `oauth.authorizationUrl` on a client-credentials connection, where
 * the field is not even rendered.
 *
 * Enumerating per type also means a field added to one flow cannot leak into
 * another by omission: anything not listed here is not sent.
 */
export function toStoredConnection(
  draft: ConnectionConfiguration,
): ConnectionConfiguration {
  // The draft's binding is honoured where the type allows it — which is how a
  // loaded CALLER_SUPPLIED document keeps its binding across an unrelated
  // edit — and corrected to the one legal value everywhere else.
  const binding = bindingFor(draft.authType, draft.binding);
  const base: ConnectionConfiguration = {
    ...draft,
    // The backend matches the name against its grammar UNTRIMMED and refuses
    // surrounding whitespace outright; a stored name therefore never has any,
    // so trimming is a no-op on a loaded document and the only thing that
    // keeps a wizard user's trailing space from becoming a 400.
    name: draft.name.trim(),
    binding,
    // Only legal on a per-user binding; the backend refuses it elsewhere rather
    // than ignoring it.
    allowUnverifiedPrincipal:
      binding === "PER_USER" ? draft.allowUnverifiedPrincipal : false,
    staticAuth: null,
    oauth: null,
    smimeSigning: null,
    // Read only by the OAuth token client; another type has no field for it, so
    // a stored value is kept only while it is a legal one (an illegal one could
    // not be seen, let alone fixed).
    timeoutMs:
      draft.authType.startsWith("OAUTH2_") || isLegalTimeout(draft.timeoutMs)
        ? draft.timeoutMs
        : null,
  };

  if (draft.authType === "SMIME_SIGNING") {
    // Only the signing block: the backend refuses a header or OAuth block beside
    // it rather than ignoring it. A blank password goes as null — it is optional.
    const password = draft.smimeSigning?.password;
    return {
      ...base,
      smimeSigning: {
        certificate: draft.smimeSigning?.certificate ?? "",
        password: password && password.trim() ? password : null,
      },
    };
  }

  if (draft.authType === "STATIC") {
    if (binding === "CALLER_SUPPLIED") {
      // EDDI stores nothing for this binding: the caller supplies the value on
      // every request, and the backend refuses a stored template, username or
      // password reference rather than leave it to race theirs.
      return {
        ...base,
        staticAuth: { headerName: draft.staticAuth?.headerName ?? "" },
      };
    }
    return {
      ...base,
      staticAuth: {
        headerName: draft.staticAuth?.headerName ?? "",
        valueTemplate: draft.staticAuth?.valueTemplate ?? "",
      },
    };
  }
  if (draft.authType === "BASIC") {
    return {
      ...base,
      staticAuth: {
        headerName: draft.staticAuth?.headerName ?? "",
        username: draft.staticAuth?.username ?? "",
        passwordRef: draft.staticAuth?.passwordRef ?? "",
      },
    };
  }

  const oauth = draft.oauth ?? {};
  const blankToNull = (value: string | null | undefined) =>
    value && value.trim() ? value : null;

  if (draft.authType === "OAUTH2_JWT_BEARER") {
    // The signed assertion is the whole proof: no client secret, no consent
    // screen, no extra authorization parameters. The backend refuses each of
    // them rather than ignoring it, so none is sent. The identifiers go as null
    // when blank — an empty string is a value the backend refuses.
    return {
      ...base,
      oauth: {
        tokenUrl: oauth.tokenUrl ?? "",
        clientId: blankToNull(oauth.clientId),
        privateKey: oauth.privateKey ?? "",
        privateKeyId: blankToNull(oauth.privateKeyId),
        audience: blankToNull(oauth.audience),
        scopes: oauth.scopes ?? [],
        discoveryUrl: oauth.discoveryUrl ?? null,
        authorizationUrl: null,
        clientSecret: null,
        extraAuthParams: {},
        usePkce: oauth.usePkce ?? true,
        clientAuthMethod: "client_secret_basic",
      },
    };
  }

  // Exactly one of the two client credentials travels: the backend refuses a
  // client secret beside a private key, and a private key beside a secret.
  const signsWithKey = oauth.clientAuthMethod === "private_key_jwt";
  const common: OAuthConfig = {
    tokenUrl: oauth.tokenUrl ?? "",
    clientId: oauth.clientId ?? "",
    clientSecret: signsWithKey ? null : (oauth.clientSecret ?? ""),
    privateKey: signsWithKey ? (oauth.privateKey ?? "") : null,
    privateKeyId: signsWithKey ? blankToNull(oauth.privateKeyId) : null,
    certificateThumbprint: signsWithKey ? blankToNull(oauth.certificateThumbprint) : null,
    certificateThumbprintHeader:
      oauth.certificateThumbprintHeader ?? (signsWithKey ? "x5t#S256" : null),
    // Null unless the client signs: elsewhere the backend tolerates only the
    // default, so a PS256 left behind by a switch to a client secret is dropped.
    clientAssertionAlgorithm: signsWithKey ? (oauth.clientAssertionAlgorithm ?? "RS256") : null,
    scopes: oauth.scopes ?? [],
    extraAuthParams: oauth.extraAuthParams ?? {},
    clientAuthMethod: oauth.clientAuthMethod ?? "client_secret_basic",
    discoveryUrl: oauth.discoveryUrl ?? null,
    // Inert on a client-credentials connection, but part of the document the
    // backend stores (its default is true) and reads back. Round-tripped so
    // an unrelated edit does not send a document that differs from the one
    // loaded; the user-login branch below overrides it to true regardless.
    usePkce: oauth.usePkce ?? true,
  };

  if (draft.authType === "OAUTH2_AUTHORIZATION_CODE") {
    return {
      ...base,
      oauth: {
        ...common,
        authorizationUrl: oauth.authorizationUrl ?? "",
        // Not switchable: the callback is a public path, and the backend
        // refuses an authorization-code connection without it.
        usePkce: true,
        // Required for MAILBOX and refused on every other binding.
        accountCheck: binding === "MAILBOX" ? blankToNull(oauth.accountCheck) : null,
      },
    };
  }
  return { ...base, oauth: { ...common, authorizationUrl: null } };
}

/**
 * A blank connection of the given type, valid apart from the fields the author
 * must supply.
 *
 * `binding` is derived, never defaulted independently — a `SERVICE` binding on
 * an authorization-code connection saves cleanly and then resolves every call
 * against a principal no flow can ever produce a grant for. A `STATIC`
 * connection may ask for `CALLER_SUPPLIED`; anything else gets the one value
 * its type allows.
 */
export function emptyConnection(
  authType: AuthType,
  binding?: Binding,
): ConnectionConfiguration {
  const resolved = bindingFor(authType, binding);
  const base: ConnectionConfiguration = {
    name: "",
    description: "",
    authType,
    binding: resolved,
    allowUnverifiedPrincipal: false,
    baseUrlAllowlist: [],
    staticAuth: null,
    oauth: null,
  };
  if (authType === "SMIME_SIGNING") {
    return { ...base, smimeSigning: { certificate: "", password: null } };
  }
  if (resolved === "CALLER_SUPPLIED") {
    // No value slot at all: the caller brings the value, and an empty template
    // here would read as a field waiting to be filled in.
    return { ...base, staticAuth: { headerName: "Authorization" } };
  }
  if (authType === "STATIC" || authType === "BASIC") {
    return {
      ...base,
      staticAuth: {
        headerName: "Authorization",
        valueTemplate: authType === "STATIC" ? "" : null,
        username: authType === "BASIC" ? "" : null,
        passwordRef: authType === "BASIC" ? "" : null,
      },
    };
  }
  if (authType === "OAUTH2_JWT_BEARER") {
    return {
      ...base,
      oauth: {
        authorizationUrl: null,
        tokenUrl: "",
        clientId: "",
        clientSecret: null,
        privateKey: "",
        scopes: [],
        extraAuthParams: {},
        usePkce: true,
        clientAuthMethod: "client_secret_basic",
        discoveryUrl: null,
      },
    };
  }
  return {
    ...base,
    oauth: {
      authorizationUrl: authType === "OAUTH2_AUTHORIZATION_CODE" ? "" : null,
      tokenUrl: "",
      clientId: "",
      clientSecret: "",
      scopes: [],
      extraAuthParams: {},
      usePkce: true,
      clientAuthMethod: "client_secret_basic",
      discoveryUrl: null,
    },
  };
}
