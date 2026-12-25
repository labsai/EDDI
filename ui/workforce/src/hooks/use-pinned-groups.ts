import { useState, useCallback } from "react";
import { readPersonal, writePersonal } from "@eddi/app-kit/lib/personal-storage";

/** Kept per person and across sign-out. */
const STORAGE_KEY = "workforce-pinned-groups";

function readPinned(): Set<string> {
  try {
    const raw = readPersonal(STORAGE_KEY);
    return new Set(raw ? JSON.parse(raw) : []);
  } catch {
    return new Set();
  }
}

function writePinned(pinned: Set<string>) {
  try {
    writePersonal(STORAGE_KEY, JSON.stringify([...pinned]));
  } catch {
    // localStorage may be full or unavailable
  }
}

export function usePinnedGroups() {
  const [pinned, setPinned] = useState<Set<string>>(readPinned);

  const togglePin = useCallback((groupId: string) => {
    setPinned((prev) => {
      const next = new Set(prev);
      if (next.has(groupId)) {
        next.delete(groupId);
      } else {
        next.add(groupId);
      }
      writePinned(next);
      return next;
    });
  }, []);

  const isPinned = useCallback(
    (groupId: string) => pinned.has(groupId),
    [pinned],
  );

  return { pinned, togglePin, isPinned };
}
