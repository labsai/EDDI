import { createContext } from "react";

/**
 * Lets a container that groups sections decide how the section directly inside
 * it behaves, without that section's component having to pass props through.
 * A section reads it once and clears it for its own children.
 */
export interface EditorSectionOverrides {
  /** Replaces the section's own `defaultOpen`. */
  defaultOpen?: boolean;
  /** Shows the content whatever the user's toggle says (a search match). */
  forceOpen?: boolean;
  /** Keeps content mounted, hidden, once it was shown, so typed drafts survive collapsing. */
  keepMounted?: boolean;
}

export const EditorSectionOverridesContext = createContext<EditorSectionOverrides | null>(null);
