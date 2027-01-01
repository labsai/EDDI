import { readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, it, expect } from "vitest";
import { classifyInstructions, lineHash, normalizeLine, parseLineage, parseRetractions, shippedHashes } from "../prompt-lineage";
import { defaultOperatorPromptBody } from "../system-prompt";

/**
 * The line-by-line test the upgrade dialog uses to decide whether stored
 * instructions are the admin's own text or only a trimmed or older default.
 */

/** Lines from a real earlier shipped default (rendered) that today's no longer contains. */
const OLDER_DEFAULT_LINES = [
  "deployment lists nothing. With workspaces enforced, `published` and",
  "switch in the agent's page or the group's panel in the manager.",
  "not_allowed, rate_limited} and eddi_email_ledger_pending.",
];

const NEW_DEFAULT = "Line one.\nLine two.\n\nLine three.";

describe("classifyInstructions", () => {
  it("an identical body adds nothing", () => {
    expect(classifyInstructions(NEW_DEFAULT, NEW_DEFAULT, new Set()).lineage).toBe("only-removes");
  });

  it("a body that only drops lines is 'only-removes', with the missing lines counted", () => {
    const report = classifyInstructions("Line one.\nLine three.", NEW_DEFAULT, new Set());
    expect(report).toEqual({ lineage: "only-removes", foreignLines: 0, olderDefaultLines: 0, missingLines: 1 });
  });

  it("reordered and re-indented lines are still the default's", () => {
    expect(classifyInstructions("   Line three.\nLine   one.", NEW_DEFAULT, new Set()).lineage).toBe("only-removes");
  });

  it("a line from an earlier shipped default is 'older-default'", () => {
    const shipped = new Set([lineHash(normalizeLine("An earlier default's sentence."))]);
    const report = classifyInstructions("Line one.\nAn earlier default's sentence.", NEW_DEFAULT, shipped);
    expect(report.lineage).toBe("older-default");
    expect(report.olderDefaultLines).toBe(1);
  });

  it("any line in no shipped default makes it 'edited' — however short", () => {
    const shipped = new Set([lineHash("An earlier default's sentence.")]);
    expect(classifyInstructions("Line one.\nAn earlier default's sentence.\nBe brief.", NEW_DEFAULT, shipped).lineage).toBe(
      "edited",
    );
    expect(classifyInstructions("Line one.\nok", NEW_DEFAULT, shipped).foreignLines).toBe(1);
  });

  it("blank lines are not additions", () => {
    expect(classifyInstructions("\n\nLine one.\n   \n", NEW_DEFAULT, new Set()).lineage).toBe("only-removes");
  });
});

describe("the generated shipped-default line list", () => {
  it.each(["read_only", "read_write"] as const)(
    "recognises a trimmed %s default as only removing lines",
    (scope) => {
      const trimmed = defaultOperatorPromptBody(scope)
        .split("\n")
        .filter((_, i) => i % 2 === 0)
        .join("\n");
      expect(classifyInstructions(trimmed, defaultOperatorPromptBody(scope)).lineage).toBe("only-removes");
    },
  );

  it("knows the wording of earlier rendered defaults", () => {
    const body = `${OLDER_DEFAULT_LINES.join("\n")}\n${defaultOperatorPromptBody("read_write")}`;
    const report = classifyInstructions(body, defaultOperatorPromptBody("read_write"));
    expect(report.lineage).toBe("older-default");
    expect(report.olderDefaultLines).toBe(OLDER_DEFAULT_LINES.length);
  });

  it("does not mistake an admin's line for a shipped one", () => {
    const body = `${defaultOperatorPromptBody("read_write")}\nAlways answer in French.`;
    expect(classifyInstructions(body, defaultOperatorPromptBody("read_write")).lineage).toBe("edited");
  });

  const lineageDir = resolve(__dirname, "../prompt-lineage");
  const notesDir = resolve(__dirname, "../revisions");
  const fragmentNames = () => readdirSync(lineageDir).filter((n) => n.endsWith(".txt") && n !== "history.txt");
  const hashesOf = (names: string[]) =>
    shippedHashes(Object.fromEntries(names.map((name) => [name, readFileSync(resolve(lineageDir, name), "utf8")])));

  /** Hashes of today's default lines (both scopes) that are not in `known`. */
  const missingFrom = (known: Set<string>) => {
    const missing = new Set<string>();
    for (const scope of ["read_only", "read_write"] as const) {
      for (const line of defaultOperatorPromptBody(scope).replace(/\r\n/g, "\n").split("\n")) {
        const normalized = normalizeLine(line);
        if (normalized && !known.has(lineHash(normalized))) missing.add(lineHash(normalized));
      }
    }
    return missing;
  };

  it("holds every line of today's default, so the next change leaves it behind as an older default", () => {
    // The list must contain a default BEFORE that default is replaced: once a later
    // change removes a line, an operator provisioned now would have its untouched
    // text read as the admin's edits. Requiring today's lines in the same PR that
    // writes them keeps the list complete without regenerating it from history, and
    // without a counter every open operator PR would edit (the old throughRevision).
    //
    // UPDATE_OPERATOR_LINEAGE=<note name> writes the missing lines to
    // prompt-lineage/<note name>.txt: the fragment is named after the revision note
    // of the change that added them, which is its provenance, and it is REWRITTEN,
    // never appended to, so wording abandoned between two runs does not stay on the
    // list (the shipped-default list must hold only lines some default had).
    const update = process.env.UPDATE_OPERATOR_LINEAGE;
    if (update) {
      const stem = update.replace(/\.txt$/, "");
      const notes = readdirSync(notesDir).filter((n) => n.endsWith(".txt"));
      if (!notes.includes(`${stem}.txt`)) {
        throw new Error(
          `UPDATE_OPERATOR_LINEAGE must name this change's revision note (a file in src/lib/operator/revisions/, without .txt); got "${update}". ` +
            `Notes: ${notes.map((n) => n.replace(/\.txt$/, "")).join(", ")}`,
        );
      }
      const own = `${stem}.txt`;
      const others = hashesOf(fragmentNames().filter((n) => n !== own).concat("history.txt"));
      const hashes = [...missingFrom(others)].sort();
      // Retractions are written by hand or by `gen-operator-prompt-lineage.mjs --retract`;
      // a rewrite keeps the ones this fragment already has.
      let retracts: string[] = [];
      try {
        retracts = parseRetractions(readFileSync(resolve(lineageDir, own), "utf8"));
      } catch {
        // no fragment yet
      }
      if (hashes.length === 0 && retracts.length === 0) {
        rmSync(resolve(lineageDir, own), { force: true });
      } else {
        writeFileSync(
          resolve(lineageDir, own),
          `# Lines of the default operator instructions that revision note ${stem} added. Generated; see history.txt.\n` +
            (retracts.length ? `# retracts: ${retracts.join(" ")}\n` : "") +
            (hashes.length ? `${hashes.join("\n")}\n` : ""),
        );
      }
      return;
    }
    expect(
      [...missingFrom(hashesOf(["history.txt", ...fragmentNames()]))].sort(),
      "Lines of the default operator instructions are missing from src/lib/operator/prompt-lineage/. From ui/manager " +
        "run UPDATE_OPERATOR_LINEAGE=<your revision note's name, without .txt> npx vitest run src/lib/operator/__tests__/prompt-lineage.test.ts " +
        "and commit the new file.",
    ).toEqual([]);
  });

  it("every fragment is named after the revision note that wrote it", () => {
    // Provenance: a fragment with no note, or whose header names another, is of
    // unknown origin, and wording of unknown origin must not read as shipped.
    const notes = new Set(readdirSync(notesDir).filter((n) => n.endsWith(".txt")));
    for (const name of fragmentNames()) {
      expect(notes.has(name), `${name} has no revision note of the same name in revisions/`).toBe(true);
      const header = readFileSync(resolve(lineageDir, name), "utf8").split(/\r?\n/)[0] ?? "";
      expect(header, `${name} must say which note wrote it`).toContain(`revision note ${name.replace(/\.txt$/, "")} added`);
    }
  });
});

describe("retracting a lineage entry", () => {
  const wrong = "An admin's own sentence, wrongly listed.";
  const files = {
    "history.txt": `# old\n${lineHash(normalizeLine(wrong))}\n`,
    "2026-12-18-fix.txt": `# revision note 2026-12-18-fix added\n# retracts: ${lineHash(normalizeLine(wrong))}\n`,
  };

  it("parses retraction headers and ignores them as hashes", () => {
    expect(parseRetractions(files["2026-12-18-fix.txt"])).toEqual([lineHash(normalizeLine(wrong))]);
    expect(parseLineage(files["2026-12-18-fix.txt"])).toEqual([]);
  });

  it("a listed line preselects 'older-default' until a newer fragment retracts it", () => {
    const body = `Line one.\n${wrong}`;
    const before = shippedHashes({ "history.txt": files["history.txt"] });
    expect(classifyInstructions(body, NEW_DEFAULT, before).lineage).toBe("older-default");
    const after = shippedHashes(files);
    expect(after.has(lineHash(normalizeLine(wrong)))).toBe(false);
    expect(classifyInstructions(body, NEW_DEFAULT, after).lineage).toBe("edited");
  });

  it("a later default can restore a retracted line; once it moves on, the line is an older default, not an edit", () => {
    const h = lineHash(normalizeLine(wrong));
    const withRestore = {
      ...files,
      "2026-12-20-restore.txt": `# revision note 2026-12-20-restore added\n${h}\n`,
    };
    const shipped = shippedHashes(withRestore);
    expect(shipped.has(h)).toBe(true);
    // The restoring default no longer has the line: an operator still holding it is on an older default.
    expect(classifyInstructions(`Line one.\n${wrong}`, NEW_DEFAULT, shipped).lineage).toBe("older-default");
    // A retraction newer than the restoration withdraws it again.
    const again = { ...withRestore, "2026-12-22-again.txt": `# retracts: ${h}\n` };
    expect(shippedHashes(again).has(h)).toBe(false);
  });

  it("a file that lists and retracts the same hash keeps it", () => {
    const h = lineHash(normalizeLine(wrong));
    expect(shippedHashes({ "2026-12-20-x.txt": `# retracts: ${h}\n${h}\n` }).has(h)).toBe(true);
  });
});
