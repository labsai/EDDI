/** Whose entry in browser storage is read, on a browser that several people use. */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act } from "@testing-library/react";
import { getAuthConfig } from "@eddi/app-kit/lib/auth-config";
import {
  clearPersonalActivity,
  personalKey,
  PINNED_TEAMS_KEY,
  readPersonal,
  readUnowned,
  RECENT_AGENTS_KEY,
  RECENT_PAGES_KEY,
  removeUnowned,
  SAVED_TEMPLATES_KEY,
  setSessionPrincipal,
  writePersonal,
} from "@eddi/app-kit/lib/personal-storage";
import { useCommandPalette } from "@/hooks/use-command-palette";

vi.mock("@eddi/app-kit/lib/auth-config", async (original) => ({
  ...(await original<typeof import("@eddi/app-kit/lib/auth-config")>()),
  getAuthConfig: vi.fn(),
}));

const auth = (method: "none" | "keycloak") =>
  vi.mocked(getAuthConfig).mockReturnValue({ method } as ReturnType<typeof getAuthConfig>);

const BASE = "workforce-templates";

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  auth("keycloak");
});
afterEach(() => setSessionPrincipal(null));

describe("personal entries", () => {
  it("are read by the person who wrote them only, and are there again when they return", () => {
    setSessionPrincipal("alice");
    writePersonal(BASE, "alice's");
    setSessionPrincipal("bob");
    expect(readPersonal(BASE)).toBeNull();
    writePersonal(BASE, "bob's");
    setSessionPrincipal("alice");
    expect(readPersonal(BASE)).toBe("alice's");
  });

  it("are neither read nor written while nobody is known", () => {
    expect(personalKey(BASE)).toBeNull();
    writePersonal(BASE, "x");
    expect(localStorage).toHaveLength(0);
    expect(readPersonal(BASE)).toBeNull();
  });

  it.each([RECENT_PAGES_KEY, RECENT_AGENTS_KEY, "eddi.workspace.space"])("%s without an owner is removed, not given to whoever signs in first", (base) => {
    localStorage.setItem(base, "somebody's");
    setSessionPrincipal("alice");
    expect(readPersonal(base)).toBeNull();
    expect(readUnowned(base)).toBeNull();
    expect(localStorage.getItem(base)).toBeNull();
  });

  describe("where authentication is off", () => {
    beforeEach(() => auth("none"));
    const read = (base: string) => JSON.parse(readPersonal(base) ?? "null") as unknown;

    it("what an older tab saves later is added by item, and the entry under the new name wins", () => {
      writePersonal(SAVED_TEMPLATES_KEY, JSON.stringify([{ id: "a", name: "new" }]));
      localStorage.setItem(SAVED_TEMPLATES_KEY, JSON.stringify([{ id: "a", name: "old" }, { id: "b", name: "late" }]));
      expect(read(SAVED_TEMPLATES_KEY)).toEqual([{ id: "a", name: "new" }, { id: "b", name: "late" }]);
      expect(localStorage.getItem(SAVED_TEMPLATES_KEY)).toBeNull();

      writePersonal(PINNED_TEAMS_KEY, '["g1"]');
      localStorage.setItem(PINNED_TEAMS_KEY, '["g2","g1"]');
      expect(read(PINNED_TEAMS_KEY)).toEqual(["g1", "g2"]);
    });

    it("an older entry stays where it is when it cannot be read or stored", () => {
      writePersonal(PINNED_TEAMS_KEY, '["g1"]');
      localStorage.setItem(PINNED_TEAMS_KEY, "{broken");
      expect(read(PINNED_TEAMS_KEY)).toEqual(["g1"]);
      expect(localStorage.getItem(PINNED_TEAMS_KEY)).toBe("{broken");

      localStorage.setItem(PINNED_TEAMS_KEY, '["g2"]');
      const full = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
        throw new DOMException("full", "QuotaExceededError");
      });
      expect(read(PINNED_TEAMS_KEY)).toEqual(["g1", "g2"]);
      full.mockRestore();
      expect(localStorage.getItem(PINNED_TEAMS_KEY)).toBe('["g2"]');
    });
  });

  it.each([SAVED_TEMPLATES_KEY, PINNED_TEAMS_KEY])("%s without an owner stays, unread, until it is claimed or refused", (base) => {
    localStorage.setItem(base, "somebody's");
    expect(readUnowned(base)).toBeNull(); // nobody is known yet
    setSessionPrincipal("alice");
    expect(readPersonal(base)).toBeNull();
    expect(readUnowned(base)).toBe("somebody's");
    writePersonal(base, "alice's");
    expect(readPersonal(base)).toBe("alice's");
    clearPersonalActivity();
    expect(localStorage.getItem(base)).toBe("somebody's");
    removeUnowned(base);
    expect(localStorage.getItem(base)).toBeNull();
    expect(readPersonal(base)).toBe("alice's");
  });

  it("an entry without an owner is kept where authentication is off", () => {
    auth("none");
    localStorage.setItem(BASE, '["mine"]');
    expect(readPersonal(BASE)).toBe('["mine"]');
    expect(localStorage.getItem(BASE)).toBeNull();
    expect(readPersonal(BASE)).toBe('["mine"]');
  });
});

describe("a tab another person used before", () => {
  it("loses that person's pointers, and keeps them for the same person", () => {
    setSessionPrincipal("alice");
    sessionStorage.setItem("eddi.operator.conversationId", "c1");
    sessionStorage.setItem("other", "stays");
    setSessionPrincipal("alice");
    expect(sessionStorage.getItem("eddi.operator.conversationId")).toBe("c1");
    setSessionPrincipal("bob");
    expect(sessionStorage.getItem("eddi.operator.conversationId")).toBeNull();
    expect(sessionStorage.getItem("other")).toBe("stays");
  });
});

describe("clearPersonalActivity", () => {
  it("removes the traces of use and keeps work and preferences", () => {
    setSessionPrincipal("alice");
    writePersonal(RECENT_PAGES_KEY, "[]");
    writePersonal(RECENT_AGENTS_KEY, "{}");
    localStorage.setItem(RECENT_PAGES_KEY, "[]");
    writePersonal(BASE, "[]");
    writePersonal("workforce-pinned-groups", "[]");
    writePersonal("eddi.workspace.space", "s1");
    localStorage.setItem("eddi-theme", "dark");
    sessionStorage.setItem("eddi.emailSelfTest.1", "x");
    clearPersonalActivity();
    expect(Object.keys(localStorage).sort()).toEqual(
      ["eddi-theme", "eddi.workspace.space:alice", "workforce-pinned-groups:alice", "workforce-templates:alice"].sort(),
    );
    expect(sessionStorage).toHaveLength(0);
  });
});

describe("recently opened pages", () => {
  it("belong to the signed-in person", () => {
    act(() => setSessionPrincipal("alice"));
    act(() => useCommandPalette.getState().addRecentPage("/manage/agents/a1", "Payroll"));
    act(() => setSessionPrincipal("bob"));
    expect(useCommandPalette.getState().recentPages).toEqual([]);
    act(() => setSessionPrincipal("alice"));
    expect(useCommandPalette.getState().recentPages).toEqual([{ path: "/manage/agents/a1", label: "Payroll" }]);
  });
});
