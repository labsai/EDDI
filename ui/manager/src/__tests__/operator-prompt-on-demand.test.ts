import { existsSync, readFileSync, statSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { describe, expect, it } from "vitest";

const SRC = resolve(__dirname, "..");
const APP_KIT = resolve(__dirname, "../../../packages/app-kit/src");

function resolveModule(from: string, specifier: string): string | null {
  const base = specifier.startsWith("@/")
    ? resolve(SRC, specifier.slice(2))
    : specifier.startsWith("@eddi/app-kit/")
      ? resolve(APP_KIT, specifier.slice("@eddi/app-kit/".length))
      : specifier.startsWith(".")
        ? resolve(dirname(from), specifier)
        : null;
  if (!base) return null;
  const candidates = ["", ".ts", ".tsx", "/index.ts", "/index.tsx"].map((ext) => base + ext);
  return candidates.find((file) => existsSync(file) && statSync(file).isFile()) ?? null;
}

/** Modules a file imports or re-exports statically; `import type` and `import()` load nothing. */
function staticImports(file: string): string[] {
  if (!/\.tsx?$/.test(file)) return [];
  const text = readFileSync(file, "utf8");
  return [...text.matchAll(/^(?:import|export)\s+(?!type\b)(?:[^"';]*?\sfrom\s+)?["']([^"']+)["']/gm)]
    .map((match) => resolveModule(file, match[1]!))
    .filter((target): target is string => target !== null);
}

/** The first load: everything main.tsx reaches without a dynamic import, with who pulled it in. */
function firstLoad(): Map<string, string | null> {
  const entry = resolve(SRC, "main.tsx");
  const importedBy = new Map<string, string | null>([[entry, null]]);
  const queue = [entry];
  for (let file = queue.shift(); file; file = queue.shift()) {
    for (const target of staticImports(file)) {
      if (importedBy.has(target)) continue;
      importedBy.set(target, file);
      queue.push(target);
    }
  }
  return importedBy;
}

describe("the operator's prompt is loaded on demand", () => {
  const loaded = firstLoad();

  it("walks the first load, which includes the operator drawer", () => {
    expect(loaded.has(resolve(SRC, "components/operator/operator-drawer.tsx"))).toBe(true);
    expect(loaded.has(resolve(SRC, "pages/operator.tsx"))).toBe(false);
  });

  // The prompt text and the list of earlier default lines are large, and only
  // the operator page and provisioning need them.
  it.each(["lib/operator/system-prompt.ts", "lib/operator/prompt-lineage.ts"])("%s is not in the first load", (module) => {
    const chain: string[] = [];
    let file: string | null | undefined = resolve(SRC, module);
    expect(existsSync(file)).toBe(true);
    while (file && loaded.has(file)) {
      chain.unshift(file);
      file = loaded.get(file);
    }
    expect(chain, "statically imported through this chain").toEqual([]);
  });
});
