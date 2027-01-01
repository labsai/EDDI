import { create } from "zustand";
import { onSessionPrincipal, readPersonal, RECENT_PAGES_KEY, writePersonal } from "@eddi/app-kit/lib/personal-storage";
import { onSignOut } from "@eddi/app-kit/lib/session-events";

// ==================== Types ====================

interface CommandPaletteState {
  isOpen: boolean;
  recentPages: Array<{ path: string; label: string }>;

  // Actions
  open: () => void;
  close: () => void;
  toggle: () => void;
  addRecentPage: (path: string, label: string) => void;
}

// ==================== Helpers ====================

const MAX_RECENT = 5;

function loadRecent(): Array<{ path: string; label: string }> {
  try {
    const raw = readPersonal(RECENT_PAGES_KEY);
    if (raw) return JSON.parse(raw);
  } catch {
    /* noop */
  }
  return [];
}

function saveRecent(pages: Array<{ path: string; label: string }>) {
  try {
    writePersonal(RECENT_PAGES_KEY, JSON.stringify(pages));
  } catch {
    /* noop */
  }
}

// ==================== Store ====================

export const useCommandPalette = create<CommandPaletteState>((set) => ({
  isOpen: false,
  recentPages: loadRecent(),

  open: () => set({ isOpen: true }),
  close: () => set({ isOpen: false }),
  toggle: () => set((s) => ({ isOpen: !s.isOpen })),

  addRecentPage: (path, label) =>
    set((s) => {
      const filtered = s.recentPages.filter((p) => p.path !== path);
      const updated = [{ path, label }, ...filtered].slice(0, MAX_RECENT);
      saveRecent(updated);
      return { recentPages: updated };
    }),
}));

// The store is created when the app loads, before anybody is signed in: the
// list is the signed-in person's own, so it is read once they are known.
onSessionPrincipal(() => useCommandPalette.setState({ recentPages: loadRecent() }));
onSignOut(() => useCommandPalette.setState({ recentPages: [] }));
