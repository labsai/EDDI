#!/usr/bin/env node
/**
 * Regenerates `src/lib/operator/prompt-lineage/history.txt`: a hash of every
 * line any shipped default of the operator's instructions has ever contained.
 *
 * Why: an admin who trimmed the default (6.7.0's setup-api capped the prompt at
 * 100k characters, so several did) has `promptBodyIsDefault: false`, and the
 * upgrade dialog used to treat that as "your own edits, keep them" — while the
 * text was in fact an old or shortened default whose only difference from the
 * new one was what it lacked. With this list the dialog can tell "only removes
 * lines / only keeps an earlier default's wording" (preselect the new default)
 * from "adds text the Manager never shipped" (keep it). See prompt-lineage.ts.
 *
 * How: every commit that touched system-prompt.ts is RENDERED, not grepped —
 * the stored body is what `defaultOperatorPromptBody(scope)` returned, with
 * template escapes resolved, the model catalogue built from MODEL_SUGGESTIONS
 * and sections gated on the granted endpoints. Each historical module graph is
 * loaded straight out of git (a module-loader hook serves `git show <sha>:path`,
 * TypeScript stripped by Node), so no checkout is needed. A commit whose graph
 * no longer loads is reported and skipped; it is never approximated, because
 * an over-wide list would make the dialog preselect "replace" over real edits.
 *
 * Run from ui/manager:  node scripts/gen-operator-prompt-lineage.mjs
 * Needs Node >= 23 (module.stripTypeScriptTypes) and the full git history.
 * When to run: rarely. A PR that changes the default only ADDS its own lines,
 * in a new file beside history.txt, named after its revision note
 * (prompt-lineage.test.ts fails until it does and prints the command), which keeps the list complete going forward. Re-render history only to repair the
 * list, e.g. after the render rules changed. It refuses to run on uncommitted
 * render inputs. Lines already in the file are kept: the list only grows.
 */
import { execFileSync } from "node:child_process";
import { register } from "node:module";
import { readdirSync, readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { fnv1a, normalizeLine, parseLineage, parseRetractions } from "./lib/lineage-hash.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const managerDir = path.resolve(here, "..");
const repoRoot = execFileSync("git", ["rev-parse", "--show-toplevel"], { cwd: managerDir, encoding: "utf8" }).trim();
const PROMPT = "ui/manager/src/lib/operator/system-prompt.ts";
const OUT = path.join(managerDir, "src/lib/operator/prompt-lineage/history.txt");

// --retract <hash,hash,…> --note <revision note name, without .txt>
// Writes (or extends) `prompt-lineage/<note>.txt` with a `# retracts:` header: the
// way to correct an entry of an already merged fragment, which is never edited. The
// Manager drops every retracted hash from the list. No history is rendered.
const argv = process.argv.slice(2);
const flag = (name) => (argv.includes(name) ? argv[argv.indexOf(name) + 1] : undefined);
if (argv.includes("--retract")) {
  const note = flag("--note")?.replace(/\.txt$/, "");
  const hashes = (flag("--retract") ?? "").split(/[\s,]+/).filter((h) => /^[0-9a-f]{8}$/.test(h));
  const notesDir = path.join(managerDir, "src/lib/operator/revisions");
  if (!note || hashes.length === 0 || !readdirSync(notesDir).includes(`${note}.txt`)) {
    console.error(
      "Usage: node scripts/gen-operator-prompt-lineage.mjs --retract <8-hex hash>[,…] --note <revision note name>\n" +
        "The note must already exist in src/lib/operator/revisions/ (add it first: the retraction is a change of its own).",
    );
    process.exit(1);
  }
  const file = path.join(path.dirname(OUT), `${note}.txt`);
  let existing = "";
  try {
    existing = readFileSync(file, "utf8");
  } catch {
    // a new fragment
  }
  const retracts = [...new Set([...parseRetractions(existing), ...hashes])];
  const listed = parseLineage(existing);
  writeFileSync(
    file,
    `# Lines of the default operator instructions that revision note ${note} added. Generated; see history.txt.\n` +
      `# retracts: ${retracts.join(" ")}\n${listed.length ? `${listed.join("\n")}\n` : ""}`,
  );
  console.log(`${file}: retracts ${retracts.length} hash(es)`);
  process.exit(0);
}

register(new URL("./lib/git-module-loader.mjs", import.meta.url), {
  parentURL: import.meta.url,
  data: { repoRoot },
});

// The body is rendered from more than the prompt module: the endpoint
// allow-list gates its sections and the model catalogue is built from the
// suggestions, so a default changed whenever any of these did. Every commit that
// touched one of them is rendered (a commit predating the prompt module fails to
// load and is reported, not counted).
const RENDER_INPUTS = [
  PROMPT,
  "ui/manager/src/lib/operator/tool-scopes.ts",
  "ui/manager/src/lib/model-suggestions.ts",
  "ui/manager/src/lib/llm-provider-catalog.ts",
  "ui/packages/app-kit/src/lib/model-suggestions.ts",
  "ui/packages/app-kit/src/lib/llm-provider-catalog.ts",
];

// History is rendered from commits, so a working-tree prompt not yet committed
// would not be on the list. Refuse up front instead of guessing.
const dirty = execFileSync("git", ["status", "--porcelain", "--", ...RENDER_INPUTS], {
  cwd: repoRoot,
  encoding: "utf8",
}).trim();
if (dirty) {
  console.error(`Commit these first — the lineage is rendered from committed history only:\n${dirty}`);
  process.exit(1);
}
const shas = execFileSync("git", ["log", "--format=%H", "--", ...RENDER_INPUTS], { cwd: repoRoot, encoding: "utf8" })
  .trim()
  .split("\n")
  .filter(Boolean);

const hashes = new Set();
const failed = [];
let rendered = 0;
for (const sha of shas) {
  const url = `gitsrc:///${sha}/${PROMPT}`;
  try {
    const mod = await import(url);
    const scopes = ["read_only", "read_write"];
    let any = false;
    for (const scope of scopes) {
      let body;
      if (typeof mod.defaultOperatorPromptBody === "function") body = mod.defaultOperatorPromptBody(scope);
      else if (typeof mod.DEFAULT_OPERATOR_PROMPT_BODY === "string") body = mod.DEFAULT_OPERATOR_PROMPT_BODY;
      if (typeof body !== "string") continue;
      any = true;
      for (const line of body.replace(/\r\n/g, "\n").split("\n")) {
        const normalized = normalizeLine(line);
        if (normalized) hashes.add(fnv1a(normalized));
      }
    }
    if (any) rendered++;
    else failed.push(`${sha.slice(0, 10)} (no default body export)`);
  } catch (error) {
    failed.push(`${sha.slice(0, 10)} (${String(error?.message ?? error).split("\n")[0]})`);
  }
}

// Keep every line already listed: the file only grows (a PR adds its own lines
// between full renders, and a line once shipped stays a shipped line).
const existing = readFileSync(OUT, "utf8").replace(/\r\n/g, "\n").split("\n");
const header = existing.filter((line) => line.startsWith("#"));
for (const line of existing) if (line.trim() && !line.startsWith("#")) hashes.add(line.trim());
writeFileSync(OUT, `${[...header, ...[...hashes].sort()].join("\n")}\n`);
console.log(`rendered ${rendered} of ${shas.length} commits, ${hashes.size} distinct lines`);
if (failed.length) console.log(`skipped ${failed.length}:\n  ${failed.join("\n  ")}`);
