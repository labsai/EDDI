import { describe, expect, it, vi } from "vitest";
import { fireEvent, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import type { Agent, UserMemoryConfig } from "@eddi/app-kit/lib/api/agents";
import { UserMemorySection } from "../agent-config-sections";

function Harness({ initial, onValidity, disabled }: { initial: Partial<Agent>; onValidity?: (invalid: boolean) => void; disabled?: boolean }) {
  const [agent, setAgent] = useState<Agent>({ workflows: [], ...initial } as Agent);
  return (
    <>
      <UserMemorySection agent={agent} onChange={setAgent} onValidityChange={onValidity} disabled={disabled} />
      <pre data-testid="draft">{JSON.stringify(agent.userMemoryConfig ?? null)}</pre>
    </>
  );
}
const draft = () => JSON.parse(screen.getByTestId("draft").textContent ?? "null");
const type = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

/** What the backend serializes for a stored `userMemoryConfig` with Dream on (nulls are left out). */
const stored: UserMemoryConfig = {
  defaultVisibility: "self",
  maxRecallEntries: 50,
  maxEntriesPerUser: 500,
  onCapReached: "evict_oldest",
  recallOrder: "most_recent",
  autoRecallCategories: ["preference", "fact"],
  guardrails: {
    maxKeyLength: 100,
    maxValueLength: 1000,
    maxWritesPerTurn: 10,
    allowedCategories: ["preference", "fact", "context"],
    allowedVisibilities: ["self"],
    allowGlobalKeyOverwrite: false,
  },
  dream: {
    enabled: true,
    schedule: "0 3 * * *",
    detectContradictions: true,
    contradictionResolution: "keep_newest",
    citeSources: false,
    onValidationFailure: "fallback_to_previous",
    pruneStaleAfterDays: 90,
    summarizeInteractions: true,
    llmProvider: "anthropic",
    llmModel: "claude-sonnet-4-6",
    maxCostPerRun: 0.5,
    summarizeMinEntries: 5,
    summarizeTargetEntries: 2,
    summarizeGroupBy: "category",
    preserveAgentProvenance: false,
    crossAgentMaintenance: false,
    parameters: { apiKey: "${vault:anthropic-key}", baseUrl: "https://llm.example.com" },
    maxSummarizationCalls: 3,
    summarizationPrompt: "Merge.",
  },
};

describe("UserMemorySection — rules without the tools", () => {
  it("declares and removes the block, and gives the rules back", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: false, userMemoryConfig: { ...stored, dream: undefined } }} />);
    // The settings apply without the tools; the write guardrails do not.
    expect(screen.getByTestId("memory-default-visibility")).toBeInTheDocument();
    expect(screen.queryByTestId("memory-visibilities")).toBeNull();
    fireEvent.click(screen.getByTestId("memory-own-rules"));
    expect(draft()).toBeNull();
    fireEvent.click(screen.getByTestId("memory-own-rules"));
    expect(draft().maxRecallEntries).toBe(50);
  });
});

describe("UserMemorySection — what the model may write", () => {
  it("allows more visibilities, and offers the global switch only then", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true }} />);
    expect(screen.getByTestId("memory-visibilities-self")).toBeChecked();
    expect(screen.queryByTestId("memory-global-overwrite")).toBeNull();
    fireEvent.click(screen.getByTestId("memory-visibilities-global"));
    fireEvent.click(screen.getByTestId("memory-global-overwrite"));
    expect(draft()).toEqual({ guardrails: { allowedVisibilities: ["self", "global"], allowGlobalKeyOverwrite: true } });
  });

  it("limits the categories and says what none means", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: { guardrails: { allowedCategories: ["fact"] } } }} />);
    fireEvent.click(screen.getByTestId("memory-categories-fact"));
    expect(draft().guardrails.allowedCategories).toEqual([]);
    expect(screen.getByTestId("memory-categories-error")).toBeInTheDocument();
  });
});

describe("UserMemorySection — Dream", () => {
  it("changes one setting and keeps all others", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} />);
    type("dream-contradiction", "mark_contested");
    expect(draft()).toEqual({ ...stored, dream: { ...stored.dream, contradictionResolution: "mark_contested" } });
  });

  it("shows the summary settings only when summaries are on, with the backend's default model", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: { dream: { enabled: true } } }} />);
    expect(screen.queryByTestId("dream-cite")).toBeNull();
    expect(screen.getByTestId("dream-model")).toHaveValue("claude-sonnet-4-6");
    expect(screen.getByTestId("dream-schedule-note")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("dream-summarize"));
    expect(screen.queryByTestId("dream-on-fail")).toBeNull();
    fireEvent.click(screen.getByTestId("dream-cite"));
    type("dream-on-fail", "retry_once");
    expect(draft().dream).toEqual({ enabled: true, summarizeInteractions: true, citeSources: true, onValidationFailure: "retry_once" });
  });

  it("refuses a target below 1, like the save, and keeps showing it", () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} onValidity={onValidity} />);
    type("dream-target-entries", "0");
    expect(onValidity).toHaveBeenLastCalledWith(true);
    fireEvent.click(screen.getByTestId("dream-summarize"));
    fireEvent.click(screen.getByTestId("dream-enabled"));
    expect(screen.getByTestId("dream-target-entries-error")).toBeInTheDocument();
    type("dream-target-entries", "");
    expect(onValidity).toHaveBeenLastCalledWith(false);
  });

  it.each(["dream-target-entries", "dream-min-entries"])("refuses a fraction in %s, which the save would cut off", (field) => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} onValidity={onValidity} />);
    type(field, "1.5");
    expect(onValidity).toHaveBeenLastCalledWith(true);
    expect(screen.getByTestId(`${field}-error`)).toBeInTheDocument();
    type(field, "3");
    expect(onValidity).toHaveBeenLastCalledWith(false);
  });

  it("edits the model parameters one by one", async () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} />);
    await userEvent.type(screen.getByTestId("dream-parameter-input"), "temperature{Enter}");
    type("dream-parameter-temperature", "0.2");
    fireEvent.click(screen.getByTestId("dream-parameter-remove-baseUrl"));
    expect(draft().dream.parameters).toEqual({ apiKey: "${vault:anthropic-key}", temperature: "0.2" });
  });

  it("removes the deprecated call limit, and prices can be set and cleared", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} />);
    fireEvent.click(screen.getByTestId("dream-legacy-calls-remove"));
    expect(draft().dream).not.toHaveProperty("maxSummarizationCalls");
    expect(screen.queryByTestId("dream-legacy-calls")).toBeNull();
    type("dream-input-price", "2.5");
    expect(draft().dream.inputPricePer1M).toBe(2.5);
    type("dream-input-price", "");
    expect(draft().dream).not.toHaveProperty("inputPricePer1M");
  });

  it("offers no change to a reader", () => {
    renderWithProviders(<Harness initial={{ enableMemoryTools: true, userMemoryConfig: stored }} disabled />);
    expect(screen.getByTestId("dream-cite")).toBeDisabled();
    expect(screen.queryByTestId("dream-parameter-input")).toBeNull();
    expect(screen.queryByTestId("dream-legacy-calls-remove")).toBeNull();
  });
});
