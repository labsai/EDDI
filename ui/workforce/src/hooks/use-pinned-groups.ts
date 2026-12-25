import { useState, useCallback, useEffect } from "react";
import { onOlderWorkAdded, readPinned, writePinned } from "@/lib/saved-work";

function store(pinned: Set<string>) {
  try {
    writePinned(pinned);
  } catch {
    // localStorage may be full or unavailable
  }
}

/** Kept per person and across sign-out. */
export function usePinnedGroups() {
  const [pinned, setPinned] = useState<Set<string>>(readPinned);

  useEffect(() => onOlderWorkAdded(() => setPinned(readPinned())), []);

  const togglePin = useCallback((groupId: string) => {
    setPinned((prev) => {
      const next = new Set(prev);
      if (next.has(groupId)) {
        next.delete(groupId);
      } else {
        next.add(groupId);
      }
      store(next);
      return next;
    });
  }, []);

  const isPinned = useCallback(
    (groupId: string) => pinned.has(groupId),
    [pinned],
  );

  return { pinned, togglePin, isPinned };
}
