import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { DOCUMENTS_LIVE_KEYS, isLiveDocumentsKey } from "../live-keys";
import { DOCUMENTS_BUILT_IN_DEFAULTS, DOCUMENTS_DECIMAL_PATHS, DOCUMENTS_PENDING_DEFAULTS } from "../documents-config";

// Resolved from this file (`import.meta.url` is an http:// URL under vitest).
const VALIDATOR_JAVA = resolve(
  __dirname,
  "../../../../../../src/main/java/ai/labs/eddi/modules/llm/model/DocumentsConfigValidator.java",
);

/** The string literals of the backend's `LIVE_KEYS = Set.of(…)`. */
function backendLiveKeys(): Set<string> {
  const java = readFileSync(VALIDATOR_JAVA, "utf-8");
  const start = java.indexOf("LIVE_KEYS = Set.of(");
  expect(start, "LIVE_KEYS declaration not found in DocumentsConfigValidator.java").toBeGreaterThan(0);
  const body = java.slice(start, java.indexOf(");", start));
  const withoutComments = body.replace(/\/\/[^\n]*/g, "");
  return new Set([...withoutComments.matchAll(/"([^"]+)"/g)].map((m) => m[1] as string));
}

describe("documents live keys", () => {
  it("lists only keys the backend accepts — no control for a key the server refuses", () => {
    const backend = backendLiveKeys();
    expect(backend.size).toBeGreaterThan(0);
    const notLive = [...DOCUMENTS_LIVE_KEYS].filter((k) => !backend.has(k));
    expect(notLive).toEqual([]);
  });

  it("has a placeholder default for every number it renders", () => {
    for (const path of Object.keys(DOCUMENTS_BUILT_IN_DEFAULTS)) {
      expect(isLiveDocumentsKey(path), path).toBe(true);
    }
  });

  it("keeps pending defaults apart from the live ones", () => {
    // A key in both maps would have two placeholders; WP-2b.4 may leave
    // images.renderDpi in the pending map when it makes the key live.
    for (const path of Object.keys(DOCUMENTS_PENDING_DEFAULTS)) {
      expect(path in DOCUMENTS_BUILT_IN_DEFAULTS, path).toBe(false);
    }
  });

  it("makes the WP-2b.4 page-render keys available", () => {
    for (const key of ["images.pageRender", "images.renderDpi", "tables.image"]) {
      expect(isLiveDocumentsKey(key), key).toBe(true);
    }
  });

  it("makes the WP-2b.5 keys available", () => {
    for (const key of ["unitForm", "images.mode", "images.maxPerUnit", "images.maxEdgePx", "images.minEdgePx"]) {
      expect(isLiveDocumentsKey(key), key).toBe(true);
    }
    expect(isLiveDocumentsKey("structure", "AUTO_EXPAND")).toBe(true);
  });

  it("makes the document library keys available", () => {
    for (const key of ["enabled", "promote", "teams", "memoryCard", "maxCardsRecalled", "retentionDays"]) {
      expect(isLiveDocumentsKey(`library.${key}`), key).toBe(true);
    }
    for (const scope of ["self", "global", "team"]) expect(isLiveDocumentsKey("library.scopes", scope), scope).toBe(true);
    expect(isLiveDocumentsKey("library.scopes", "everyone")).toBe(false);
  });

  it("renders every large-document and summary key the backend accepts, and no value it refuses", () => {
    const large = (keys: Iterable<string>) => [...keys].filter((k) => k.startsWith("large.")).sort();
    expect(large(DOCUMENTS_LIVE_KEYS)).toEqual(large(backendLiveKeys()));
    expect(isLiveDocumentsKey("large.onReady", "CONTINUE")).toBe(false);
    expect(isLiveDocumentsKey("large.summary.images", "KEY")).toBe(false);
  });

  it("takes a fraction only for a number the renderer has", () => {
    for (const path of DOCUMENTS_DECIMAL_PATHS) expect(path in DOCUMENTS_BUILT_IN_DEFAULTS, path).toBe(true);
  });

  it("reads path=VALUE entries as value restrictions", () => {
    expect(isLiveDocumentsKey("structure")).toBe(true);
    expect(isLiveDocumentsKey("structure", "ON_DEMAND")).toBe(true);
    expect(isLiveDocumentsKey("structure", "SOMETHING_LATER")).toBe(false);
    expect(isLiveDocumentsKey("split.strategy", "HEADINGS")).toBe(true);
    expect(isLiveDocumentsKey("audio.extract")).toBe(false);
    expect(isLiveDocumentsKey("tables.format")).toBe(false);
    expect(isLiveDocumentsKey("split")).toBe(false);
  });
});
