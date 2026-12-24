// The Vitest setup both signed-in apps share (the first of their two
// `setupFiles`): matchers, the mocked Keycloak and Monaco, the jsdom gaps, and
// the MSW server's lifecycle over the mock API in ./mocks. Each app's own
// `src/test/setup.ts` runs after it and loads that app's i18n.
import "@testing-library/jest-dom/vitest";
import { cleanup } from "@testing-library/react";
import { configure } from "@testing-library/react";
import { afterEach, beforeAll, afterAll, vi } from "vitest";
import { server } from "./mocks/server";
import { resetBrandingMockState, resetConversationPatches, resetSecretsMockState } from "./mocks/handlers";
import { resetRatingStore } from "./mocks/rating-handlers";
import { resetAlertStore } from "./mocks/alert-handlers";
import { drainToasts } from "./drain-toasts";
import { resetAttachmentLimits } from "@eddi/core";

// Increase default waitFor timeout to handle parallel test load. The suite is
// large (~3.7k tests) and page tests do async data loading; under full-parallel
// CPU saturation a 5s waitFor can still flake even though every test passes in
// isolation, so give it more headroom (passing assertions still resolve instantly).
configure({ asyncUtilTimeout: 10_000 });

// Mock keycloak-js globally so auth-provider doesn't try to connect
vi.mock("keycloak-js", () => ({
  default: class MockKeycloak {
    authenticated = false;
    token = "";
    tokenParsed = {};
    onTokenExpired: (() => void) | null = null;
    init() {
      return Promise.resolve(false);
    }
    login() {
      return Promise.resolve();
    }
    logout() {
      return Promise.resolve();
    }
    updateToken() {
      return Promise.resolve(false);
    }
    loadUserProfile() {
      return Promise.resolve({});
    }
  },
}));

// Neutralise the Monaco bootstrap globally.
//
// The four editor components import `lib/monaco-setup` for its side effect, so
// that `loader.config({ monaco })` has run before <Editor> mounts and Monaco is
// never fetched from the jsDelivr CDN. In tests that side effect is both
// unnecessary and impossible: `@monaco-editor/react` is mocked, and the real
// `monaco-editor` package ships raw `.css` and `?worker` imports that Node
// cannot load — which is exactly why `vitest.config.ts` externalises it.
//
// A factory mock is what keeps the real module from being evaluated at all; an
// automock would still resolve and import it to introspect its shape.
vi.mock("@eddi/app-kit/lib/monaco-setup", () => ({}));

// Mock window.matchMedia for theme-provider (JSDOM doesn't implement it)
Object.defineProperty(window, "matchMedia", {
  writable: true,
  value: (query: string) => ({
    matches: query === "(prefers-color-scheme: dark)",
    media: query,
    onchange: null,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: () => {},
    removeEventListener: () => {},
    dispatchEvent: () => false,
  }),
});

// jsdom doesn't implement URL.revokeObjectURL; provide a no-op so attachment
// preview cleanup (revoke on unmount / message clear) never throws in tests.
if (typeof URL.revokeObjectURL !== "function") {
  URL.revokeObjectURL = () => {};
}

// Start MSW server before all tests
beforeAll(() => server.listen({ onUnhandledRequest: "error" }));

// Reset handlers after each test
afterEach(async () => {
  // Before cleanup(): sonner's timers must finish while its Toaster is mounted.
  // See drain-toasts.ts.
  await drainToasts();
  cleanup();
  localStorage.clear();
  server.resetHandlers();
  // Handlers that hold module state are not reset by resetHandlers().
  resetSecretsMockState();
  resetBrandingMockState();
  resetConversationPatches();
  resetRatingStore();
  resetAlertStore();
  // What one test's server allowed must not reach the next.
  resetAttachmentLimits();
});

// Clean up after all tests
afterAll(() => server.close());
