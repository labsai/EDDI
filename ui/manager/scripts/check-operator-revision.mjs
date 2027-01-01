#!/usr/bin/env node
/**
 * Fails when a change to what operator provisioning builds arrives without a
 * revision note — the check that keeps the operator revision honest.
 *
 * The revision is `baseRevision` plus the number of notes in
 * `src/lib/operator/revisions/` (see its README). A pull request that changes the
 * prompt, the allow-list or the gate must add one, or no existing operator is ever
 * told to upgrade. This used to be a vitest test comparing a stored fingerprint;
 * the stored value was the line every open operator PR edited, so they all
 * conflicted. Comparing the PR's head with its base needs nothing stored.
 *
 * How: `operatorProvisioningSource()` is rendered at both commits straight out of
 * git (the module loader the lineage generator uses), and the notes are counted
 * with `git ls-tree`. Committed state only — run it after committing.
 *
 * Prompt-lineage fragments get the same treatment (see the notes README): a fragment must be named after a note added in the same
 * range, a merged fragment is never edited, and — on a pull request — every line
 * hash of an added fragment must be a line of the default the PR leaves, so
 * wording abandoned between two regenerations cannot stay on the list.
 *
 * A fragment may also retract earlier hashes (`# retracts: <hash> …`), the one way to
 * correct an entry of a merged file; it is accepted only in a fragment added by the
 * change (a merged fragment cannot be edited, so it cannot gain one), and may not
 * retract a line of the default the change leaves.
 *
 * Run from ui/manager:  node scripts/check-operator-revision.mjs [base-ref] [head-ref] [--integrated]
 *   base-ref defaults to the merge-base of HEAD and origin/main; head-ref to HEAD.
 *   --integrated: the range is what a merge queue entry or a push to main added
 *   (possibly several PRs); the per-PR fragment staleness test is skipped there,
 *   because a later PR in the range may legitimately have removed a fragment's line.
 * Needs Node >= 23 (module.stripTypeScriptTypes) and history back to the base.
 */
import { execFileSync } from "node:child_process";
import { register } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { bodyHashes, parseLineage, parseRetractions } from "./lib/lineage-hash.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const managerDir = path.resolve(here, "..");
const repoRoot = execFileSync("git", ["rev-parse", "--show-toplevel"], { cwd: managerDir, encoding: "utf8" }).trim();
// From the repository root: ls-tree run in a subdirectory lists only that subdirectory.
const git = (...args) =>
  execFileSync("git", args, { cwd: repoRoot, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

const OPERATOR_DIR = "ui/manager/src/lib/operator";
const NOTES_DIR = `${OPERATOR_DIR}/revisions`;
const BASE_FILE = `${OPERATOR_DIR}/operator-revision.json`;
// The module the source lives in now, and where it lived before it was split out
// (a base older than the split still renders, through the old module).
const LINEAGE_DIR = `${OPERATOR_DIR}/prompt-lineage`;
const PROMPT_MODULE = `${OPERATOR_DIR}/system-prompt.ts`;
const SOURCE_MODULES = [`${OPERATOR_DIR}/provisioning-source.ts`, `${OPERATOR_DIR}/operator-revision.ts`];

const args = process.argv.slice(2);
const integrated = args.includes("--integrated");
const refs = args.filter((arg) => !arg.startsWith("--"));
const head = git("rev-parse", refs[1] ?? "HEAD");
const base = refs[0] ? git("rev-parse", refs[0]) : git("merge-base", head, "origin/main");

register(new URL("./lib/git-module-loader.mjs", import.meta.url), {
  parentURL: import.meta.url,
  data: { repoRoot },
});

/** Same rule as `isRevisionNote` in operator-revision.ts and the Maven fileset. */
function notesAt(sha) {
  // -z: unquoted names (core.quotePath would quote a non-ASCII one and hide its
  // extension). Blobs only, so a directory called x.txt is not a note.
  const entries = git("ls-tree", "-z", `${sha}:${NOTES_DIR}`).split("\0").filter(Boolean);
  return entries
    .map((entry) => entry.split("\t"))
    .filter(([meta, name]) => meta.split(" ")[1] === "blob" && name.endsWith(".txt"))
    .map(([, name]) => name);
}

function safeNotesAt(sha) {
  try {
    return notesAt(sha);
  } catch {
    return []; // the directory does not exist at this commit
  }
}

/** name -> blob id of every per-note lineage fragment (everything but history.txt). */
function fragmentsAt(sha) {
  let listing;
  try {
    listing = git("ls-tree", "-z", `${sha}:${LINEAGE_DIR}`);
  } catch {
    return new Map(); // the directory does not exist at this commit
  }
  const out = new Map();
  for (const entry of listing.split("\0").filter(Boolean)) {
    const [meta, name] = entry.split("\t");
    const [, type, oid] = meta.split(" ");
    if (type === "blob" && name.endsWith(".txt") && name !== "history.txt") out.set(name, oid);
  }
  return out;
}

function hasFile(sha, file) {
  try {
    git("cat-file", "-e", `${sha}:${file}`);
    return true;
  } catch {
    return false;
  }
}

async function sourceAt(sha) {
  const errors = [];
  for (const file of SOURCE_MODULES) {
    if (!hasFile(sha, file)) continue;
    try {
      const mod = await import(`gitsrc:///${sha}/${file}`);
      if (typeof mod.operatorProvisioningSource === "function") return mod.operatorProvisioningSource();
      errors.push(`${file}: no operatorProvisioningSource export`);
    } catch (error) {
      errors.push(`${file}: ${String(error?.message ?? error).split("\n")[0]}`);
    }
  }
  throw new Error(`cannot render the provisioning source at ${sha.slice(0, 10)}:\n  ${errors.join("\n  ")}`);
}

const baseNotes = safeNotesAt(base);
const headNotes = safeNotesAt(head);
const removed = baseNotes.filter((n) => !headNotes.includes(n));
const added = headNotes.filter((n) => !baseNotes.includes(n));

let failed = false;
if (removed.length) {
  failed = true;
  console.error(
    `Revision notes were removed or renamed: ${removed.join(", ")}.\n` +
      "The operator revision is a count of these files, so removing one lowers it and no operator is told anything. " +
      "Restore them; a revert of an operator change adds a note of its own.",
  );
}

// The base is frozen: editing it is the old habit ("bump the revision"), and it
// brings back the one line every operator PR fought over. A base written before
// notes existed (no baseRevision) is the one PR that introduced them.
const baseRevisionAt = (sha) => {
  try {
    return JSON.parse(git("show", `${sha}:${BASE_FILE}`)).baseRevision;
  } catch {
    return undefined;
  }
};
const [baseBefore, baseAfter] = [baseRevisionAt(base), baseRevisionAt(head)];
if (baseBefore !== undefined && baseAfter !== baseBefore) {
  failed = true;
  console.error(
    `${BASE_FILE} changed baseRevision from ${baseBefore} to ${baseAfter}. Leave it alone: ` +
      `the revision goes up by adding a note under ${NOTES_DIR}/ (see its README).`,
  );
}

const after = await sourceAt(head);
let before;
let compared = true;
try {
  before = await sourceAt(base);
} catch (error) {
  // A base older than provisioning-source.ts renders only through the old
  // operator-revision.ts, whose imports reach the browser API client. That is
  // the one PR that introduced this check; after it, every base has the module.
  if (safeNotesAt(base).length === 0 && !hasFile(base, SOURCE_MODULES[0])) {
    console.warn(`The base predates ${SOURCE_MODULES[0]}; the provisioning source cannot be compared.\n${error.message}`);
    before = after;
    compared = false;
  } else {
    throw error;
  }
}
const changed = before !== after;
if (changed && added.length === 0) {
  failed = true;
  console.error(
    "This change alters what operator provisioning builds (the prompt, the endpoint allow-list or the approval gate), " +
      "but adds no revision note, so no existing operator would be told to upgrade.\n" +
      `Add one file: ${NOTES_DIR}/YYYY-MM-DD-<slug>.txt, saying in a line what an operator gains by upgrading ` +
      `(see ${NOTES_DIR}/README.md). Do not edit operator-revision.json.`,
  );
}

// Lineage fragments: provenance. Each is the lines ONE change added to the default,
// written by `UPDATE_OPERATOR_LINEAGE=<note> npx vitest run …`, named after that
// change's revision note. Anything else is of unknown origin.
const baseFragments = fragmentsAt(base);
const headFragments = fragmentsAt(head);
const addedNoteStems = added.map((name) => name.replace(/\.txt$/, ""));
const fragmentProblems = [];
for (const [name, oid] of headFragments) {
  const known = baseFragments.get(name);
  if (known === oid) continue;
  if (known !== undefined) {
    fragmentProblems.push(`${name} was edited after it was merged; a merged fragment is never changed (add a note and a new fragment).`);
    continue;
  }
  const stem = name.replace(/\.txt$/, "");
  if (!addedNoteStems.includes(stem)) {
    fragmentProblems.push(`${name} is not named after a revision note added in this change (${NOTES_DIR}/${stem}.txt).`);
  }
}
for (const name of baseFragments.keys()) {
  if (!headFragments.has(name)) fragmentProblems.push(`${name} was removed; a merged fragment is never deleted.`);
}
const addedFragments = [...headFragments.keys()].filter((name) => !baseFragments.has(name));
if (!integrated && addedFragments.length > 0 && !fragmentProblems.length) {
  let defaults;
  try {
    const mod = await import(`gitsrc:///${head}/${PROMPT_MODULE}`);
    defaults = new Set(["read_only", "read_write"].flatMap((scope) => [...bodyHashes(mod.defaultOperatorPromptBody(scope))]));
  } catch (error) {
    fragmentProblems.push(`cannot render the default prompt at ${head.slice(0, 10)} to check the fragments: ${String(error?.message ?? error).split("\n")[0]}`);
  }
  if (defaults) {
    for (const name of addedFragments) {
      const hashes = parseLineage(git("show", `${head}:${LINEAGE_DIR}/${name}`));
      const retracted = parseRetractions(git("show", `${head}:${LINEAGE_DIR}/${name}`));
      const live = retracted.filter((hash) => defaults.has(hash));
      if (live.length) {
        fragmentProblems.push(`${name} retracts ${live.length} hash(es) that are lines of the default this change leaves (${live.slice(0, 3).join(", ")}): a current line cannot be retracted.`);
      }
      const stale = hashes.filter((hash) => !defaults.has(hash));
      if (stale.length) {
        fragmentProblems.push(
          `${name} lists ${stale.length} line hash(es) that are in no default this change leaves (${stale.slice(0, 3).join(", ")}${stale.length > 3 ? ", …" : ""}): ` +
            "wording abandoned between two regenerations. Rewrite it: UPDATE_OPERATOR_LINEAGE=<note name> npx vitest run src/lib/operator/__tests__/prompt-lineage.test.ts",
        );
      }
    }
  }
}
if (fragmentProblems.length) {
  failed = true;
  console.error(`Prompt-lineage fragments of unknown provenance:\n  ${fragmentProblems.join("\n  ")}`);
}

const summary =
  `base ${base.slice(0, 10)} → head ${head.slice(0, 10)}: provisioning ${compared ? (changed ? "changed" : "unchanged") : "not compared"}, ` +
  `${added.length} note(s) added${added.length ? ` (${added.join(", ")})` : ""}, revision ${headNotes.length >= baseNotes.length ? "+" : ""}${headNotes.length - baseNotes.length}`;
if (failed) {
  console.error(summary);
  process.exit(1);
}
console.log(summary);
