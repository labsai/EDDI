import type { ReactNode } from "react";

/** `${vault:…}` and its siblings, as they appear inside a translated sentence. */
const REFERENCE = /(\$\{(?:vault|vars|caller|connection|eddivault):[^}]*\})/;

/**
 * A translated sentence with every configuration reference in it isolated as
 * left-to-right. In a right-to-left language the bidi algorithm otherwise
 * reorders the `$`, braces and colon, so `${vault:key}` reads as something the
 * engine would not resolve. The sentence stays one translation: it is split only
 * at render time, and returned untouched when it names no reference.
 */
export function isolateReferences(text: string): ReactNode {
  const parts = text.split(REFERENCE);
  if (parts.length === 1) return text;
  // The capturing group puts the references at the odd indices.
  return parts.map((part, i) => (i % 2 === 1 ? <bdi key={i} dir="ltr">{part}</bdi> : part));
}
