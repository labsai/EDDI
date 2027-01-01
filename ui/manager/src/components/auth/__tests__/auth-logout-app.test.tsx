import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AuthProvider } from "@eddi/app-kit/components/auth/auth-provider";
import { useAuth } from "@eddi/app-kit/hooks/use-auth";
import { api } from "@eddi/app-kit/lib/api-client";
import { writePersonal } from "@eddi/app-kit/lib/personal-storage";
import { onSignOut } from "@eddi/app-kit/lib/session-events";
import { clearWorkforceThreads, principalOf, threadsStorageKey } from "@eddi/app-kit/lib/workforce-threads-storage";

const kc = vi.hoisted(() => ({
  init: vi.fn(),
  logout: vi.fn(),
  login: vi.fn(),
  updateToken: vi.fn(),
  instance: null as { onTokenExpired: (() => void) | null } | null,
}));

vi.mock("keycloak-js", () => ({
  default: class MockKeycloak {
    token = "tok";
    idToken = "id";
    tokenParsed = { sub: "sub-1", preferred_username: "alice" };
    onTokenExpired: (() => void) | null = null;
    init = kc.init;
    login = kc.login;
    logout = kc.logout;
    updateToken = kc.updateToken;
    loadUserInfo() {
      return Promise.resolve({});
    }
    constructor() {
      kc.instance = this;
    }
  },
}));

const config = { method: "keycloak" as const, url: "http://localhost:8180", realm: "eddi", clientId: "eddi-manager" };

function SignOut() {
  const { logout } = useAuth();
  return <button onClick={logout}>sign out</button>;
}

describe("AuthProvider — sign-out is the app's own", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    localStorage.clear();
    kc.init.mockResolvedValue(true);
    kc.updateToken.mockResolvedValue(true);
  });

  it.each([
    ["manager", "/manage"],
    ["workforce", "/workforce"],
  ] as const)("%s signs out back to %s, not to the other app", async (app, path) => {
    render(
      <AuthProvider configOverride={config} app={app}>
        <SignOut />
      </AuthProvider>,
    );
    await userEvent.click(await screen.findByRole("button", { name: "sign out" }));
    expect(kc.logout).toHaveBeenCalledWith({ redirectUri: `${window.location.origin}${path}` });
  });

  it("defaults to the Manager", async () => {
    render(
      <AuthProvider configOverride={config}>
        <SignOut />
      </AuthProvider>,
    );
    await userEvent.click(await screen.findByRole("button", { name: "sign out" }));
    expect(kc.logout).toHaveBeenCalledWith({ redirectUri: `${window.location.origin}/manage` });
  });

  it("sign-out removes the signing-out person's thread pointers (by token subject) and the unscoped legacy key, and only those", async () => {
    localStorage.setItem(threadsStorageKey("sub-1"), "[]");
    localStorage.setItem(threadsStorageKey("sub-2"), "[]"); // somebody else on this profile
    localStorage.setItem("workforce-threads", "[]");
    localStorage.setItem("eddi-theme", "dark");
    render(
      <AuthProvider configOverride={config} app="workforce">
        <SignOut />
      </AuthProvider>,
    );
    await userEvent.click(await screen.findByRole("button", { name: "sign out" }));
    expect(localStorage.getItem(threadsStorageKey("sub-1"))).toBeNull();
    expect(localStorage.getItem(threadsStorageKey("sub-2"))).toBe("[]");
    expect(localStorage.getItem("workforce-threads")).toBeNull();
    expect(localStorage.getItem("eddi-theme")).toBe("dark");
  });

  it.each(["manager", "workforce"] as const)("signing out of %s removes the traces of use and keeps the person's own work", async (app) => {
    render(
      <AuthProvider configOverride={config} app={app}>
        <SignOut />
      </AuthProvider>,
    );
    const button = await screen.findByRole("button", { name: "sign out" });
    // Signed in: entries are kept under the token's subject.
    writePersonal("eddi-recent-pages", "[]");
    writePersonal("workforce-recent-agents", "{}");
    writePersonal("workforce-templates", "[1]");
    sessionStorage.setItem("eddi.operator.conversationId", "c1");
    expect(localStorage.getItem("workforce-templates:sub-1")).toBe("[1]");
    await userEvent.click(button);
    expect(localStorage.getItem("eddi-recent-pages:sub-1")).toBeNull();
    expect(localStorage.getItem("workforce-recent-agents:sub-1")).toBeNull();
    expect(sessionStorage.getItem("eddi.operator.conversationId")).toBeNull();
    expect(localStorage.getItem("workforce-templates:sub-1")).toBe("[1]");
  });

  it("tells the page's in-memory per-person state to go when the user signs out", async () => {
    const gone = vi.fn();
    const off = onSignOut(gone);
    render(
      <AuthProvider configOverride={config} app="workforce">
        <SignOut />
      </AuthProvider>,
    );
    await userEvent.click(await screen.findByRole("button", { name: "sign out" }));
    expect(gone).toHaveBeenCalledTimes(1);
    off();
  });

  it("a failed Workforce sign-in does not call itself the Manager", async () => {
    kc.init.mockResolvedValue(false);
    render(
      <AuthProvider configOverride={config} app="workforce">
        <div />
      </AuthProvider>,
    );
    const error = await screen.findByTestId("auth-error");
    expect(error).toHaveTextContent(/Workforce could not complete sign-in/);
    expect(error).not.toHaveTextContent(/The Manager/);
  });
});

describe("AuthProvider — sign-out fences the bearer", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.clearAuthToken();
    kc.init.mockResolvedValue(true);
    kc.updateToken.mockResolvedValue(true);
  });

  async function signedIn() {
    render(
      <AuthProvider configOverride={config}>
        <SignOut />
        <div data-testid="app" />
      </AuthProvider>,
    );
    await screen.findByRole("button", { name: "sign out" });
    expect(api.getAuthHeader()).toEqual({ Authorization: "Bearer tok" });
  }

  it("no refresh after sign-out puts the bearer back: pre-flight, forced, or keycloak's expiry timer", async () => {
    await signedIn();
    await userEvent.click(screen.getByRole("button", { name: "sign out" }));
    expect(api.getAuthHeader()).toEqual({});
    kc.updateToken.mockClear();

    await api.ensureFreshToken();
    await expect(api.recoverFromUnauthorized()).resolves.toBe(false);
    await act(async () => kc.instance?.onTokenExpired?.());

    expect(api.getAuthHeader()).toEqual({});
    // Nothing even asks Keycloak for a new token once the user signed out.
    expect(kc.updateToken).not.toHaveBeenCalled();
    // And a request turned away for it is not reported as an expired session.
    expect(screen.queryByTestId("session-expired-banner")).not.toBeInTheDocument();
  });

  it("a refresh already running when the user signs out cannot restore the bearer when it lands", async () => {
    await signedIn();
    let land!: (renewed: boolean) => void;
    kc.updateToken.mockImplementation(() => new Promise<boolean>((resolve) => (land = resolve)));
    const inFlight = api.recoverFromUnauthorized();

    await userEvent.click(screen.getByRole("button", { name: "sign out" }));
    await act(async () => {
      land(true);
      await inFlight;
    });

    await expect(inFlight).resolves.toBe(false);
    expect(api.getAuthHeader()).toEqual({});
  });
});

describe("thread pointers are per principal", () => {
  beforeEach(() => localStorage.clear());

  it("two people on one browser get two keys; no one gets the unscoped key", () => {
    expect(threadsStorageKey("alice")).not.toBe(threadsStorageKey("bob"));
    expect(threadsStorageKey(null)).toBe(threadsStorageKey("  "));
    expect(threadsStorageKey("alice")).not.toBe("workforce-threads");
  });

  it("the principal is the token's subject, the username only as a fallback", () => {
    expect(principalOf({ sub: "s-1", username: "alice" })).toBe("s-1");
    expect(principalOf({ username: "alice" })).toBe("alice");
    expect(principalOf({ sub: " ", username: "" })).toBeNull();
    expect(principalOf(null)).toBeNull();
  });

  it("clearing removes one person's key and the legacy key, nothing else", () => {
    localStorage.setItem(threadsStorageKey("bob"), "[]");
    localStorage.setItem(threadsStorageKey("carol"), "[]");
    localStorage.setItem("workforce-threads", "[]");
    localStorage.setItem("workforce-pins-bob:b1", "[]");
    clearWorkforceThreads("bob");
    expect(localStorage.getItem(threadsStorageKey("bob"))).toBeNull();
    expect(localStorage.getItem("workforce-threads")).toBeNull();
    expect(localStorage.getItem(threadsStorageKey("carol"))).toBe("[]");
    expect(localStorage.getItem("workforce-pins-bob:b1")).toBe("[]");
  });
});
