import { describe, expect, it } from "vitest";
import en from "@/i18n/locales/en.json";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { ESSENTIAL_TERMS, GROUP_TERMS, SECTION_TERMS, searchSettings } from "../setting-search";
import { FIELD_PLACEMENT, GROUP_IDS, GROUP_SECTIONS, sectionSet, type SectionId } from "../task-groups";

const lookup = (key: string): unknown =>
  key.split(".").reduce<unknown>((node, part) => (node as Record<string, unknown> | undefined)?.[part], en);
const english = (key: string) => String(lookup(key) ?? "");

const fresh: LlmTask = {
  type: "openai",
  actions: ["send_message"],
  parameters: { systemMessage: "", modelName: "gpt-4o" },
};

const allSections = GROUP_IDS.flatMap((g) => GROUP_SECTIONS[g] as readonly SectionId[]);

describe("task groups", () => {
  it("places every field in a section that belongs to a group", () => {
    const placed = new Set<string>([...allSections, "essentials", "json"]);
    expect(Object.values(FIELD_PLACEMENT).filter((s) => !placed.has(s))).toEqual([]);
    expect(new Set(allSections).size).toBe(allSections.length);
  });

  it("reports nothing as set on a new task, nor for a backend default written out", () => {
    const spelledOut: LlmTask = {
      ...fresh,
      conversationHistoryLimit: 10,
      enableCostTracking: true,
      enableRateLimiting: true,
      defaultRateLimit: 100,
      retry: { maxAttempts: 3, backoffDelayMs: 1000, backoffMultiplier: 2, maxBackoffDelayMs: 10000 },
      counterweight: { enabled: false, level: "normal", placement: "suffix", customInstructions: [] },
      tools: [],
      a2aAgents: [],
    };
    for (const task of [fresh, spelledOut]) {
      expect(allSections.filter((s) => sectionSet(task, s))).toEqual([]);
    }
  });
});

describe("setting search", () => {
  it("only looks through translation keys that exist", () => {
    const keys = [
      ...Object.values(SECTION_TERMS).flatMap((s) => s.keys),
      ...ESSENTIAL_TERMS.keys,
      ...Object.values(GROUP_TERMS).flatMap((g) => [g.title, g.description]),
    ];
    // Essentials may name a label that only one provider has.
    expect(keys.filter((key) => typeof lookup(key) !== "string")).toEqual([]);
  });

  it("finds a section by label, by JSON field name and by group title", () => {
    expect(searchSettings("", fresh, english)).toBeNull();
    expect(searchSettings("maxBudgetPerConversation", fresh, english)!.sections).toContain("budget");
    expect(searchSettings("repeat", fresh, english)!.sections).toContain("toolLimits");
    expect(searchSettings("safety & approvals", fresh, english)!.groups).toContain("safety");
    expect(searchSettings("topP", fresh, english)!.sections).toContain("modelSettings");
    expect(searchSettings("systemMessage", fresh, english)!.essentials).toBe(true);
  });
});
