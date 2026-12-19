import { readdirSync, readFileSync } from "node:fs";

/**
 * The revision this Manager provisions: `baseRevision` plus the `.txt` notes in
 * `src/lib/operator/revisions/` (see its README). Computed from the files rather
 * than through operator-revision.ts, whose imports pull in the browser API client
 * and whose `import.meta.glob` exists only under Vite.
 */
export function readOperatorRevision(): number {
  const dir = new URL("../../src/lib/operator/", import.meta.url);
  const { baseRevision } = JSON.parse(readFileSync(new URL("operator-revision.json", dir), "utf8")) as {
    baseRevision: number;
  };
  const notes = readdirSync(new URL("revisions/", dir), { withFileTypes: true }).filter(
    (entry) => entry.isFile() && entry.name.endsWith(".txt"),
  );
  return baseRevision + notes.length;
}
