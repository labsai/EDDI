import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";
import { EditorSaveErrorContext } from "@/components/editors/editor-save-error";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";
import { GROUP_IDS } from "@/components/editors/llm/task-groups";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

const onChange = vi.fn();
beforeEach(() => vi.clearAllMocks());

const fresh: LlmTask = {
  type: "openai",
  actions: ["send_message"],
  parameters: { systemMessage: "You are helpful.", modelName: "gpt-4o" },
};

/** A value in every group, plus the fields that only exist in the JSON tab. */
const rich: LlmTask = {
  ...fresh,
  id: "main",
  description: "Rich task",
  parameters: {
    systemMessage: "You are helpful.",
    modelName: "gpt-4o",
    temperature: "0.3",
    topP: "0.9",
    baseUrl: "https://llm.example.com/v1",
  },
  enableBuiltInTools: true,
  builtInToolsWhitelist: ["calculator", "team_scorecard"],
  agentOps: { scorecard: { weeks: 6 } },
  tools: ["eddi://ai.labs.apicalls/apicallstore/apicalls/a1?version=1"],
  enableMcpCallTools: false,
  a2aAgents: [{ url: "https://a.example.com", name: "A", skillsFilter: ["x", "y"] }],
  toolResponseLimits: { defaultMaxChars: 1000, perToolLimits: { web: 2000 } },
  conversationHistoryLimit: 5,
  maxContextTokens: 8000,
  conversationSummary: { enabled: true, recentWindowSteps: 4 },
  toolContext: { maxTurns: 3 },
  knowledgeBases: [{ name: "kb" }],
  documents: { structure: "ON_DEMAND" },
  counterweight: { enabled: true, level: "cautious" },
  inputGuardrails: [{ type: "regex-filter", parameters: { patterns: "secret" } }],
  toolApprovals: { requireApproval: ["*"] },
  maxBudgetPerConversation: 2,
  inputPricePer1M: 1.5,
  toolRepeatGuard: { enabled: true, exemptTools: ["a"] },
  maxToolIterations: 4,
  toolCallGuardrails: [{ tools: ["http.*"], fields: ["/a"] }],
  modelCascade: { enabled: true, steps: [{ type: "openai", parameters: { model: "m" } }] },
  retry: { maxAttempts: 5 },
  responseValidation: { enabled: true },
  preRequest: { propertyInstructions: [{ name: "n", valueString: "v" }] },
  postResponse: { propertyInstructions: [] },
  answerMode: "tool",
  responseObjectName: "obj",
  onError: "continue",
} as unknown as LlmTask;

const render = (tasks: LlmTask[], extra?: (node: React.ReactElement) => React.ReactElement) => {
  const node = <LlmEditor data={{ tasks }} onChange={onChange} />;
  return renderWithProviders(extra ? extra(node) : node);
};
const toggle = (group: string) => screen.getByTestId(`llm-group-${group}-toggle`);
const summary = (group: string) => screen.getByTestId(`llm-group-${group}-summary`).textContent;
const lastTask = () => (onChange.mock.lastCall![0] as LlmConfig).tasks[0]!;

describe("LlmEditor groups", () => {
  it("shows a new task as a short form with every group collapsed", () => {
    render([fresh]);
    for (const group of GROUP_IDS) expect(toggle(group)).toHaveAttribute("aria-expanded", "false");
    expect(summary("model")).toBe("Provider defaults");
    expect(summary("tools")).toBe("Defaults");
    const inputs = screen
      .getByTestId("llm-editor")
      .querySelectorAll("input:not([hidden]), select, textarea");
    expect(inputs.length).toBeLessThan(30);
    expect(screen.getByTestId("llm-param-apiKey")).toBeVisible();
    expect(screen.getByTestId("llm-temperature")).toBeVisible();
    expect(screen.getByTestId("system-prompt-preview-toggle")).toBeVisible();
  });

  it("keeps groups that hold a value closed and names what is set", async () => {
    const user = userEvent.setup();
    render([
      {
        ...fresh,
        maxBudgetPerConversation: 2,
        inputGuardrails: [{ type: "max-length", parameters: { maxChars: "10" } }],
        toolApprovals: { requireApproval: ["*"] },
        parameters: { ...fresh.parameters, topP: "0.9" },
      } as unknown as LlmTask,
    ]);
    for (const group of GROUP_IDS) expect(toggle(group)).toHaveAttribute("aria-expanded", "false");
    expect(summary("cost")).toBe("Budget & Costs");
    expect(summary("safety")).toBe("Guardrails, Tool Approval Gating (per-task)");
    expect(screen.getByTestId("llm-group-safety-summary")).toHaveAttribute("title", "Guardrails, Tool Approval Gating (per-task)");
    expect(summary("model")).toBe("1 set");
    expect(summary("tools")).toBe("Defaults");
    await user.click(toggle("model"));
    expect(screen.getByTestId("llm-model-settings-param-topP-input")).toBeVisible();
    // Inside an opened group, the section with a value starts open.
    await user.click(toggle("cost"));
    expect(screen.getByTestId("llm-section-budget-toggle")).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByTestId("llm-section-toolLimits-toggle")).toHaveAttribute("aria-expanded", "false");
  });

  it("says a rejected temperature is dropped beside the field, with the model group closed", () => {
    render([{ ...fresh, parameters: { systemMessage: "", modelName: "gpt-5", temperature: "0.7" } }]);
    expect(toggle("model")).toHaveAttribute("aria-expanded", "false");
    expect(screen.getByTestId("llm-temperature-verdict")).toBeVisible();
    expect(screen.getByTestId("llm-temperature-verdict")).toHaveTextContent("never sent");
    expect(screen.getByTestId("llm-temperature-verdict-remove")).toBeVisible();
  });

  it("keeps a typed draft while a group is collapsed", async () => {
    const user = userEvent.setup();
    render([{ ...fresh, agentOps: { scorecard: {} }, builtInToolsWhitelist: ["team_scorecard"], enableBuiltInTools: true }]);
    await user.click(toggle("tools"));
    const input = screen.getByTestId("agent-ops-scorecard-groupIds");
    await user.type(input, "g1, ");
    await user.click(toggle("tools"));
    expect(input).not.toBeVisible();
    await user.click(toggle("tools"));
    expect(input).toBeVisible();
    expect(input).toHaveValue("g1, ");
  });

  it("keeps a typed draft while a section inside a group is collapsed", async () => {
    const user = userEvent.setup();
    render([{ ...fresh, toolRepeatGuard: { enabled: true, exemptTools: ["a"] } }]);
    await user.click(toggle("cost"));
    const input = screen.getByDisplayValue("a");
    await user.clear(input);
    await user.type(input, "a, b, ");
    const section = screen.getByTestId("llm-section-toolLimits-toggle");
    await user.click(section);
    expect(input).not.toBeVisible();
    // Still the same field: a detached one would keep its value too.
    expect(input).toBeInTheDocument();
    await user.click(section);
    expect(input).toBeVisible();
    expect(input).toHaveValue("a, b, ");
  });

  it("marks and opens a group with a value that is not accepted, and still reports it collapsed", async () => {
    const user = userEvent.setup();
    const report = vi.fn();
    const bad: LlmTask = { ...fresh, inputGuardrails: [{ type: "regex-filter", parameters: { patterns: "(" } }] } as unknown as LlmTask;
    // The second task starts collapsed; its problem must still block Save.
    render([fresh, bad], (node) => (
      <EditorValidityContext.Provider value={{ report }}>{node}</EditorValidityContext.Provider>
    ));
    expect(report).toHaveBeenCalledWith(expect.any(String), expect.any(String));
    const second = screen.getAllByTestId("llm-task-editor")[1]!;
    expect(within(second).getByTestId("llm-task-problem")).toBeVisible();
    await user.click(within(second).getByTestId("llm-task-toggle"));
    const safety = within(second).getByTestId("llm-group-safety-toggle");
    expect(safety).toHaveAttribute("aria-expanded", "true");
    await user.click(safety);
    expect(within(second).getByTestId("llm-group-safety-problem")).toBeVisible();
  });

  it("shows model and trigger actions for the tasks after the first", () => {
    render([fresh, { ...fresh, actions: ["other_action"] }]);
    const second = screen.getAllByTestId("llm-task-editor")[1]!;
    expect(within(second).getByTestId("llm-task-summary")).toHaveTextContent("gpt-4o");
    expect(within(second).getByTestId("llm-task-summary")).toHaveTextContent("other_action");
    expect(within(second).queryByTestId("llm-task-body")).not.toBeInTheDocument();
  });

  it("finds a setting in a collapsed group and leaves the others out", async () => {
    const user = userEvent.setup();
    render([fresh]);
    await user.type(screen.getByTestId("llm-find-setting"), "maxBudgetPerConversation");
    expect(toggle("cost")).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByTestId("llm-max-budget")).toBeVisible();
    expect(screen.getByTestId("llm-group-safety")).not.toBeVisible();
    await user.clear(screen.getByTestId("llm-find-setting"));
    expect(toggle("cost")).toHaveAttribute("aria-expanded", "false");
    expect(screen.getByTestId("llm-group-safety")).toBeVisible();
  });

  it.each(["maxUnitTokens", "maxCardsRecalled", "retentionDays", "pageRender"])(
    "finds Documents by its JSON field %s",
    async (name) => {
      const user = userEvent.setup();
      render([fresh]);
      await user.type(screen.getByTestId("llm-find-setting"), name);
      expect(screen.getByTestId("llm-group-context")).toBeVisible();
      expect(toggle("context")).toHaveAttribute("aria-expanded", "true");
    },
  );

  it("keeps a refused Documents field in view while searching for something else", async () => {
    const user = userEvent.setup();
    const task = { ...fresh, documents: { split: { maxUnits: 9 } } } as unknown as LlmTask;
    render([task], (node) => (
      <EditorSaveErrorContext.Provider value="langchain.task[0].documents.split.maxUnits is 9, above the operator bound of 5">
        {node}
      </EditorSaveErrorContext.Provider>
    ));
    await user.type(screen.getByTestId("llm-find-setting"), "maxBudgetPerConversation");
    expect(screen.getByTestId("llm-group-safety")).not.toBeVisible();
    expect(screen.getByText(/above the operator bound of 5/)).toBeVisible();
  });

  it("filters the model settings by the same search box", async () => {
    const user = userEvent.setup();
    render([fresh]);
    await user.type(screen.getByTestId("llm-find-setting"), "topP");
    expect(screen.getByTestId("llm-model-settings-param-topP")).toBeVisible();
    expect(screen.queryByTestId("llm-model-settings-param-seed")).not.toBeInTheDocument();
    expect(screen.queryByTestId("llm-model-settings-filter")).not.toBeInTheDocument();
  });

  it("says when nothing matches", async () => {
    const user = userEvent.setup();
    render([fresh]);
    await user.type(screen.getByTestId("llm-find-setting"), "zzzz");
    expect(screen.getByTestId("llm-find-result")).toHaveTextContent("zzzz");
  });

  it("writes nothing when a rich task is opened, browsed and searched", async () => {
    const user = userEvent.setup();
    render([rich]);
    for (const group of GROUP_IDS) {
      expect(toggle(group)).toHaveAttribute("aria-expanded", "false");
      await user.click(toggle(group));
      await user.click(toggle(group));
      await user.click(toggle(group));
    }
    await user.type(screen.getByTestId("llm-find-setting"), "budget");
    await user.clear(screen.getByTestId("llm-find-setting"));
    expect(onChange).not.toHaveBeenCalled();
  });

  it("changes only the edited field of a rich task", async () => {
    const user = userEvent.setup();
    render([rich]);
    await user.type(screen.getByDisplayValue("Rich task"), "!");
    expect(lastTask()).toEqual({ ...rich, description: "Rich task!" });
  });
});
