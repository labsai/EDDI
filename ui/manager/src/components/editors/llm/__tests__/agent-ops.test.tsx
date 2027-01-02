import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { withOpsField, withOpsTool } from "../agent-ops";
import { TaskAgentOpsSection } from "../task-agent-ops-section";
import { BUILT_IN_TOOLS, type LlmTask } from "@eddi/app-kit/components/editors/llm/types";

describe("withOpsTool", () => {
  it("keeps the plain built-ins when they were all on (built-ins on, no whitelist)", () => {
    const next = withOpsTool({ enableBuiltInTools: true }, "team_scorecard", true);
    expect(next.enableBuiltInTools).toBe(true);
    expect(next.builtInToolsWhitelist).toEqual([...BUILT_IN_TOOLS, "team_scorecard"]);
  });

  it("gives a task with built-ins off exactly the ticked tool, not every built-in", () => {
    // The backend reads an absent flag and `false` alike as: no built-in tools.
    for (const task of [{}, { enableBuiltInTools: false }] as LlmTask[]) {
      const next = withOpsTool(task, "team_scorecard", true);
      expect(next.enableBuiltInTools).toBe(true);
      expect(next.builtInToolsWhitelist).toEqual(["team_scorecard"]);
    }
  });

  it("does not bring back a whitelist left over from when built-ins were on", () => {
    const next = withOpsTool(
      { enableBuiltInTools: false, builtInToolsWhitelist: ["websearch", "usermemory"] },
      "team_scorecard",
      true,
    );
    expect(next.builtInToolsWhitelist).toEqual(["team_scorecard"]);
  });

  it("ticking and unticking on a chat-only task leaves it with no built-in tools", () => {
    const ticked = withOpsTool({}, "team_scorecard", true);
    const unticked = withOpsTool(ticked, "team_scorecard", false);
    expect(unticked.enableBuiltInTools).toBe(false);
    expect(unticked.builtInToolsWhitelist).toBeUndefined();
  });

  it("adds to an existing whitelist without duplicating", () => {
    const base: LlmTask = { enableBuiltInTools: true, builtInToolsWhitelist: ["calculator", "schedule_followup"] };
    expect(withOpsTool(base, "schedule_followup", true).builtInToolsWhitelist).toEqual([
      "calculator",
      "schedule_followup",
    ]);
  });

  it("removes only its slug and keeps built-ins on while others remain", () => {
    const next = withOpsTool(
      { enableBuiltInTools: true, builtInToolsWhitelist: ["calculator", "team_scorecard"] },
      "team_scorecard",
      false,
    );
    expect(next.builtInToolsWhitelist).toEqual(["calculator"]);
    expect(next.enableBuiltInTools).toBe(true);
  });

  it("switches built-ins off when the last listed tool is unticked, never widening to all", () => {
    const next = withOpsTool(
      { enableBuiltInTools: true, builtInToolsWhitelist: ["team_scorecard"] },
      "team_scorecard",
      false,
    );
    expect(next.enableBuiltInTools).toBe(false);
    expect(next.builtInToolsWhitelist).toBeUndefined();
  });
});

describe("BUILT_IN_TOOLS", () => {
  it("offers the evidence tools, which a whitelist otherwise withholds", () => {
    expect(BUILT_IN_TOOLS).toContain("evidence");
  });
});

describe("withOpsField", () => {
  it("writes a field and removes it again, leaving no empty block", () => {
    const set = withOpsField({}, "followUp", "maxHorizonDays", 60);
    expect(set.agentOps).toEqual({ followUp: { maxHorizonDays: 60 } });
    expect(withOpsField(set, "followUp", "maxHorizonDays", undefined).agentOps).toBeUndefined();
  });

  it("keeps other blocks and drops an empty list", () => {
    const base: LlmTask = { agentOps: { budgetProposal: { maxPerDay: 2 }, scorecard: { groupIds: ["a"] } } };
    const next = withOpsField(base, "scorecard", "groupIds", []);
    expect(next.agentOps).toEqual({ budgetProposal: { maxPerDay: 2 } });
  });
});

describe("TaskAgentOpsSection", () => {
  it("shows the limits and the approval hint only for an enabled tool", () => {
    render(
      <TaskAgentOpsSection
        task={{ enableBuiltInTools: true, builtInToolsWhitelist: ["propose_team_budget"] }}
        onChange={vi.fn()}
      />,
    );
    expect(screen.getByTestId("agent-ops-budget-gate-hint")).toBeTruthy();
    expect(screen.queryByTestId("agent-ops-followup-limits")).toBeNull();
    expect(screen.queryByTestId("agent-ops-scorecard-limits")).toBeNull();
  });

  it("ticking a tool reports the whitelist change", () => {
    const onChange = vi.fn();
    render(<TaskAgentOpsSection task={{ agentOps: {} }} onChange={onChange} />);
    fireEvent.click(screen.getByTestId("agent-ops-enable-schedule_followup"));
    expect(onChange).toHaveBeenCalledWith(expect.objectContaining({ enableBuiltInTools: true }));
    expect(onChange.mock.calls[0]?.[0]?.builtInToolsWhitelist).toContain("schedule_followup");
  });
});