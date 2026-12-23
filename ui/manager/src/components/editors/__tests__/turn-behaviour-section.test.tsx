import { describe, expect, it } from "vitest";
import { fireEvent, screen } from "@testing-library/react";
import { useState } from "react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import { TurnBehaviourSection } from "../turn-behaviour-section";

function Harness({ initial, disabled }: { initial?: Partial<Agent>; disabled?: boolean }) {
  const [agent, setAgent] = useState<Agent>({ description: "kept", ...initial });
  return (
    <>
      <TurnBehaviourSection agent={agent} onChange={setAgent} disabled={disabled} />
      <pre data-testid="draft">{JSON.stringify(agent)}</pre>
    </>
  );
}
const draft = () => JSON.parse(screen.getByTestId("draft").textContent ?? "null");
const type = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

describe("TurnBehaviourSection", () => {
  it("is collapsed and writes nothing while everything follows the defaults", () => {
    renderWithProviders(<Harness />);
    expect(screen.queryByTestId("turn-behaviour-section")).toBeNull();
    fireEvent.click(screen.getByTestId("turn-behaviour-toggle"));
    expect(screen.getByTestId("turn-deadline")).toHaveValue(null);
    expect(screen.getByTestId("turn-disconnect")).toHaveValue("");
    expect(draft()).toEqual({ description: "kept" });
  });

  it("shows seconds and stores whole milliseconds", () => {
    renderWithProviders(<Harness initial={{ turnDeadlineMs: 55000, turnDeadlineReserveMs: 1500 }} />);
    expect(screen.getByTestId("turn-deadline")).toHaveValue(55);
    expect(screen.getByTestId("turn-reserve")).toHaveValue(1.5);
    type("turn-deadline", "32.3");
    type("turn-reserve", "2");
    expect(draft()).toEqual({ description: "kept", turnDeadlineMs: 32300, turnDeadlineReserveMs: 2000 });
    type("turn-deadline", "");
    type("turn-reserve", "");
    expect(draft()).toEqual({ description: "kept" });
  });

  it.each([
    [0, undefined, true],
    [600001, undefined, true],
    [1000, undefined, true],
    [5000, 5000, true],
    [5000, -1, false],
    [600000, undefined, false],
  ])("deadline %j with reserve %j warns: %j", (turnDeadlineMs, turnDeadlineReserveMs, warns) => {
    renderWithProviders(<Harness initial={{ turnDeadlineMs, turnDeadlineReserveMs }} />);
    expect(screen.queryByTestId("turn-warning") !== null).toBe(warns);
  });

  it("sets and clears what a disconnect does", () => {
    renderWithProviders(<Harness initial={{ streamingClientDisconnect: "cancel" }} />);
    type("turn-disconnect", "finish");
    expect(draft().streamingClientDisconnect).toBe("finish");
    type("turn-disconnect", "");
    expect(draft()).toEqual({ description: "kept" });
  });

  it("shows a stored value it does not know, and offers no change to a reader", () => {
    renderWithProviders(<Harness initial={{ streamingClientDisconnect: "pause" }} disabled />);
    expect(screen.getByTestId("turn-disconnect")).toHaveValue("pause");
    expect(screen.getByTestId("turn-disconnect")).toBeDisabled();
  });
});
