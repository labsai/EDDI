import { describe, it, expect } from "vitest";
import { useState } from "react";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { CascadeStepCard } from "@/components/editors/llm/cascade/cascade-step-card";
import { CascadeHeuristicEditor } from "@/components/editors/llm/cascade/cascade-heuristic";
import type { CascadeHeuristic, CascadeStep } from "@eddi/app-kit/components/editors/llm/types";

/**
 * Every value in these fields is a decimal between 0 and 1, and an author
 * types it one key at a time. The parent feeds the parsed number straight
 * back, as the LLM editor does — which is exactly what used to eat the dot:
 * "0." parses to 0, the field re-rendered as "0", and the next digit made "07".
 */
function StepHarness({ seen }: { seen: Partial<CascadeStep>[] }) {
  const [step, setStep] = useState<CascadeStep>({ type: "openai", parameters: { modelName: "m" } });
  return (
    <CascadeStepCard
      step={step}
      index={0}
      totalSteps={1}
      taskType="openai"
      issues={[]}
      onChange={(patch) => {
        seen.push(patch);
        setStep((s) => ({ ...s, ...patch }));
      }}
      onMoveUp={() => {}}
      onMoveDown={() => {}}
      onRemove={() => {}}
    />
  );
}

function HeuristicHarness({ seen }: { seen: CascadeHeuristic[] }) {
  const [value, setValue] = useState<CascadeHeuristic>({});
  return (
    <CascadeHeuristicEditor
      value={value}
      onChange={(next) => {
        seen.push(next);
        setValue(next);
      }}
    />
  );
}

describe("cascade decimal fields, typed key by key", () => {
  it("stores 0.7 as the step's minimum confidence, not 7", async () => {
    const user = userEvent.setup();
    const seen: Partial<CascadeStep>[] = [];
    renderWithProviders(<StepHarness seen={seen} />);

    const field = screen.getByTestId("cascade-step-confidence");
    await user.type(field, "0.7");

    expect(field).toHaveValue(0.7);
    expect(seen[seen.length - 1]).toEqual({ confidenceThreshold: 0.7 });
    // Nothing above 1 was ever stored on the way there.
    expect(seen.every((p) => (p.confidenceThreshold ?? 0) <= 1)).toBe(true);
  });

  it("clearing the minimum confidence stores null (always accept)", async () => {
    const user = userEvent.setup();
    const seen: Partial<CascadeStep>[] = [];
    renderWithProviders(<StepHarness seen={seen} />);

    const field = screen.getByTestId("cascade-step-confidence");
    await user.type(field, "0.5");
    await user.clear(field);

    expect(seen[seen.length - 1]).toEqual({ confidenceThreshold: null });
  });

  it("stores 0.25 as a heuristic score, not 25", async () => {
    const user = userEvent.setup();
    const seen: CascadeHeuristic[] = [];
    renderWithProviders(<HeuristicHarness seen={seen} />);

    // The section is collapsed until opened.
    await user.click(screen.getByText("Heuristic tuning"));
    const field = await screen.findByLabelText("Hedging score");
    await user.type(field, "0.25");

    expect(field).toHaveValue(0.25);
    expect(seen[seen.length - 1]).toEqual({ hedgingScore: 0.25 });
    expect(seen.every((h) => (h.hedgingScore ?? 0) <= 1)).toBe(true);
  });
});
