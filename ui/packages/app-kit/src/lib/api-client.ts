const BASE_URL = window.location.origin;

export interface ApiError {
  status: number;
  message: string;
  url?: string;
}

/**
 * What `ApiClient` actually throws.
 *
 * A real `Error`, not a plain object literal: dozens of call sites unwrap
 * failures with `err instanceof Error ? err.message : String(err)`, and a
 * literal falls through that to `String(err)` — so every backend rejection
 * ("System prompt is required", "Missing role assignment(s): …") reached the
 * user as `[object Object]` while the real sentence sat in the server log.
 * Extending `Error` fixes all of them at once, keeps the stack trace, and
 * still satisfies `isApiError` (a shape check) and the `ApiError` interface,
 * so nothing that reads `status`/`url` changes.
 */
export class ApiClientError extends Error implements ApiError {
  readonly status: number;
  readonly url?: string;
  /**
   * The stable machine code of an `{"error": "<CODE>", "message": "…"}` body
   * (e.g. the rating endpoints' `RATING_CHANGED`), when the body had both
   * fields. `message` holds the sentence; this is what a caller branches on.
   */
  readonly code?: string;
  /**
   * The error body, parsed, when it was JSON — for the endpoints whose refusal
   * carries more than a sentence: per-field `violations`, or the
   * `currentRevision` of a 409 the caller should offer to reload.
   */
  readonly body?: unknown;

  constructor(status: number, message: string, url?: string, code?: string, body?: unknown) {
    super(message);
    this.name = "ApiClientError";
    this.status = status;
    if (url !== undefined) this.url = url;
    if (code !== undefined) this.code = code;
    if (body !== undefined) this.body = body;
  }
}

/**
 * Build an `ApiClientError` from a failed `Response`, keeping whatever message
 * the backend put in the body.
 *
 * Exported because the modules that must bypass `ApiClient` — `chat.ts` sends
 * `text/plain` and reads an SSE stream — otherwise fall back to
 * `response.statusText`, turning `400 {"error":"System prompt is required"}`
 * into a bare "Bad Request". Consumes the body, so call it only on a response
 * you are done with.
 *
 * `fallbackMessage` is used when the body carries nothing worth showing (empty,
 * or a proxy's HTML error page); `url` defaults to the response's own, which is
 * absent on a synthetic `Response` and can differ after a redirect.
 */
export async function apiErrorFromResponse(
  response: Response,
  fallbackMessage: string = response.statusText,
  url: string = response.url,
): Promise<ApiClientError> {
  let message = fallbackMessage;
  let body: unknown;
  let code: string | undefined;
  try {
    const text = await response.text();
    const extracted = extractErrorMessage(text);
    if (extracted) message = extracted;
    code = extractErrorCode(text);
    try {
      body = text.trim() ? JSON.parse(text) : undefined;
    } catch {
      // Not JSON — the message above is all there is.
    }
  } catch {
    // Body unreadable — keep the fallback.
  }
  return new ApiClientError(response.status, message, url, code, body);
}

/**
 * The `error` code of EDDI's `{"error": "<code>", "message": "…"}` envelope —
 * only when BOTH are strings, because a body with just `error` uses it as the
 * message (see `extractErrorMessage`).
 */
function extractErrorCode(body: string): string | undefined {
  try {
    const parsed = JSON.parse(body.trim()) as Record<string, unknown> | null;
    if (parsed && typeof parsed === "object" && typeof parsed.error === "string" && typeof parsed.message === "string") {
      return parsed.error;
    }
  } catch {
    // Not JSON: no code.
  }
  return undefined;
}

/** Type guard to check if an error is an ApiError from our client */
export function isApiError(error: unknown): error is ApiError {
  return (
    typeof error === "object" &&
    error !== null &&
    "status" in error &&
    "message" in error
  );
}

/**
 * Longest error message worth surfacing. Anything past this is a stack trace,
 * and pasting one into a toast tells the user nothing. (An HTML page never gets
 * this far — `extractErrorMessage` rejects markup outright.)
 *
 * Not one sentence, which is what this assumed at 400. EDDI's strict
 * configuration parser rejects an unknown field with the field name, the model,
 * the JSON path, *every field the model declares*, and a closing sentence
 * explaining why it refused rather than dropping the key. The field list is the
 * actionable half — it is what turns "this failed" into "you meant
 * `setOnActions`" — and on a wide model it sat past 400, so the half that told
 * the author what to type was the half that got cut.
 */
const MAX_ERROR_MESSAGE_CHARS = 800;

/**
 * Pull a displayable message out of an error response body.
 *
 * Two body shapes are real here. JSON errors come keyed `message`,
 * `errorMessage`, `detail` or `error` — the last is what the group template and
 * workspace endpoints use, and reading only the first three is why every
 * "Missing role assignment(s): …" used to reach the user as a bare
 * "Bad Request". Plain-text errors come from the global exception mappers
 * (save-time validator 400s, version-conflict 409s, store-failure 500s), where
 * the body IS the message.
 *
 * Returns null when the body carries nothing worth showing, so the caller keeps
 * the HTTP status phrase — notably for a reverse proxy's HTML error page, which
 * is markup rather than a message and must not be dumped into a toast.
 */
function extractErrorMessage(body: string): string | null {
  const text = body.trim();
  if (!text) return null;

  try {
    const parsed = JSON.parse(text);
    if (parsed && typeof parsed === "object") {
      const candidate =
        (parsed as Record<string, unknown>).message ??
        (parsed as Record<string, unknown>).errorMessage ??
        (parsed as Record<string, unknown>).detail ??
        (parsed as Record<string, unknown>).error;
      if (typeof candidate === "string" && candidate.trim()) {
        return truncateMessage(candidate.trim());
      }
      const violations = violationMessages(parsed as Record<string, unknown>);
      if (violations) return truncateMessage(violations);
    }
    // Valid JSON, but no recognizable message field (or a bare literal like
    // `null`/`123`) — the status phrase is more informative than the raw body.
    return null;
  } catch {
    // Not JSON. Markup is never a message.
    if (text.startsWith("<")) return null;
    return truncateMessage(text);
  }
}

/**
 * The messages of a Bean Validation 400.
 *
 * A `@Valid` request body (group saves, discuss and follow-up requests,
 * attachment limits) that fails validation is answered by Quarkus's own
 * violation report — `{"title":"Constraint Violation","status":400,
 * "violations":[{"field":"…","message":"'question' must not be blank"}]}` — with
 * no top-level message at all. `extractErrorMessage` read only the top-level
 * keys, so every one of those carefully worded constraint messages reached the
 * user as a bare "Bad Request". The RESTEasy Classic report shape
 * (`parameterViolations`, `propertyViolations`, …) is read as well.
 *
 * Returns the distinct messages joined with "; ", or null when there are none.
 */
function violationMessages(body: Record<string, unknown>): string | null {
  const lists = [
    body.violations,
    body.parameterViolations,
    body.propertyViolations,
    body.classViolations,
    body.returnValueViolations,
  ];
  const messages: string[] = [];
  for (const list of lists) {
    if (!Array.isArray(list)) continue;
    for (const violation of list) {
      const message =
        violation && typeof violation === "object"
          ? (violation as Record<string, unknown>).message
          : undefined;
      if (typeof message === "string" && message.trim() && !messages.includes(message.trim())) {
        messages.push(message.trim());
      }
    }
  }
  return messages.length > 0 ? messages.join("; ") : null;
}

function truncateMessage(message: string): string {
  return message.length > MAX_ERROR_MESSAGE_CHARS
    ? `${message.slice(0, MAX_ERROR_MESSAGE_CHARS)}…`
    : message;
}

/**
 * A parsed body together with the status it arrived with.
 *
 * `ApiClient` throws on a non-2xx and hands back only the body on everything
 * else, which is the right default for the ~75 call sites that treat "it did
 * not throw" as "it worked". It is the wrong default for the endpoints EDDI has
 * since taught to answer *partially*: GDPR erasure and export answer 207 when
 * the cascade did not finish, and upgrade and sync answer 200 / 201 / 207 for
 * already-identical / wrote-something / some-resources-failed. All of those are
 * 2xx, so `response.ok` cannot tell them apart and the Manager reported every
 * one of them as a clean success.
 *
 * The response headers ride along because a save can now carry advice that is
 * not an error: a channel-integration create or update answers 201 / 200 with
 * `X-Eddi-Warnings` (stable codes such as `email.open-trigger`), and the save
 * itself succeeded. (`X-Schedules-Skipped` is read by `backup.ts`, which
 * bypasses `ApiClient` entirely because it posts zip bodies.)
 */
export interface ApiResponse<T> {
  data: T;
  status: number;
  headers: Headers;
}

/** Extract a human-readable message from any caught error */
export function getErrorMessage(error: unknown): string {
  if (isApiError(error)) {
    return `${error.message} (HTTP ${error.status})`;
  }
  if (error instanceof Error) return error.message;
  return String(error);
}

/**
 * The request header that files what a POST creates into one of the caller's
 * spaces — the backend's `SpaceContext.SPACE_HEADER`.
 */
export const SPACE_HEADER = "X-EDDI-Space";

/**
 * Whether a POST to `path` creates configuration resources — the only requests
 * the chosen space means anything for.
 *
 * The header used to go on every POST, chat turns included. The server refuses
 * a header naming a space the caller is no longer in, so someone removed from a
 * team could not send a chat message until the Manager refetched their spaces.
 * The stores are the `…store/` collections (plus agent setup); the descriptor
 * store (sharing) and the conversation store (ending conversations) create
 * nothing.
 */
export function createsResources(path: string): boolean {
  const bare = path.split("?")[0] ?? "";
  if (bare.startsWith("/administration/agents/setup")) return true;
  if (bare.startsWith("/descriptorstore/") || bare.startsWith("/conversationstore/")) return false;
  return /^\/[a-z]+store\//i.test(bare);
}

/** The reason for a configuration change, percent-encoded UTF-8. */
export const CHANGE_NOTE_HEADER = "X-EDDI-Change-Note";

/** Who to ask why a change is made, for a write refused for lack of a reason. */
export interface ChangeNoteProvider {
  /**
   * The user action a write starting now belongs to. A reason covers the writes
   * of the action it was asked for (a cascade, a wizard) and no other.
   */
  action(): number;
  /**
   * Resolves the headers to send with the write, or rejects when the user gives
   * no reason.
   *
   * @param refusal the server's words
   * @param again whether the reason this provider gave a moment ago was refused
   * @param action what {@link action} answered when the write started
   */
  ask(refusal: string, again: boolean, action: number): Promise<Record<string, string>>;
  /** A write carrying the provider's reason was accepted. */
  accepted(): void;
}

/**
 * `ChangeNotePolicy`'s refusal of a request that carries no note.
 *
 * Up to the opening bracket on purpose. A write the server makes on a request's
 * behalf is refused in almost the same words ("… header with the request that made
 * this change"); by then the outer request may have written something, so it must
 * not be sent a second time.
 */
const MISSING_CHANGE_NOTE = `This deployment requires a change note: send the ${CHANGE_NOTE_HEADER} header (`;

/** `ChangeNotePolicy`'s and `ConfigChangeRequestFilter`'s refusals of the note itself. */
const REFUSED_CHANGE_NOTES = [
  "The change note is longer than ",
  "Change notes must not contain credentials",
  `${CHANGE_NOTE_HEADER} must be percent-encoded`,
];

/** Whether a 400's text says that the request itself needs a reason. */
export function isMissingChangeNote(text: string): boolean {
  return text.startsWith(MISSING_CHANGE_NOTE);
}

class ApiClient {
  private baseUrl: string;
  private headers: Record<string, string> = {
    "Content-Type": "application/json",
  };
  /**
   * The space new resources are created in, or null for the server's default.
   *
   * Sent on every POST rather than on a hand-maintained list of create calls:
   * resources are created by fifteen stores, duplication, import and the
   * wizards, and a list would miss the next one. A POST that creates nothing
   * ignores the header. The backend refuses a space the caller is not in, so
   * this must only ever hold one of the caller's own — `useSpaces` keeps it that
   * way and clears it the moment the choice stops being valid.
   */
  private createSpace: string | null = null;

  /** Sets (or clears, with null) the space new resources are created in. */
  setCreateSpace(spaceId: string | null) {
    this.createSpace = spaceId || null;
  }

  /** The space new resources are currently created in, or null. */
  getCreateSpace(): string | null {
    return this.createSpace;
  }

  constructor(baseUrl: string) {
    this.baseUrl = baseUrl;
  }

  setAuthToken(token: string) {
    this.headers["Authorization"] = `Bearer ${token}`;
  }

  clearAuthToken() {
    delete this.headers["Authorization"];
  }

  /**
   * Registers how to renew the access token (keycloak `updateToken`). `force`
   * asks for a new token even if the current one has not expired. Resolves true
   * when a usable token is now set via {@link setAuthToken}, false when it could
   * not be renewed. Absent (auth disabled) means no refresh and no 401 handling.
   */
  setTokenRefresher(refresher: ((force: boolean) => Promise<boolean>) | null) {
    this.tokenRefresher = refresher;
  }

  /** Called when a request is still answered 401 after a token refresh. */
  setUnauthorizedHandler(handler: (() => void) | null) {
    this.unauthorizedHandler = handler;
  }

  /**
   * Registers who to ask for a reason (see {@link ChangeNoteProvider}). Every
   * configuration write that carries none of its own (a create, a delete, a
   * duplicate, a wizard) is covered here, so no list of them is kept: the server
   * says which writes need a reason, and refuses them in a request filter, before
   * writing anything, which is what makes sending the request again safe.
   */
  setChangeNoteProvider(provider: ChangeNoteProvider | null) {
    this.changeNoteProvider = provider;
  }

  private changeNoteProvider: ChangeNoteProvider | null = null;

  /**
   * Sends a write, and again with the user's reason while the server refuses it
   * for its reason alone. For a transport of its own (an XMLHttpRequest upload)
   * as well as for every call of this client.
   *
   * @param send sends the write with these extra headers
   * @param refusalOf the body of a 400, or null for any other answer
   */
  async withChangeNote<R>(
    send: (noteHeaders?: Record<string, string>) => Promise<R>,
    refusalOf: (result: R) => Promise<string | null>,
  ): Promise<R> {
    // Read before the first send: by the time it is refused, the user may have
    // started something else.
    const action = this.changeNoteProvider?.action() ?? 0;
    let result = await send();
    const provider = this.changeNoteProvider;
    if (!provider) return result;
    let refusal = await refusalOf(result);
    if (refusal === null || !isMissingChangeNote(refusal)) return result;
    for (let again = false; ; again = true) {
      result = await send(await provider.ask(refusal, again, action));
      const next = await refusalOf(result);
      if (next === null || !(isMissingChangeNote(next) || REFUSED_CHANGE_NOTES.some((start) => next.startsWith(start)))) {
        break;
      }
      refusal = next;
    }
    provider.accepted();
    return result;
  }

  private tokenRefresher: ((force: boolean) => Promise<boolean>) | null = null;
  private unauthorizedHandler: (() => void) | null = null;

  private async refreshToken(force: boolean): Promise<boolean> {
    if (!this.tokenRefresher) return false;
    try {
      return await this.tokenRefresher(force);
    } catch {
      // A failed pre-flight refresh is not fatal on its own: the request goes
      // out and the 401 path above decides what the user is told.
      return false;
    }
  }

  private async send(
    url: string,
    method: string,
    body: unknown,
    requestHeaders?: Record<string, string>,
  ): Promise<Response> {
    const mergedHeaders: Record<string, string> = { ...this.headers, ...requestHeaders };
    try {
      return await fetch(url, {
        method,
        headers: mergedHeaders,
        body: body === undefined
          ? undefined
          : typeof body === "string" || body instanceof Blob || body instanceof ArrayBuffer
            ? body
            : JSON.stringify(body),
      });
    } catch (networkError) {
      // Network failure (offline, DNS, CORS, etc.)
      throw new ApiClientError(
        0,
        networkError instanceof Error
          ? `Network error: ${networkError.message}`
          : "Network error: unable to reach server",
        url,
      );
    }
  }

  /**
   * A raw `fetch` with this client's authentication, for the code that needs the
   * `Response` itself — `@eddi/core`'s conversation API reads SSE streams and
   * sends `text/plain` through it (`lib/api/chat.ts`).
   *
   * The same steps as every `ApiClient` call: the pre-flight token refresh, the
   * `Authorization` header, one forced refresh and retry on a 401 (then the
   * unauthorized handler), and a network failure reported as an
   * `ApiClientError` with status 0. Unlike them it returns any status — the
   * caller decides what a non-2xx means — and it leaves an abort an
   * `AbortError`, which a stream reader stopping on purpose relies on. Caller
   * headers are kept except `Authorization`, which is always this client's, read
   * at send time: a bearer the caller captured before sign-out is dropped once
   * {@link clearAuthToken} ran. No `Content-Type` is added.
   */
  async authorizedFetch(url: string, init: RequestInit = {}): Promise<Response> {
    await this.refreshToken(false);

    const send = async (): Promise<Response> => {
      const headers = new Headers(init.headers);
      const auth = this.headers["Authorization"];
      if (auth) headers.set("Authorization", auth);
      else headers.delete("Authorization");
      try {
        return await fetch(url, { ...init, headers });
      } catch (networkError) {
        if (init.signal?.aborted || (networkError instanceof Error && networkError.name === "AbortError")) {
          throw networkError;
        }
        throw new ApiClientError(
          0,
          networkError instanceof Error
            ? `Network error: ${networkError.message}`
            : "Network error: unable to reach server",
          url,
        );
      }
    };

    let response = await send();
    if (response.status === 401 && this.tokenRefresher) {
      const refreshed = await this.refreshToken(true);
      if (refreshed) response = await send();
      if (response.status === 401) this.unauthorizedHandler?.();
    }
    return response;
  }

  /**
   * Renew the token if it is about to expire — for the one transport that cannot
   * go through {@link authorizedFetch} (an XMLHttpRequest upload with progress).
   */
  async ensureFreshToken(): Promise<void> {
    await this.refreshToken(false);
  }

  /** Report a 401 that survived a fresh token (raises the "session expired" state). */
  reportUnauthorized(): void {
    this.unauthorizedHandler?.();
  }

  /**
   * A request was answered 401: force one token refresh, as every `ApiClient`
   * call and {@link authorizedFetch} do. Resolves true when the caller should
   * send the request once more. Without a refresher (auth disabled) nothing is
   * reported, as there; a refresh that fails reports the session as expired.
   */
  async recoverFromUnauthorized(): Promise<boolean> {
    if (!this.tokenRefresher) return false;
    const refreshed = await this.refreshToken(true);
    if (!refreshed) this.unauthorizedHandler?.();
    return refreshed;
  }

  /** Get current auth header (if set). Prefer {@link authorizedFetch}: this one never renews the token. */
  getAuthHeader(): Record<string, string> {
    const auth = this.headers["Authorization"];
    return auth ? { Authorization: auth } : {};
  }

  /** Get the base URL for building raw fetch URLs */
  getBaseUrl(): string {
    return this.baseUrl;
  }

  private async request<T>(
    method: string,
    path: string,
    body?: unknown,
    requestHeaders?: Record<string, string>
  ): Promise<T> {
    const { data } = await this.requestWithResponse<T>(
      method,
      path,
      body,
      requestHeaders,
    );
    return data;
  }

  /**
   * One request through the token machinery: renew the token before sending
   * (one that expired while the tab was throttled or asleep is not renewed by
   * keycloak's timer until the tab wakes), and on a 401 force one refresh and
   * retry once. If that does not help the session is over, and the owner of the
   * auth flow (not this client) decides how to ask for a new one.
   */
  private async sendWithRefresh(
    url: string,
    method: string,
    body: unknown,
    requestHeaders?: Record<string, string>,
  ): Promise<Response> {
    await this.refreshToken(false);
    let response = await this.send(url, method, body, requestHeaders);
    if (response.status === 401 && this.tokenRefresher) {
      const refreshed = await this.refreshToken(true);
      if (refreshed) {
        response = await this.send(url, method, body, requestHeaders);
      }
      if (response.status === 401) this.unauthorizedHandler?.();
    }
    return response;
  }

  /**
   * GET that hands back the raw `Response` — for downloads (CSV, a JSON file)
   * that must not be parsed — through the same token refresh and 401 retry as
   * every other call. A non-2xx throws the usual `ApiClientError`.
   */
  async getRaw(path: string, requestHeaders?: Record<string, string>): Promise<Response> {
    const url = `${this.baseUrl}${path}`;
    const response = await this.sendWithRefresh(url, "GET", undefined, requestHeaders);
    if (!response.ok) throw await apiErrorFromResponse(response, response.statusText, url);
    return response;
  }

  /**
   * As {@link request}, but keeps the status and headers.
   *
   * One implementation, not two: the body handling below is subtle enough
   * (204 and 202 are empty, a `Location` is merged into the parsed body, a
   * `Content-Length: 0` beats a JSON parse, a non-JSON 2xx is an error rather
   * than `undefined`) that a second copy would drift from it, and the drift
   * would show up as one endpoint behaving differently from every other.
   */
  private async requestWithResponse<T>(
    method: string,
    path: string,
    body?: unknown,
    requestHeaders?: Record<string, string>
  ): Promise<ApiResponse<T>> {
    const url = `${this.baseUrl}${path}`;
    // The destination is chosen once, when the write is made. A resend (for a
    // change note, or after a 401) must not follow a choice changed since.
    if (method === "POST" && this.createSpace && createsResources(path) && !(SPACE_HEADER in (requestHeaders ?? {}))) {
      requestHeaders = { ...requestHeaders, [SPACE_HEADER]: this.createSpace };
    }

    const send = (noteHeaders?: Record<string, string>) =>
      this.sendWithRefresh(url, method, body, noteHeaders ? { ...noteHeaders, ...requestHeaders } : requestHeaders);
    const response =
      method === "GET" || (requestHeaders && CHANGE_NOTE_HEADER in requestHeaders)
        ? await send()
        : await this.withChangeNote(send, async (r) => (r.status === 400 ? r.clone().text().catch(() => null) : null));

    if (!response.ok) {
      throw await apiErrorFromResponse(response, response.statusText, url);
    }

    const envelope = (data: T): ApiResponse<T> => ({
      data,
      status: response.status,
      headers: response.headers,
    });

    // 204 No Content has no body. 202 Accepted usually has none either, but
    // POST /agenttests/runs answers it with the RUNNING record (its id is the
    // only handle on the run), so a 202 body is kept when it parses.
    if (response.status === 204) {
      return envelope(undefined as T);
    }
    if (response.status === 202) {
      const accepted = await response.text();
      try {
        return envelope((accepted.trim() ? JSON.parse(accepted) : undefined) as T);
      } catch {
        return envelope(undefined as T);
      }
    }

    // Handle Location header (POST 201, PUT 200 with new version)
    const location = response.headers.get("Location");
    if (location && (response.status === 200 || response.status === 201)) {
      // Try to also parse JSON body if present, merge with location
      try {
        const body = await response.json();
        return envelope({ ...body, location } as T);
      } catch {
        return envelope({ location } as T);
      }
    }

    // Handle empty body responses (e.g. DELETE returning 200 with no body)
    const contentLength = response.headers.get("Content-Length");
    if (contentLength === "0") {
      return envelope(undefined as T);
    }

    // Try parsing JSON, gracefully handle empty or non-JSON bodies
    const text = await response.text();
    if (!text) {
      return envelope(undefined as T);
    }
    try {
      return envelope(JSON.parse(text) as T);
    } catch {
      // Non-JSON body on a success response — treat as an error rather
      // than silently returning undefined (which would be cached by
      // TanStack Query as valid data, hiding the real problem).
      throw new ApiClientError(response.status, "Unexpected non-JSON response", url);
    }
  }

  get<T>(path: string): Promise<T> {
    return this.request<T>("GET", path);
  }

  post<T>(path: string, body?: unknown, headers?: Record<string, string>): Promise<T> {
    return this.request<T>("POST", path, body, headers);
  }

  put<T>(path: string, body?: unknown, headers?: Record<string, string>): Promise<T> {
    return this.request<T>("PUT", path, body, headers);
  }

  patch<T>(path: string, body?: unknown, headers?: Record<string, string>): Promise<T> {
    return this.request<T>("PATCH", path, body, headers);
  }

  delete<T>(path: string): Promise<T> {
    return this.request<T>("DELETE", path);
  }

  /**
   * The `*WithResponse` family, for the endpoints where a 2xx is not yet an
   * answer — see {@link ApiResponse}. Prefer the plain verb everywhere else:
   * an envelope at a call site that ignores it only adds a `.data`.
   */
  getWithResponse<T>(path: string): Promise<ApiResponse<T>> {
    return this.requestWithResponse<T>("GET", path);
  }

  postWithResponse<T>(path: string, body?: unknown, headers?: Record<string, string>): Promise<ApiResponse<T>> {
    return this.requestWithResponse<T>("POST", path, body, headers);
  }

  putWithResponse<T>(path: string, body?: unknown, headers?: Record<string, string>): Promise<ApiResponse<T>> {
    return this.requestWithResponse<T>("PUT", path, body, headers);
  }

  deleteWithResponse<T>(path: string): Promise<ApiResponse<T>> {
    return this.requestWithResponse<T>("DELETE", path);
  }
}

export const api = new ApiClient(BASE_URL);
