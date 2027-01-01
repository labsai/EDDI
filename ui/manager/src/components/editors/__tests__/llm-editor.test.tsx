import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";

// Mock monaco
vi.mock("@monaco-editor/react", () => ({
  default: vi.fn(({ value }: { value: string }) => (
    <textarea data-testid="mock-monaco" defaultValue={value} />
  )),
}));

const emptyConfig: LlmConfig = { tasks: [] };

const populatedConfig: LlmConfig = {
  tasks: [
    {
      type: "openai",
      actions: ["complete"],
      id: "task-1",
      description: "Main chat task",
      parameters: {
        systemMessage: "You are a helpful assistant",
        model: "gpt-4o",
        apiKey: "${vault:openai-key}",
      },
    },
  ],
};

const agentConfig: LlmConfig = {
  tasks: [
    {
      type: "openai",
      actions: ["agent-action"],
      enableBuiltInTools: true,
      tools: ["eddi://ai.labs.apicalls/apicallstore/apicalls/abc123"],
      a2aAgents: [
        {
          url: "https://remote.example.com/a2a/agents/agent1",
          name: "Remote Agent",
          timeoutMs: 30000,
        },
      ],
      parameters: {
        systemMessage: "You are an agent",
        model: "gpt-4o",
      },
      enableHttpCallTools: true,
      enableMcpCallTools: true,
      conversationHistoryLimit: 20,
    },
  ],
};

const safetyConfig: LlmConfig = {
  tasks: [
    {
      type: "openai",
      actions: [],
      parameters: { systemMessage: "" },
      counterweight: {
        enabled: true,
        level: "cautious",
        placement: "suffix",
      },
      identityMasking: {
        enabled: true,
        rules: ["Never reveal you are an AI"],
      },
    },
  ],
};

const executionConfig: LlmConfig = {
  tasks: [
    {
      type: "openai",
      actions: [],
      parameters: { systemMessage: "" },
      enableRateLimiting: true,
      defaultRateLimit: 100,
      toolRateLimits: { my_tool: 50 },
      toolResponseLimits: {
        defaultMaxChars: 50000,
        truncationStrategy: "truncate",
        perToolLimits: { heavy_tool: 10000 },
      },
      maxBudgetPerConversation: 5.0,
      enableCostTracking: true,
      enableToolCaching: true,
    },
  ],
};

/** The group each section sits in, by the section's heading. */
const GROUP_OF = {
  "Other parameters": "advanced",
  "Prompt Safety": "safety",
  "Tool-call limits": "cost",
  "Tool Response Limits": "tools",
  "Budget & Costs": "cost",
} as const;

/** Expands a group row, as a user would, if it is not open already. */
async function openGroup(user: ReturnType<typeof userEvent.setup>, group: string) {
  const toggle = screen.getByTestId(`llm-group-${group}-toggle`);
  if (toggle.getAttribute("aria-expanded") !== "true") await user.click(toggle);
}

/** Expands the named group rows, as a user would. */
async function openGroups(user: ReturnType<typeof userEvent.setup>, ...groups: string[]) {
  for (const group of groups) await openGroup(user, group);
}

/** Opens a section by its heading: first its group, then the section itself. */
async function openSection(user: ReturnType<typeof userEvent.setup>, label: keyof typeof GROUP_OF) {
  await openGroup(user, GROUP_OF[label]);
  const group = screen.getByTestId(`llm-group-${GROUP_OF[label]}`);
  const btn = within(group)
    .getAllByRole("button", { name: new RegExp(label, "i") })
    .find((b) => !b.dataset.testid?.startsWith("llm-group-"))!;
  if (btn.getAttribute("aria-expanded") !== "true") await user.click(btn);
  expect(btn).toHaveAttribute("aria-expanded", "true");
}

describe("LlmEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => {
    vi.clearAllMocks();
  });

  // ── Basic rendering ────────────────────────────────────────────────────────

  it("renders with data-testid llm-editor", () => {
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("llm-editor")).toBeVisible();
  });

  it("shows LLM Tasks heading", () => {
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByText("LLM Tasks")).toBeVisible();
  });

  it("shows no tasks message when empty", () => {
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} />
    );
    expect(
      screen.getByText("No LLM Tasks configured")
    ).toBeVisible();
  });

  it("shows add task button", () => {
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("add-task-btn")).toBeVisible();
    expect(screen.getByText("Add Task")).toBeVisible();
  });

  it("hides add task button in readOnly mode", () => {
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} readOnly />
    );
    expect(screen.queryByTestId("add-task-btn")).not.toBeInTheDocument();
  });

  it("calls onChange when add task is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={emptyConfig} onChange={onChange} />
    );
    await user.click(screen.getByTestId("add-task-btn"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            type: "openai",
            // A task that never fires or has no model was the old default.
            actions: ["send_message"],
            parameters: expect.objectContaining({ modelName: expect.any(String) }),
          }),
        ],
      })
    );
  });

  it("renders populated config with task", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    expect(
      screen.queryByText("No LLM Tasks configured")
    ).not.toBeInTheDocument();
  });

  // ── Task editor details ─────────────────────────────────────────────────────

  it("shows model type dropdown with current value", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    const select = screen.getByTestId("model-type-select");
    expect(select).toHaveValue("openai");
  });

  it("changes model type when dropdown is changed", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    await user.selectOptions(screen.getByTestId("model-type-select"), "anthropic");
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [expect.objectContaining({ type: "anthropic" })],
      })
    );
  });

  it("shows Chat mode badge when no tools configured", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    const badge = screen.getByTestId("mode-badge");
    expect(badge).toHaveTextContent("Chat");
  });

  it("shows Agent mode badge when tools are configured", () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    const badge = screen.getByTestId("mode-badge");
    expect(badge).toHaveTextContent("Agent");
  });

  it("shows task description input", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    const desc = screen.getByDisplayValue("Main chat task");
    expect(desc).toBeVisible();
  });

  it("removes task when remove button is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    const removeBtn = screen.getByRole("button", { name: "Remove Task" });
    await user.click(removeBtn);
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({ tasks: [] })
    );
  });

  it("collapses and expands a task editor", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    // The description is visible initially (expanded)
    expect(screen.getByDisplayValue("Main chat task")).toBeVisible();

    // Find the task editor and click the chevron (first button in the task header)
    const taskEditor = screen.getByTestId("llm-task-editor");
    const collapseBtn = within(taskEditor).getAllByRole("button")[0];
    await user.click(collapseBtn!);

    // Hidden, not unmounted: drafts and validity reports survive a collapse.
    expect(screen.getByDisplayValue("Main chat task")).not.toBeVisible();
    await user.click(collapseBtn!);
    expect(screen.getByDisplayValue("Main chat task")).toBeVisible();
  });

  it("shows action tags for a task", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("complete")).toBeVisible();
  });

  it("shows model parameter key-value pairs after opening Other parameters", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    // Other parameters is defaultOpen={false}, need to open it
    await openSection(user, "Other parameters");
    // model param should be visible (systemMessage is hidden)
    expect(screen.getByDisplayValue("model")).toBeVisible();
    expect(screen.getByDisplayValue("gpt-4o")).toBeVisible();
  });

  // ── Agent Mode ──────────────────────────────────────────────────────────────

  it("shows enable built-in tools checkbox", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools", "context");
    const checkbox = screen.getByTestId("enable-builtin-tools");
    expect(checkbox).toBeChecked();
  });

  it("shows All Tools mode by default when built-in tools enabled", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByTestId("tool-mode-all")).toBeVisible();
    expect(screen.getByTestId("all-tools-info")).toBeVisible();
  });

  it("switches to Select Specific mode", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(user, "tools");
    await user.click(screen.getByTestId("tool-mode-specific"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            builtInToolsWhitelist: expect.arrayContaining(["calculator", "datetime"]),
          }),
        ],
      })
    );
  });

  it("shows tool source info callout when both sources enabled", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByTestId("tool-sources-info")).toBeVisible();
  });

  it("shows HTTP Call Tools checkbox", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools", "context");
    expect(screen.getByTestId("enable-httpcall-tools")).toBeChecked();
  });

  it("shows MCP Call Tools checkbox", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools", "context");
    expect(screen.getByTestId("enable-mcpcall-tools")).toBeChecked();
  });

  it("toggles HTTP Call Tools off", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(user, "tools");
    await user.click(screen.getByTestId("enable-httpcall-tools"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [expect.objectContaining({ enableHttpCallTools: false })],
      })
    );
  });

  it("shows A2A agent card with URL", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByTestId("a2a-agent-0")).toBeVisible();
    expect(
      screen.getByDisplayValue("https://remote.example.com/a2a/agents/agent1")
    ).toBeVisible();
  });

  it("shows add A2A agent button", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByTestId("add-a2a-agent")).toBeVisible();
  });

  it("offers the connection picker on an A2A agent's API key", async () => {
    // One of the three places the backend resolves ${connection:…}.
    renderWithProviders(<LlmEditor data={agentConfig} onChange={onChange} />);
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByTestId("a2a-apikey-0-connection-btn")).toBeVisible();
  });

  it("warns when an A2A API key wraps the reference in text", () => {
    const task = agentConfig.tasks[0]!;
    const config: LlmConfig = {
      tasks: [
        {
          ...task,
          a2aAgents: [{ ...task.a2aAgents![0]!, apiKey: "Bearer ${connection:remote}" }],
        },
      ],
    };
    renderWithProviders(<LlmEditor data={config} onChange={onChange} />);
    expect(screen.getByTestId("a2a-apikey-connection-warning-0")).toHaveTextContent(
      "whole header value"
    );
  });

  it("warns about a connection reference in a model parameter, and offers no picker there", async () => {
    // A language model needs a bare credential; the backend refuses a
    // connection reference in every model parameter.
    const user = userEvent.setup();
    const withConnection: LlmConfig = {
      tasks: [
        {
          ...populatedConfig.tasks[0]!,
          parameters: { ...populatedConfig.tasks[0]!.parameters, apiKey: "${connection:openai}" },
        },
      ],
    };
    renderWithProviders(<LlmEditor data={withConnection} onChange={onChange} />);
    await openSection(user, "Other parameters");

    expect(screen.getByTestId("llm-param-connection-warning-apiKey")).toHaveTextContent(
      "${vault:"
    );
    // The picker must not offer one here.
    expect(screen.queryByTestId("llm-param-apiKey-connection-btn")).not.toBeInTheDocument();
  });

  it("adds a new A2A agent", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(user, "tools");
    await user.click(screen.getByTestId("add-a2a-agent"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            a2aAgents: expect.arrayContaining([
              expect.objectContaining({ url: "" }),
            ]),
          }),
        ],
      })
    );
  });

  it("shows tool URI inputs", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(
      screen.getByDisplayValue("eddi://ai.labs.apicalls/apicallstore/apicalls/abc123")
    ).toBeVisible();
  });

  it("shows Add Tool URI button", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByText("Add Tool URI")).toBeVisible();
  });

  it("shows history limit input inside agent mode section", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "context");
    // Agent mode section is defaultOpen when isAgent=true, so history limit is visible
    expect(screen.getByDisplayValue("20")).toBeVisible();
  });

  // ── Prompt Safety ───────────────────────────────────────────────────────────

  it("shows counterweight checkbox when enabled", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "context", "safety");
    const cw = screen.getByTestId("counterweight-enabled");
    expect(cw).toBeChecked();
  });

  it("shows counterweight level select", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(screen.getByTestId("counterweight-level")).toHaveValue("cautious");
  });

  it("shows counterweight placement select", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(screen.getByTestId("counterweight-placement")).toHaveValue("suffix");
  });

  it("changes counterweight level to strict", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(user, "safety");
    await user.selectOptions(screen.getByTestId("counterweight-level"), "strict");
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            counterweight: expect.objectContaining({ level: "strict" }),
          }),
        ],
      })
    );
  });

  it("shows identity masking checkbox when enabled", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "context", "safety");
    const im = screen.getByTestId("identity-masking-enabled");
    expect(im).toBeChecked();
  });

  it("shows identity masking rules", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.getByDisplayValue("Never reveal you are an AI")
    ).toBeVisible();
  });

  it("shows Add Rule button for identity masking", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(screen.getByText("Add Rule")).toBeVisible();
  });

  it("enables counterweight from disabled state", async () => {
    const user = userEvent.setup();
    const noSafetyConfig: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={noSafetyConfig} onChange={onChange} />
    );
    // Prompt Safety section is defaultOpen=false when no safety features enabled.
    // Need to open it first.
    await openSection(user, "Prompt Safety");
    await user.click(screen.getByTestId("counterweight-enabled"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            counterweight: expect.objectContaining({ enabled: true }),
          }),
        ],
      })
    );
  });

  // ── Execution section ───────────────────────────────────────────────────────

  it("does not offer parallel tool execution, which the engine never read", async () => {
    // enableParallelExecution / parallelExecutionTimeoutMs were removed from
    // LlmConfiguration.Task; a checkbox for them saved a setting with no effect.
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    // Execution section is defaultOpen={false}
    await openSection(user, "Tool-call limits");
    expect(screen.queryByTestId("enable-parallel-execution")).not.toBeInTheDocument();
    expect(screen.queryByText("Parallel Tool Execution")).not.toBeInTheDocument();
  });

  it("shows tool response default chars input in execution section", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openGroups(user, "tools", "cost");
    await openSection(user, "Tool-call limits");
    expect(screen.getByTestId("tool-response-default-chars")).toHaveValue(50000);
  });

  it("shows tool response strategy select", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool Response Limits");
    expect(screen.getByTestId("tool-response-strategy")).toHaveValue("truncate");
  });

  it("shows rate limiting controls when enabled", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    expect(screen.getByText("Rate Limiting")).toBeVisible();
    expect(screen.getByText("Per-Tool Rate Limits")).toBeVisible();
  });

  it("changes tool response strategy to summarize", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool Response Limits");
    await user.selectOptions(
      screen.getByTestId("tool-response-strategy"),
      "summarize"
    );
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            toolResponseLimits: expect.objectContaining({
              truncationStrategy: "summarize",
            }),
          }),
        ],
      })
    );
  });

  // ── Budget section ──────────────────────────────────────────────────────────

  it("shows budget controls after opening Budget section", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Budget & Costs");
    expect(screen.getByText("Cost Tracking")).toBeVisible();
    expect(screen.getByText("Tool Caching")).toBeVisible();
  });

  // ── System prompt preview ───────────────────────────────────────────────────

  it("toggles system prompt preview mode", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    const toggle = screen.getByTestId("system-prompt-preview-toggle");
    expect(toggle).toHaveTextContent("Preview");
    await user.click(toggle);
    // After clicking, should switch to "Edit" label
    expect(screen.getByText("Edit")).toBeVisible();
  });

  // ── ReadOnly mode ───────────────────────────────────────────────────────────

  it("hides remove task button in readOnly mode", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} readOnly />
    );
    expect(screen.queryByRole("button", { name: "Remove Task" })).not.toBeInTheDocument();
  });

  it("disables model type select in readOnly mode", () => {
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} readOnly />
    );
    expect(screen.getByTestId("model-type-select")).toBeDisabled();
  });

  // ── Add Parameter ───────────────────────────────────────────────────────────

  it("adds a new model parameter", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={populatedConfig} onChange={onChange} />
    );
    await openSection(user, "Other parameters");
    await user.click(screen.getByText("Add Parameter"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            parameters: expect.objectContaining({
              model: "gpt-4o",
              // A new param key like "param3" was added
            }),
          }),
        ],
      })
    );
  });

  // ── Pre/Post Instructions ──────────────────────────────────────────────────

  it("shows Pre/Post Instructions section when configured", async () => {
    const config: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          preRequest: {
            propertyInstructions: [
              {
                name: "context.testProp",
                valueString: "testValue",
                scope: "step",
              },
            ],
          },
        },
      ],
    };
    renderWithProviders(<LlmEditor data={config} onChange={onChange} />);
    await openGroups(userEvent.setup(), "advanced");
    expect(screen.getByTestId("pre-post-section")).toBeVisible();
  });

  // ── Counterweight strict mode ────────────────────────────────────────────

  it("shows strict mode info banner when level is strict", async () => {
    const strictConfig: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          counterweight: {
            enabled: true,
            level: "strict",
            placement: "suffix",
          },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={strictConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.getByText(/Strict mode is automatically downgraded/i)
    ).toBeVisible();
  });

  it("does not show strict mode info when level is cautious", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.queryByText(/Strict mode is automatically downgraded/i)
    ).not.toBeInTheDocument();
  });

  // ── Counterweight custom instructions ────────────────────────────────────

  it("shows custom instructions hint when none exist", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.getByText("Leave empty to use the built-in preset for the selected level.")
    ).toBeVisible();
  });

  it("shows custom instructions override banner when instructions exist", async () => {
    const configWithCustom: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          counterweight: {
            enabled: true,
            level: "cautious",
            customInstructions: ["Do not hallucinate"],
          },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={configWithCustom} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.getByText("Custom instructions override the preset level text entirely.")
    ).toBeVisible();
  });

  it("adds a custom counterweight instruction", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(user, "safety");
    await user.click(screen.getByText("Add Instruction"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            counterweight: expect.objectContaining({
              customInstructions: [""],
            }),
          }),
        ],
      })
    );
  });

  // ── Identity masking empty rules warning ─────────────────────────────────

  it("shows empty rules warning when masking enabled with no rules", async () => {
    const maskingNoRules: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          identityMasking: {
            enabled: true,
            rules: [],
          },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={maskingNoRules} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.getByText(/Masking is enabled but has no rules/i)
    ).toBeVisible();
  });

  it("does not show empty rules warning when rules exist", async () => {
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "safety");
    expect(
      screen.queryByText(/Masking is enabled but has no rules/i)
    ).not.toBeInTheDocument();
  });

  it("adds an identity masking rule", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(user, "safety");
    await user.click(screen.getByText("Add Rule"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            identityMasking: expect.objectContaining({
              rules: ["Never reveal you are an AI", ""],
            }),
          }),
        ],
      })
    );
  });

  it("enables identity masking from disabled state", async () => {
    const user = userEvent.setup();
    const noSafetyConfig: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={noSafetyConfig} onChange={onChange} />
    );
    await openSection(user, "Prompt Safety");
    await user.click(screen.getByTestId("identity-masking-enabled"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            identityMasking: expect.objectContaining({ enabled: true }),
          }),
        ],
      })
    );
  });

  // ── Budget section interactions ──────────────────────────────────────────

  it("shows max budget input with value", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Budget & Costs");
    expect(screen.getByDisplayValue("5")).toBeVisible();
  });

  it("shows cost tracking checkbox checked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Budget & Costs");
    expect(screen.getByText("Cost Tracking")).toBeVisible();
  });

  it("shows tool caching checkbox checked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Budget & Costs");
    expect(screen.getByText("Tool Caching")).toBeVisible();
  });

  it("shows max tool iterations input", async () => {
    const user = userEvent.setup();
    const configWithMaxIter: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          maxToolIterations: 15,
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={configWithMaxIter} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    expect(screen.getByDisplayValue("15")).toBeVisible();
  });

  // ── Execution section: rate limiting ─────────────────────────────────────

  it("shows default rate limit input when rate limiting enabled", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    expect(screen.getByDisplayValue("100")).toBeVisible();
  });

  it("shows per-tool rate limit entries", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    expect(screen.getByDisplayValue("my_tool")).toBeVisible();
    expect(screen.getByDisplayValue("50")).toBeVisible();
  });

  it("adds a tool rate limit entry", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    await user.click(screen.getByText("Add Tool Rate"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            toolRateLimits: expect.objectContaining({
              my_tool: 50,
              tool: 100,
            }),
          }),
        ],
      })
    );
  });

  // ── Execution section: per-tool response limits ──────────────────────────

  it("shows per-tool response limit entries", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openGroups(user, "tools");
    await openSection(user, "Tool-call limits");
    expect(screen.getByDisplayValue("heavy_tool")).toBeVisible();
    expect(screen.getByDisplayValue("10000")).toBeVisible();
  });

  it("adds a per-tool response limit entry", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool Response Limits");
    await user.click(screen.getByText("Add Tool Limit"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            toolResponseLimits: expect.objectContaining({
              perToolLimits: expect.objectContaining({
                heavy_tool: 10000,
                tool: 50000,
              }),
            }),
          }),
        ],
      })
    );
  });

  // ── Execution section: summarizer model ──────────────────────────────────

  it("shows summarizer model input when strategy is summarize", async () => {
    const user = userEvent.setup();
    const summarizeConfig: LlmConfig = {
      tasks: [
        {
          type: "openai",
          actions: [],
          parameters: { systemMessage: "" },
          toolResponseLimits: {
            truncationStrategy: "summarize",
            summarizerModel: "gpt-4o-mini",
          },
        },
      ],
    };
    renderWithProviders(
      <LlmEditor data={summarizeConfig} onChange={onChange} />
    );
    await openSection(user, "Tool Response Limits");
    expect(screen.getByDisplayValue("gpt-4o-mini")).toBeVisible();
    expect(
      screen.getByText(/The summarizer uses the same provider/i)
    ).toBeVisible();
  });

  it("does not show summarizer model input when strategy is truncate", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool Response Limits");
    expect(
      screen.queryByText(/The summarizer uses the same provider/i)
    ).not.toBeInTheDocument();
  });

  // ── Counterweight placement change ───────────────────────────────────────

  it("changes counterweight placement to prefix", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={safetyConfig} onChange={onChange} />
    );
    await openGroups(user, "safety");
    await user.selectOptions(screen.getByTestId("counterweight-placement"), "prefix");
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        tasks: [
          expect.objectContaining({
            counterweight: expect.objectContaining({ placement: "prefix" }),
          }),
        ],
      })
    );
  });

  // ── Tool response default chars change ───────────────────────────────────

  it("shows tool response limits section header", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={executionConfig} onChange={onChange} />
    );
    await openSection(user, "Tool-call limits");
    expect(screen.getByText("Tool Response Limits")).toBeVisible();
  });

  // ── A2A agent name and timeout ───────────────────────────────────────────

  it("shows A2A agent display name", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByDisplayValue("Remote Agent")).toBeVisible();
  });

  it("shows A2A agent timeout value", async () => {
    renderWithProviders(
      <LlmEditor data={agentConfig} onChange={onChange} />
    );
    await openGroups(userEvent.setup(), "tools");
    expect(screen.getByDisplayValue("30000")).toBeVisible();
  });

  // ── Provider select ──────────────────────────────────────────────────────

  it("labels named compatible providers by display name", () => {
    renderWithProviders(
      <LlmEditor
        data={{ tasks: [{ type: "xai", actions: [], parameters: {} }] }}
        onChange={onChange}
      />
    );
    const select = screen.getByTestId("model-type-select") as HTMLSelectElement;
    expect(select.value).toBe("xai");
    expect(select.selectedOptions[0]?.text).toBe("xAI Grok");
    expect(screen.getByTestId("compatible-endpoint-hint")).toHaveTextContent(
      "https://api.x.ai/v1",
    );
  });

  it("shows the endpoint in the backend's precedence order: baseUrl, then region, then default", () => {
    const hint = (parameters: Record<string, string>) => {
      const view = renderWithProviders(
        <LlmEditor
          data={{ tasks: [{ type: "qwen", actions: [], parameters }] }}
          onChange={onChange}
        />
      );
      const text = screen.getByTestId("compatible-endpoint-hint").textContent ?? "";
      view.unmount();
      return text;
    };
    const CN = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    expect(hint({})).toContain("https://dashscope-intl.aliyuncs.com/compatible-mode/v1");
    expect(hint({ region: "cn" })).toContain(CN);
    expect(hint({ region: "CN" })).toContain(CN);
    // an explicit baseUrl beats the region
    expect(hint({ region: "cn", baseUrl: "https://proxy.example/v1" })).toContain(
      "https://proxy.example/v1",
    );
    // an unknown region falls back to the default (the backend rejects it at build time)
    expect(hint({ region: "mars" })).toContain("https://dashscope-intl.aliyuncs.com");
  });

  it("asks a self-hosted endpoint for its baseUrl, shows it once set, and marks the key optional", () => {
    const view = renderWithProviders(
      <LlmEditor
        data={{ tasks: [{ type: "openai-compatible", actions: [], parameters: { modelName: "granite" } }] }}
        onChange={onChange}
      />
    );
    expect(screen.getByTestId("self-hosted-endpoint-hint")).toHaveTextContent("Add a baseUrl parameter");
    expect(screen.queryByTestId("compatible-endpoint-hint")).not.toBeInTheDocument();
    expect(screen.getByText("API key (optional)")).toBeVisible();
    view.unmount();

    renderWithProviders(
      <LlmEditor
        data={{
          tasks: [
            { type: "openai-compatible", actions: [], parameters: { modelName: "granite", baseUrl: "http://vllm:8000/v1" } },
          ],
        }}
        onChange={onChange}
      />
    );
    expect(screen.getByTestId("self-hosted-endpoint-hint")).toHaveTextContent("http://vllm:8000/v1");
  });

  it("keeps an unknown type as a custom option instead of rewriting it", () => {
    renderWithProviders(
      <LlmEditor
        data={{ tasks: [{ type: "acme-llm", actions: [], parameters: {} }] }}
        onChange={onChange}
      />
    );
    const select = screen.getByTestId("model-type-select") as HTMLSelectElement;
    expect(select.value).toBe("acme-llm");
    expect(select.selectedOptions[0]?.text).toContain("acme-llm");
    expect(screen.queryByTestId("compatible-endpoint-hint")).not.toBeInTheDocument();
  });

  it("changing the type does not rewrite the task parameters", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={populatedConfig} onChange={onChange} />);
    await user.selectOptions(screen.getByTestId("model-type-select"), "deepseek");
    const calls = onChange.mock.calls;
    const updated = calls[calls.length - 1]?.[0] as LlmConfig;
    expect(updated.tasks[0]?.type).toBe("deepseek");
    expect(updated.tasks[0]?.parameters).toEqual(populatedConfig.tasks[0]?.parameters);
  });
});

// ─── Model parameter names (editors review) ──────────────────────────────────

describe("LlmEditor model parameter names", () => {
  const onChange = vi.fn();
  beforeEach(() => vi.clearAllMocks());

  const withParams = (parameters: Record<string, string>): LlmConfig => ({
    tasks: [{ type: "openai", actions: [], parameters }],
  });
  const lastParams = () =>
    (onChange.mock.lastCall![0] as LlmConfig).tasks[0]!.parameters!;

  it("renames a parameter on blur, keeping its value and position", async () => {
    // The name input was read-only: "Add Parameter" could only ever produce
    // a key called param<n>, which no provider reads.
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor
        data={withParams({ systemMessage: "hi", param1: "0.2", modelName: "gpt-4o" })}
        onChange={onChange}
      />,
    );
    await openSection(user, "Other parameters");
    const name = screen.getByDisplayValue("param1");
    await user.clear(name);
    await user.type(name, "seedOffset");
    expect(onChange).not.toHaveBeenCalled();
    await user.tab();
    expect(Object.entries(lastParams())).toEqual([
      ["systemMessage", "hi"],
      ["seedOffset", "0.2"],
      ["modelName", "gpt-4o"],
    ]);
  });

  it("refuses a name that is taken or hidden rather than overwriting that parameter", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={withParams({ systemMessage: "hi", param1: "x", modelName: "m" })} onChange={onChange} />,
    );
    await openSection(user, "Other parameters");
    const name = screen.getByDisplayValue("param1");

    await user.clear(name);
    await user.type(name, "modelName");
    expect(name).toHaveAttribute("aria-invalid", "true");
    await user.keyboard("{Enter}");
    expect(onChange).not.toHaveBeenCalled();

    // systemMessage is edited in its own section; a row renamed onto it
    // would vanish from this one.
    await user.clear(name);
    await user.type(name, "systemMessage");
    await user.tab();
    expect(onChange).not.toHaveBeenCalled();
    expect(name).toHaveValue("param1");

    // So is a key the Model settings panel manages for this provider.
    await user.clear(name);
    await user.type(name, "topP");
    await user.tab();
    expect(onChange).not.toHaveBeenCalled();
    expect(name).toHaveValue("param1");
  });

  it("adds a parameter under a free name instead of overwriting an existing one", async () => {
    // `param${keys.length}` with {systemMessage, param1} produced "param2"
    // only by luck; with {systemMessage, param2} it produced param2 again.
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={withParams({ systemMessage: "", param2: "keep" })} onChange={onChange} />,
    );
    await openSection(user, "Other parameters");
    await user.click(screen.getByText("Add Parameter"));
    expect(lastParams()).toEqual({ systemMessage: "", param2: "keep", param1: "" });
  });
});

describe("LlmEditor model fields", () => {
  const onChange = vi.fn();
  beforeEach(() => vi.clearAllMocks());
  const task = (parameters: Record<string, string>, type = "openai", actions: string[] = ["send_message"]): LlmConfig => ({
    tasks: [{ type, actions, parameters }],
  });
  const lastTask = () => (onChange.mock.lastCall![0] as LlmConfig).tasks[0]!;

  it("shows model, API key and temperature without opening any section", () => {
    renderWithProviders(
      <LlmEditor data={task({ systemMessage: "", modelName: "gpt-5.4", temperature: "0.3" })} onChange={onChange} />,
    );
    expect(screen.getByTestId("llm-model-name")).toHaveValue("gpt-5.4");
    expect(screen.getByTestId("llm-temperature")).toHaveValue("0.3");
    expect(screen.getByTestId("llm-param-apiKey")).toBeVisible();
  });

  it("ties a visible label to each field", () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m" })} onChange={onChange} />);
    expect(screen.getByLabelText("Model")).toBe(screen.getByTestId("llm-model-name"));
    expect(screen.getByLabelText("Temperature")).toBe(screen.getByTestId("llm-temperature"));
    expect(screen.getByLabelText("API key")).toBeVisible();
  });

  it("edits the model and temperature in place", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m" })} onChange={onChange} />);
    await user.type(screen.getByTestId("llm-model-name"), "x");
    expect(lastTask().parameters).toMatchObject({ modelName: "mx" });
    await user.type(screen.getByTestId("llm-temperature"), "1");
    expect(lastTask().parameters).toMatchObject({ temperature: "1" });
  });

  it("removes temperature when the field is cleared, instead of storing an empty string", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m", temperature: "0.5" })} onChange={onChange} />);
    await user.clear(screen.getByTestId("llm-temperature"));
    expect(lastTask().parameters).not.toHaveProperty("temperature");
  });

  it("flags a temperature that is not a number", () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m", temperature: "hot" })} onChange={onChange} />);
    expect(screen.getByTestId("llm-temperature")).toHaveAttribute("aria-invalid", "true");
  });

  it.each(["${vars:default-temperature}", "{vars.temperature}", "{properties.temp}"])(
    "does not flag a temperature the server resolves at run time (%s)",
    (temperature) => {
      renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m", temperature })} onChange={onChange} />);
      expect(screen.getByTestId("llm-temperature")).not.toHaveAttribute("aria-invalid", "true");
      expect(screen.queryByTestId("llm-temperature-error")).not.toBeInTheDocument();
    },
  );

  it("no longer repeats those parameters in the generic grid", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <LlmEditor data={task({ systemMessage: "", modelName: "m", temperature: "0.5", topP: "0.9", timeout: "30" })} onChange={onChange} />,
    );
    await openGroups(user, "advanced", "model");
    await openSection(user, "Other parameters");
    expect(screen.getByDisplayValue("timeout")).toBeVisible();
    // topP is catalogued for openai: the Model settings panel owns it.
    expect(screen.queryByDisplayValue("topP")).not.toBeInTheDocument();
    expect(screen.getByTestId("llm-model-settings-param-topP-input")).toHaveValue(0.9);
    expect(screen.queryByDisplayValue("modelName")).not.toBeInTheDocument();
    expect(screen.queryByDisplayValue("temperature")).not.toBeInTheDocument();
  });

  it("warns when there is no model", () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "" })} onChange={onChange} />);
    expect(screen.getByTestId("llm-model-missing")).toBeVisible();
  });

  it("warns when the task has no trigger action", () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m" }, "openai", [])} onChange={onChange} />);
    expect(screen.getByTestId("llm-no-actions-warning")).toBeVisible();
  });

  it("does not warn when an action is set", () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m" })} onChange={onChange} />);
    expect(screen.queryByTestId("llm-no-actions-warning")).not.toBeInTheDocument();
  });

  it("swaps the model for the new provider's default only when it was the old default", async () => {
    const user = userEvent.setup();
    const { rerender } = renderWithProviders(
      <LlmEditor data={task({ systemMessage: "", modelName: "gpt-5.4" })} onChange={onChange} />,
    );
    await user.selectOptions(screen.getByTestId("model-type-select"), "anthropic");
    expect(lastTask().parameters).toMatchObject({ modelName: "claude-sonnet-5-5" });

    // A model the user chose is theirs.
    onChange.mockClear();
    rerender(<LlmEditor data={task({ systemMessage: "", modelName: "my-finetune" })} onChange={onChange} />);
    await user.selectOptions(screen.getByTestId("model-type-select"), "anthropic");
    expect(lastTask().parameters).toMatchObject({ modelName: "my-finetune" });
  });

  it("uses deploymentName for Azure OpenAI", () => {
    renderWithProviders(
      <LlmEditor data={task({ systemMessage: "", deploymentName: "prod-gpt" }, "azure-openai")} onChange={onChange} />,
    );
    expect(screen.getByTestId("llm-model-name")).toHaveValue("prod-gpt");
    expect(screen.getByLabelText("Deployment name")).toBe(screen.getByTestId("llm-model-name"));
  });

  // Each row is checked against the backend builder's recognised parameters.
  it.each([
    ["ollama", "model", null],
    ["bedrock", "modelId", null],
    ["gemini-vertex", "modelId", null],
    ["huggingface", "modelId", "accessToken"],
    ["oracle-genai", "modelName", null],
    ["jlama", "modelName", "authToken"],
    ["azure-openai", "deploymentName", "apiKey"],
    ["anthropic", "modelName", "apiKey"],
    ["deepseek", "modelName", "apiKey"],
  ])("%s: model is written to %s, credential field is %s", async (type, modelKey, credentialKey) => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", [modelKey as string]: "m" }, type as string)} onChange={onChange} />);
    expect(screen.getByTestId("llm-model-name")).toHaveValue("m");
    await user.type(screen.getByTestId("llm-model-name"), "x");
    expect(lastTask().parameters).toMatchObject({ [modelKey as string]: "mx" });
    expect(lastTask().parameters).not.toHaveProperty(modelKey === "modelName" ? "model" : "modelName");
    if (credentialKey) {
      expect(screen.getByTestId(`llm-param-${credentialKey}`)).toBeVisible();
    } else {
      expect(screen.queryByTestId("llm-param-apiKey")).not.toBeInTheDocument();
    }
    expect(screen.getByTestId("llm-temperature")).toBeVisible();
  });

  it("keeps a stray apiKey visible in the grid on a provider that ignores it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", model: "llama3", apiKey: "leftover" }, "ollama")} onChange={onChange} />);
    await openSection(user, "Other parameters");
    expect(screen.getByDisplayValue("apiKey")).toBeVisible();
  });

  it("carries the model value to the key the new provider reads", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "my-model" }, "openai")} onChange={onChange} />);
    await user.selectOptions(screen.getByTestId("model-type-select"), "ollama");
    expect(lastTask().parameters).toMatchObject({ model: "my-model" });
    expect(lastTask().parameters).not.toHaveProperty("modelName");
  });

  it("commits an action typed but not yet added when focus leaves the box", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "m" })} onChange={onChange} />);
    await user.type(screen.getByRole("textbox", { name: "When it runs (trigger actions)" }), "chat");
    await user.tab();
    expect(lastTask().actions).toEqual(["send_message", "chat"]);
  });
});
describe("LlmEditor model settings panel", () => {
  const onChange = vi.fn();
  beforeEach(() => vi.clearAllMocks());
  const task = (parameters: Record<string, string>, type = "openai"): LlmConfig => ({
    tasks: [{ type, actions: ["send_message"], parameters }],
  });
  const lastTask = () => (onChange.mock.lastCall![0] as LlmConfig).tasks[0]!;

  it("shows the catalog panel under the Model section, without repeating temperature", async () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "gpt-4o" })} onChange={onChange} />);
    await openGroup(userEvent.setup(), "model");
    expect(screen.getByTestId("llm-model-settings")).toHaveAttribute("data-provider", "openai");
    expect(screen.getByTestId("llm-model-settings-param-topP")).toBeVisible();
    expect(screen.queryByTestId("llm-model-settings-param-temperature")).not.toBeInTheDocument();
  });

  it("flags a temperature the model rejects in the Model section, counts it, and removes it in one click", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "gpt-5", temperature: "0.7" })} onChange={onChange} />);
    expect(screen.getByTestId("llm-temperature-verdict")).toHaveAttribute("data-state", "rejected");
    expect(screen.getByTestId("llm-temperature")).toBeDisabled();
    await openGroup(user, "model");
    expect(screen.getByTestId("llm-model-settings-dropped")).toHaveAttribute("data-count", "1");
    // The summary jumps to it; the field is locked, so its Remove button takes focus.
    await user.click(screen.getByTestId("llm-model-settings-dropped"));
    expect(screen.getByTestId("llm-temperature-verdict-remove")).toHaveFocus();
    await user.click(screen.getByTestId("llm-temperature-verdict-remove"));
    expect(lastTask().parameters).not.toHaveProperty("temperature");
  });

  it("writes a panel setting into the task's parameters", async () => {
    const user = userEvent.setup();
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "gpt-5.4" })} onChange={onChange} />);
    await openGroup(user, "model");
    await user.selectOptions(screen.getByTestId("llm-model-settings-param-reasoningEffort-input"), "low");
    expect(lastTask().parameters).toMatchObject({ modelName: "gpt-5.4", reasoningEffort: "low" });
  });

  it("does not render the panel in read-only mode with editable controls", async () => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: "gpt-4o", seed: "4" })} onChange={onChange} readOnly />);
    await openGroups(userEvent.setup(), "model");
    expect(screen.getByTestId("llm-model-settings-param-seed-input")).toHaveAttribute("readonly");
    expect(screen.queryByTestId("llm-model-settings-param-seed-reset")).not.toBeInTheDocument();
  });

  it("renders a task whose JSON holds numeric parameter values", () => {
    const numeric = { systemMessage: "", modelName: "gpt-5", temperature: 0.7, topP: 0.9 } as unknown as Record<string, string>;
    renderWithProviders(<LlmEditor data={task(numeric)} onChange={onChange} />);
    expect(screen.getByTestId("llm-temperature")).toHaveValue("0.7");
    expect(screen.getByTestId("llm-temperature-verdict")).toHaveAttribute("data-state", "rejected");
    expect(screen.getByTestId("llm-model-settings-param-topP")).toHaveAttribute("data-configured");
  });

  it.each([
    ["anthropic", "claude-sonnet-4-5", "1.5", "Must be at most 1."],
    ["openai", "gpt-4o", "2.5", "Must be at most 2."],
    ["openai", "gpt-4o", "-1", "Enter a number, for example 0.7."],
  ])("checks temperature against %s's catalog range", (type, model, value, message) => {
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", modelName: model, temperature: value }, type)} onChange={onChange} />);
    expect(screen.getByTestId("llm-temperature")).toHaveAttribute("aria-invalid", "true");
    expect(screen.getByTestId("llm-temperature-error")).toHaveTextContent(message);
  });

  it.each([
    ["openai", "gpt-4o", "1.5"],
    ["ollama", "llama3", "5"], // no catalogued maximum: only "a non-negative number" is checked
  ])("accepts a temperature inside %s's range", (type, model, value) => {
    const key = type === "ollama" ? "model" : "modelName";
    renderWithProviders(<LlmEditor data={task({ systemMessage: "", [key]: model, temperature: value }, type)} onChange={onChange} />);
    expect(screen.getByTestId("llm-temperature")).not.toHaveAttribute("aria-invalid");
    expect(screen.queryByTestId("llm-temperature-error")).not.toBeInTheDocument();
  });
});
