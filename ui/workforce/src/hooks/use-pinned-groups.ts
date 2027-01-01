import { useState, useCallback, useEffect } from "react";
import { changePinned, onSavedWorkChanged, readPinned } from "@/lib/saved-work";

/** Kept per person and across sign-out. */
export function usePinnedGroups() {
  const [pinned, setPinned] = useState<Set<string>>(readPinned);

  useEffect(() => onSavedWorkChanged(() => setPinned(readPinned())), []);

  const togglePin = useCallback(
    (groupId: string) => {
      // What the click means is decided by the pin on screen.
      const unpin = pinned.has(groupId);
      setPinned(
        changePinned(pinned, (list) =>
          unpin ? new Set([...list].filter((id) => id !== groupId)) : new Set([...list, groupId]),
        ),
      );
    },
    [pinned],
  );

  const isPinned = useCallback(
    (groupId: string) => pinned.has(groupId),
    [pinned],
  );

  return { pinned, togglePin, isPinned };
}
