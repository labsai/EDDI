import { useCallback, useState } from "react";

/** A boolean the browser remembers, such as whether a section is open. */
export function useStoredFlag(key: string, fallback: boolean): [boolean, () => void] {
  const [value, setValue] = useState(() => {
    try {
      const stored = localStorage.getItem(key);
      return stored === null ? fallback : stored === "true";
    } catch {
      return fallback;
    }
  });

  const toggle = useCallback(() => {
    setValue((prev) => {
      try {
        localStorage.setItem(key, String(!prev));
      } catch {
        // Storage unavailable: the choice lasts until reload.
      }
      return !prev;
    });
  }, [key]);

  return [value, toggle];
}
