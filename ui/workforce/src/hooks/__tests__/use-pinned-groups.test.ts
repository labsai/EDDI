import { describe, it, expect, beforeEach, vi } from "vitest";
import { renderHook, act } from "@testing-library/react";
import { usePinnedGroups } from "@/hooks/use-pinned-groups";

describe("usePinnedGroups", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("Initially returns empty set", () => {
    const { result } = renderHook(() => usePinnedGroups());
    expect(result.current.pinned.size).toBe(0);
  });

  it("togglePin adds a group ID", () => {
    const { result } = renderHook(() => usePinnedGroups());
    act(() => {
      result.current.togglePin("group-1");
    });
    expect(result.current.pinned.has("group-1")).toBe(true);
    expect(result.current.pinned.size).toBe(1);
  });

  it("togglePin removes an already-pinned group ID", () => {
    const { result } = renderHook(() => usePinnedGroups());
    act(() => {
      result.current.togglePin("group-1");
    });
    expect(result.current.pinned.has("group-1")).toBe(true);
    act(() => {
      result.current.togglePin("group-1");
    });
    expect(result.current.pinned.has("group-1")).toBe(false);
    expect(result.current.pinned.size).toBe(0);
  });

  it("isPinned returns true for pinned, false for unpinned", () => {
    const { result } = renderHook(() => usePinnedGroups());
    act(() => {
      result.current.togglePin("group-1");
    });
    expect(result.current.isPinned("group-1")).toBe(true);
    expect(result.current.isPinned("group-2")).toBe(false);
  });

  it("Persists to localStorage", () => {
    const { result } = renderHook(() => usePinnedGroups());
    act(() => {
      result.current.togglePin("group-1");
    });
    
    // Check if it's in local storage
    const stored = localStorage.getItem("workforce-pinned-groups:anonymous");
    expect(stored).toBe(JSON.stringify(["group-1"]));

    // Check if another hook instance reads it
    const { result: result2 } = renderHook(() => usePinnedGroups());
    expect(result2.current.pinned.has("group-1")).toBe(true);
  });

  it("a toggle keeps what another tab stored meanwhile, and does what the pin on screen says", () => {
    const key = "workforce-pinned-groups:anonymous";
    localStorage.setItem(key, '["a"]');
    const { result } = renderHook(() => usePinnedGroups());
    localStorage.setItem(key, '["a","b"]');
    act(() => result.current.togglePin("c"));
    expect(JSON.parse(localStorage.getItem(key)!)).toEqual(["a", "b", "c"]);
    // Pinned here, already unpinned elsewhere: the click still means "unpin".
    localStorage.setItem(key, '["b","c"]');
    act(() => result.current.togglePin("a"));
    expect(JSON.parse(localStorage.getItem(key)!)).toEqual(["b", "c"]);
  });

  it("shows what another tab pinned", () => {
    const { result } = renderHook(() => usePinnedGroups());
    localStorage.setItem("workforce-pinned-groups:anonymous", '["b"]');
    act(() => void window.dispatchEvent(new StorageEvent("storage", { key: "workforce-pinned-groups:anonymous" })));
    expect(result.current.isPinned("b")).toBe(true);
  });

  it("still pins on screen when the browser stores nothing", () => {
    const { result } = renderHook(() => usePinnedGroups());
    const full = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("full", "QuotaExceededError");
    });
    act(() => result.current.togglePin("a"));
    act(() => result.current.togglePin("b"));
    act(() => result.current.togglePin("a"));
    full.mockRestore();
    expect([...result.current.pinned]).toEqual(["b"]);
    // Stored with the next change that succeeds, on top of what another tab did meanwhile.
    localStorage.setItem("workforce-pinned-groups:anonymous", '["other"]');
    act(() => result.current.togglePin("c"));
    expect(JSON.parse(localStorage.getItem("workforce-pinned-groups:anonymous")!)).toEqual(["other", "b", "c"]);
    expect([...result.current.pinned]).toEqual(["other", "b", "c"]);
  });

  it("Handles corrupt localStorage gracefully", () => {
    localStorage.setItem("workforce-pinned-groups:anonymous", "invalid json");
    const { result } = renderHook(() => usePinnedGroups());
    expect(result.current.pinned.size).toBe(0);
  });
});
