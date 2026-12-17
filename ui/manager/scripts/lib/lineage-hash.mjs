/**
 * The line identity the operator prompt lineage is built on, shared by
 * scripts/gen-operator-prompt-lineage.mjs and scripts/check-operator-revision.mjs.
 * `normalizeLine` and `fnv1a` must stay identical to `normalizeLine` / `lineHash`
 * in src/lib/operator/prompt-lineage.ts (prompt-lineage.test.ts pins the pair).
 */

/** 32-bit FNV-1a, hex. */
export function fnv1a(text) {
  let hash = 0x811c9dc5;
  for (let i = 0; i < text.length; i++) {
    hash ^= text.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return hash.toString(16).padStart(8, "0");
}

export function normalizeLine(line) {
  return line.replace(/\s+/g, " ").trim();
}

/** The hashes of a lineage file: every non-blank line that is not a `#` comment. */
export function parseLineage(text) {
  return text
    .replace(/\r\n/g, "\n")
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => line.length > 0 && !line.startsWith("#"));
}

/**
 * The hashes a fragment retracts: `# retracts: <hash> <hash> …` header lines (any
 * number). A retraction is how a newer change corrects an older, already merged
 * file without editing it (see revisions/README.md).
 */
export function parseRetractions(text) {
  return text
    .replace(/\r\n/g, "\n")
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => /^#\s*retracts:/i.test(line))
    .flatMap((line) => line.replace(/^#\s*retracts:/i, "").trim().split(/[\s,]+/))
    .filter(Boolean);
}

/** The hashes of every non-blank line of a rendered default body. */
export function bodyHashes(body) {
  const out = new Set();
  for (const line of body.replace(/\r\n/g, "\n").split("\n")) {
    const normalized = normalizeLine(line);
    if (normalized) out.add(fnv1a(normalized));
  }
  return out;
}
