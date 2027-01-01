import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import Keycloak from "keycloak-js";
import { useTranslation } from "react-i18next";
import { AlertTriangle } from "lucide-react";
import { Button } from "@eddi/ui";
import { getAuthConfig, type AuthConfig } from "../../lib/auth-config";
import { api } from "../../lib/api-client";
import { clearWorkforcePins } from "../../lib/workforce-pins";
import { clearWorkforceHandoffs } from "../../lib/workforce-handoffs";
import { clearWorkforceThreads, principalOf } from "../../lib/workforce-threads-storage";
import { clearPersonalActivity, setSessionPrincipal } from "../../lib/personal-storage";
import { emitSignOut } from "../../lib/session-events";
import { mockRolesOverride } from "../../lib/mock-roles";
import { realmRolesOf } from "../../lib/roles";
import {
  AuthContext,
  GUEST_CONTEXT,
  type AuthUser,
  type AuthContextValue,
} from "./auth-context";

/** Which app the provider runs in: it decides where sign-out lands and what the errors call it. */
export type AuthApp = "manager" | "workforce";

/** Where each app's sign-out returns to: a path that serves its shell without a session. */
const POST_LOGOUT_PATH: Record<AuthApp, string> = { manager: "/manage", workforce: "/workforce" };

interface AuthProviderProps {
  children: ReactNode;
  /** The app this provider runs in. Default: the Manager. */
  app?: AuthApp;
  /** Override config for testing */
  configOverride?: AuthConfig;
}

export function AuthProvider({ children, configOverride, app = "manager" }: AuthProviderProps) {
  const config = useMemo(
    () => configOverride ?? getAuthConfig(),
    [configOverride]
  );

  // Dev + mock API only (see `mockRolesOverride`): lets the MSW E2E tier run as
  // a given role. Reported as "keycloak" so role checks apply instead of the
  // auth-disabled "everything is allowed".
  const mockRoles = useMemo(() => (config.method === "none" ? mockRolesOverride() : null), [config.method]);
  const mockContext = useMemo<AuthContextValue | null>(
    () => (mockRoles ? { ...GUEST_CONTEXT, roles: mockRoles, method: "keycloak" } : null),
    [mockRoles],
  );

  // When auth is disabled, render children immediately
  if (config.method === "none") {
    return (
      <AuthContext.Provider value={mockContext ?? GUEST_CONTEXT}>
        {children}
      </AuthContext.Provider>
    );
  }

  return (
    <KeycloakAuthProvider config={config} app={app}>
      {children}
    </KeycloakAuthProvider>
  );
}

/** Internal component that handles Keycloak init lifecycle */
function KeycloakAuthProvider({
  config,
  app,
  children,
}: {
  config: AuthConfig;
  app: AuthApp;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const [keycloak] = useState(
    () =>
      new Keycloak({
        url: config.url,
        realm: config.realm,
        clientId: config.clientId,
      })
  );

  const [authenticated, setAuthenticated] = useState(false);
  const [loading, setLoading] = useState(true);
  const [user, setUser] = useState<AuthUser | null>(null);
  const [roles, setRoles] = useState<string[]>([]);
  // Keycloak could not be initialised: nothing can load without a token, so the
  // app is replaced by a sign-in prompt instead of a wall of failed requests.
  const [initFailed, setInitFailed] = useState(false);
  // The session ended mid-use (refresh token expired or revoked). Reported as a
  // banner over the still-mounted app, never an automatic logout: a redirect
  // would throw away whatever the user had typed but not saved.
  const [sessionExpired, setSessionExpired] = useState(false);

  // Preserve the ID token across token refreshes.
  // keycloak-js deletes `keycloak.idToken` when the refresh token endpoint
  // response doesn't include a new id_token (OIDC spec allows this).
  // Without id_token_hint, Keycloak 26 redirects back after logout WITHOUT
  // actually invalidating the SSO session — the user silently re-authenticates.
  const idTokenRef = useRef<string | undefined>(undefined);

  /**
   * Set first thing in {@link logout}. From then on no token refresh may put a
   * bearer back on the API client: a refresh that was already running, the
   * pre-flight refresh of a request started before sign-out, keycloak's expiry
   * timer. The provider stays mounted until the browser has left for the logout
   * endpoint, and the access token is a JWT the backend verifies locally, so it
   * stays usable until it expires whatever Keycloak does with the session.
   */
  const signedOutRef = useRef(false);

  /**
   * The one `keycloak.init()` call, shared by every run of the effect below.
   *
   * keycloak-js refuses a second `init()` on the same instance. React's
   * StrictMode mounts effects twice in development, so the second run threw
   * "A 'Keycloak' instance can only be initialized once", reported auth as
   * failed, and the first run — the one that succeeded — was ignored because
   * its cleanup had already marked it unmounted: every authenticated `npm run
   * dev` session stayed signed out. Both runs now await the same promise.
   */
  const initRef = useRef<Promise<boolean> | null>(null);

  // Initialize Keycloak
  useEffect(() => {
    let mounted = true;

    const initKeycloak = async () => {
      try {
        // Renew the token. Shared by keycloak's own expiry timer and by the
        // API client, which calls it before each request (a token that expired
        // while the tab was throttled is otherwise only noticed as a 401) and
        // once more, forced, after a 401.
        const syncTokens = (refreshed: boolean) => {
          if (!mounted || signedOutRef.current || !keycloak.token) return false;
          api.setAuthToken(keycloak.token);
          // Roles can change while the tab lives (an administrator grants or
          // removes one): follow the refreshed token. The same array is kept
          // when nothing changed, so no consumer re-renders for it.
          const fresh = realmRolesOf(keycloak.tokenParsed);
          setRoles((prev) =>
            prev.length === fresh.length && prev.every((r, i) => r === fresh[i]) ? prev : fresh,
          );
          // Keep idTokenRef in sync — Keycloak may or may not return a
          // new id_token in the refresh response. We always preserve the
          // most recent one so logout can send id_token_hint.
          if (keycloak.idToken) {
            idTokenRef.current = keycloak.idToken;
          }
          // A refresh that works again (a transient failure, a retry) means the
          // session is alive: take the expired banner down.
          if (refreshed) setSessionExpired(false);
          return true;
        };
        const refresh = async (force: boolean) => {
          // Signed out: no new token is asked for, let alone installed.
          if (signedOutRef.current) return false;
          const refreshed = await keycloak.updateToken(force ? -1 : 30);
          return syncTokens(refreshed);
        };

        keycloak.onTokenExpired = () => {
          refresh(false)
            .then((ok) => {
              if (ok && import.meta.env.DEV) console.log("[EDDI Auth] Token refreshed");
            })
            .catch(() => {
              console.warn("[EDDI Auth] Token refresh failed, session expired");
              if (mounted && !signedOutRef.current) setSessionExpired(true);
            });
        };
        api.setTokenRefresher(refresh);
        api.setUnauthorizedHandler(() => {
          // A request fenced off by sign-out is not a session that expired.
          if (mounted && !signedOutRef.current) setSessionExpired(true);
        });

        initRef.current ??= keycloak.init({
          onLoad: "login-required",
          checkLoginIframe: false,
          pkceMethod: "S256",
          // Use query params (not hash fragment) for the auth code redirect.
          // This avoids hash-parsing issues in browsers with stale session data
          // and makes the 400-without-CORS-headers error easier to diagnose
          // (the browser can read the actual 400 response body instead of
          // seeing a generic "TypeError: Failed to fetch").
          responseMode: "query",
        });
        const auth = await initRef.current;

        if (!mounted) return;

        setAuthenticated(auth);
        if (!auth) setInitFailed(true);

        if (auth && keycloak.token) {
          api.setAuthToken(keycloak.token);

          // Persist the initial id_token so logout always has id_token_hint available.
          if (keycloak.idToken) {
            idTokenRef.current = keycloak.idToken;
          }

          // Load user info from OIDC /userinfo endpoint (has CORS headers).
          // loadUserProfile() uses /account which lacks CORS for cross-origin setups.
          let signedIn: AuthUser;
          try {
            const info = await keycloak.loadUserInfo() as Record<string, string>;
            signedIn = {
              sub: (info.sub ?? (keycloak.tokenParsed?.sub as string | undefined)) || undefined,
              username: info.preferred_username ?? (keycloak.tokenParsed?.preferred_username as string) ?? "",
              firstName: info.given_name ?? (keycloak.tokenParsed?.given_name as string) ?? "",
              lastName: info.family_name ?? (keycloak.tokenParsed?.family_name as string) ?? "",
              email: info.email ?? (keycloak.tokenParsed?.email as string) ?? "",
              fullName: info.name ?? (keycloak.tokenParsed?.name as string) ?? "",
            };
          } catch {
            // Fallback to token claims if userinfo request fails
            signedIn = {
              sub: (keycloak.tokenParsed?.sub as string | undefined) || undefined,
              username:
                (keycloak.tokenParsed?.preferred_username as string) ?? "",
              firstName: (keycloak.tokenParsed?.given_name as string) ?? "",
              lastName: (keycloak.tokenParsed?.family_name as string) ?? "",
              email: (keycloak.tokenParsed?.email as string) ?? "",
              fullName: (keycloak.tokenParsed?.name as string) ?? "",
            };
          }
          // Before the app renders: what it reads from storage is this person's.
          setSessionPrincipal(principalOf(signedIn));
          setUser(signedIn);

          // Extract realm roles
          setRoles(realmRolesOf(keycloak.tokenParsed));
        }

        setLoading(false);
        if (import.meta.env.DEV) console.log("[EDDI Auth] Keycloak initialized, authenticated:", auth);
      } catch (error) {
        if (!mounted) return;
        console.error("[EDDI Auth] Keycloak init failed:", error);
        setLoading(false);
        setAuthenticated(false);
        setInitFailed(true);
      }
    };

    initKeycloak();

    return () => {
      mounted = false;
      api.setTokenRefresher(null);
      api.setUnauthorizedHandler(null);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const login = useCallback(() => {
    keycloak.login();
  }, [keycloak]);

  const logout = useCallback(() => {
    // Fence first: nothing that settles after this line may restore the bearer.
    signedOutRef.current = true;
    api.clearAuthToken();
    // Pinned Workforce responses are agent output kept in localStorage, which
    // outlives the session. Whoever uses this browser next must not inherit them.
    clearWorkforcePins();
    // So are the hand-off markers (the start of each handed-over question).
    clearWorkforceHandoffs();
    // And the pointers to each advisor's conversation, which name this person's chats.
    clearWorkforceThreads(principalOf(user));
    // The pages and agents this person opened, and this tab's pointers to their work.
    clearPersonalActivity();
    // In-memory per-person state (running Workforce threads) goes too.
    emitSignOut();
    // Keycloak 26 only terminates the SSO session when id_token_hint is present.
    // keycloak.idToken may have been deleted by a token refresh that didn't
    // return a new id_token — restore it from the ref so the hint is always sent.
    if (!keycloak.idToken && idTokenRef.current) {
      keycloak.idToken = idTokenRef.current;
    }
    // Redirect to the app's own root, not window.location.origin (bare origin =
    // "/"), because the EDDI backend returns 401 for the root path when auth is
    // enabled — only the SPA paths serve a shell. Signing out of Workforce used
    // to land in the Manager.
    keycloak.logout({ redirectUri: `${window.location.origin}${POST_LOGOUT_PATH[app]}` });
  }, [keycloak, app, user]);

  const contextValue = useMemo<AuthContextValue>(
    () => ({
      authenticated,
      loading,
      user,
      roles,
      method: "keycloak",
      login,
      logout,
    }),
    [authenticated, loading, user, roles, login, logout]
  );

  // Show loading screen during Keycloak init
  if (loading) {
    return (
      <div
        className="flex h-dvh items-center justify-center bg-background"
        data-testid="auth-loading"
      >
        <div className="flex flex-col items-center gap-4">
          <div className="h-8 w-8 animate-spin rounded-full border-4 border-muted border-t-primary" />
          <p className="text-sm text-muted-foreground">{t("auth.loading", "Authenticating…")}</p>
        </div>
      </div>
    );
  }

  if (initFailed) {
    return (
      <div
        className="flex h-dvh items-center justify-center bg-background px-4"
        data-testid="auth-error"
      >
        <div className="flex max-w-md flex-col items-center gap-4 text-center">
          <AlertTriangle className="h-10 w-10 text-destructive" />
          <h1 className="text-lg font-semibold text-foreground">
            {t("auth.initFailedTitle", "Sign-in failed")}
          </h1>
          <p className="text-sm text-muted-foreground">
            {app === "workforce"
              ? t(
                  "auth.initFailedBodyWorkforce",
                  "Workforce could not complete sign-in. The login service may be unreachable or your session may have been rejected.",
                )
              : t(
                  "auth.initFailedBody",
                  "The Manager could not complete sign-in. The login service may be unreachable or your session may have been rejected.",
                )}
          </p>
          <Button onClick={login} data-testid="auth-sign-in-again">
            {t("auth.signInAgain", "Sign in again")}
          </Button>
        </div>
      </div>
    );
  }

  return (
    <AuthContext.Provider value={contextValue}>
      {sessionExpired && (
        <div
          role="alert"
          className="fixed inset-x-0 top-0 z-[100] flex flex-wrap items-center justify-center gap-3 border-b border-warning/40 bg-warning/15 px-4 py-2 text-sm text-foreground backdrop-blur"
          data-testid="session-expired-banner"
        >
          <AlertTriangle className="h-4 w-4 shrink-0 text-warning" />
          <span>
            <strong>{t("auth.sessionExpiredTitle", "Your session has expired.")}</strong>{" "}
            {t(
              "auth.sessionExpiredBody",
              "Unsaved changes are still on this page — copy anything you need before signing in again.",
            )}
          </span>
          <Button size="sm" onClick={login} data-testid="auth-sign-in-again">
            {t("auth.signInAgain", "Sign in again")}
          </Button>
        </div>
      )}
      {children}
    </AuthContext.Provider>
  );
}
