import { describe, it, expect } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { ResourceDetailPage } from "@/pages/resource-detail";

function renderLlmPage(id = "res1") {
  return renderPage(
    `/manage/resources/llm/${id}`,
    <ResourceDetailPage />,
    "/manage/resources/:type/:id"
  );
}

/** Expands the named group rows once the page has loaded them. */
async function openGroups(user: ReturnType<typeof userEvent.setup>, ...groups: string[]) {
  for (const group of groups) {
    const toggle = await screen.findByTestId(`llm-group-${group}-toggle`);
    if (toggle.getAttribute("aria-expanded") !== "true") await user.click(toggle);
  }
}

/** Opens a section by its header; one that holds a value is open already. */
async function openSection(user: ReturnType<typeof userEvent.setup>, section: "toolResponses" | "budget") {
  await openGroups(user, section === "budget" ? "cost" : "tools");
  const header = screen.getByTestId(`llm-section-${section}-toggle`);
  if (header.getAttribute("aria-expanded") !== "true") await user.click(header);
  expect(header).toHaveAttribute("aria-expanded", "true");
}

describe("LangChain Editor", () => {
  // ─── Basic Rendering ─────────────────────────────────────────

  it("renders LLM editor with tasks", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("llm-editor")).toBeVisible();
    });
  });

  it("renders task card with model type select", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("llm-task-editor").length).toBeGreaterThan(0);
    });
  });

  it("renders model type dropdown with openai selected", async () => {
    renderLlmPage();
    await waitFor(() => {
      const selects = screen.getAllByTestId("model-type-select");
      expect(selects.length).toBeGreaterThan(0);
      expect((selects[0] as HTMLSelectElement).value).toBe("openai");
    });
  });

  it("renders mode badge as Agent (has tools)", async () => {
    renderLlmPage();
    await waitFor(() => {
      const badges = screen.getAllByTestId("mode-badge");
      expect(badges.length).toBeGreaterThan(0);
      expect(badges[0]).toHaveTextContent("Agent");
    });
  });

  it("renders system prompt content editor", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("system-prompt").length).toBeGreaterThan(0);
    });
  });

  it("renders enable built-in tools checkbox (checked)", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools", "context");
    await waitFor(() => {
      const checkboxes = screen.getAllByTestId("enable-builtin-tools");
      expect(checkboxes.length).toBeGreaterThan(0);
      expect((checkboxes[0] as HTMLInputElement).checked).toBe(true);
    });
  });

  it("renders add task button", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("add-task-btn")).toBeVisible();
    });
  });

  it("renders form tab as default", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("form-view")).toBeVisible();
    });
  });

  it("renders add A2A agent button", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByTestId("add-a2a-agent")).toBeVisible();
    });
  });

  it("renders A2A agent config from mock data", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByTestId("a2a-agent-0")).toBeVisible();
    });
  });

  it("shows A2A Agents section header", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByText("A2A Agents")).toBeVisible();
    });
  });

  it("renders A2A agent URL from mock data", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      const urlInput = screen.getByDisplayValue("https://remote.example.com/a2a/agents/support");
      expect(urlInput).toBeVisible();
    });
  });

  it("renders A2A agent name from mock data", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      const nameInput = screen.getByDisplayValue("Support Agent");
      expect(nameInput).toBeVisible();
    });
  });

  it("renders model cascade section header", async () => {
    renderLlmPage();
    // The collapsed group row names what it holds; opening it shows the section.
    await waitFor(() => {
      const summary = screen.getByTestId("llm-group-reliability-summary");
      expect(summary).toBeVisible();
      expect(summary).toHaveTextContent("Cheap model first (cascade)");
    });
    await openGroups(userEvent.setup(), "reliability");
    const header = screen.getByTestId("llm-section-cascade-toggle");
    expect(header).toBeVisible();
    expect(header).toHaveTextContent("Cheap model first (cascade)");
  });

  it("renders cascade enable toggle checked", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "reliability");
    await waitFor(() => {
      expect(screen.getByTestId("cascade-enable")).toBeVisible();
    });
    const toggle = screen.getByTestId("cascade-enable") as HTMLInputElement;
    expect(toggle.checked).toBe(true);
  });

  it("renders cascade step from mock data", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "reliability");
    await waitFor(() => {
      const model = screen.getByTestId("cascade-step-model-0");
      expect(model).toBeVisible();
      expect(model).toHaveValue("gpt-5.4-mini");
    });
  });

  it("renders budget and costs section header", async () => {
    renderLlmPage();
    // The collapsed group row names what it holds; opening it shows the section.
    await waitFor(() => {
      const summary = screen.getByTestId("llm-group-cost-summary");
      expect(summary).toBeVisible();
      expect(summary).toHaveTextContent("Budget & Costs");
    });
    await openGroups(userEvent.setup(), "cost");
    const header = screen.getByTestId("llm-section-budget-toggle");
    expect(header).toBeVisible();
    expect(header).toHaveTextContent("Budget & Costs");
  });

  it("renders execution section header", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "cost");
    await waitFor(() => {
      const header = screen.getByTestId("llm-section-toolLimits-toggle");
      expect(header).toBeVisible();
      expect(header).toHaveTextContent("Tool-call limits");
    });
  });

  it("renders retry section header", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "reliability");
    await waitFor(() => {
      const header = screen.getByTestId("llm-section-retry-toggle");
      expect(header).toBeVisible();
      expect(header).toHaveTextContent("Retries");
    });
  });

  it("renders RAG section header", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "context");
    await waitFor(() => {
      const header = screen.getByTestId("llm-section-rag-toggle");
      expect(header).toBeVisible();
      expect(header).toHaveTextContent("Knowledge lookup (RAG)");
    });
  });

  // ─── Prompt Safety Section ──────────────────────────────────

  it("renders Prompt Safety section header", async () => {
    renderLlmPage();
    await waitFor(() => {
      const summary = screen.getByTestId("llm-group-safety-summary");
      expect(summary).toBeVisible();
      expect(summary).toHaveTextContent("Prompt Safety");
    });
  });

  it("renders counterweight toggle from mock data (enabled)", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-enabled")).toBeVisible();
    });
    const toggle = screen.getByTestId("counterweight-enabled") as HTMLInputElement;
    expect(toggle.checked).toBe(true);
  });

  it("renders counterweight level dropdown with cautious selected", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-level")).toBeVisible();
    });
    const select = screen.getByTestId("counterweight-level") as HTMLSelectElement;
    expect(select.value).toBe("cautious");
  });

  it("renders identity masking toggle (disabled by default)", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "safety");
    await waitFor(() => {
      expect(screen.getByTestId("identity-masking-enabled")).toBeVisible();
    });
    const toggle = screen.getByTestId("identity-masking-enabled") as HTMLInputElement;
    expect(toggle.checked).toBe(false);
  });

  it("renders tool response strategy dropdown with truncate", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-toolResponses-toggle")).toBeVisible();
    });
    await openSection(user, "toolResponses");
    await waitFor(() => {
      expect(screen.getByTestId("tool-response-strategy")).toBeVisible();
    });
    const select = screen.getByTestId("tool-response-strategy") as HTMLSelectElement;
    expect(select.value).toBe("truncate");
  });

  // ─── RAG Section Interaction Tests ──────────────────────────

  it("renders httpCall RAG input when RAG section is expanded", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools", "context");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-rag-toggle")).toBeVisible();
    });

    await user.click(screen.getByTestId("llm-section-rag-toggle"));

    await waitFor(() => {
      expect(screen.getByTestId("httpcall-rag")).toBeVisible();
    });
  });

  it("renders enable-workflow-rag checkbox when RAG section is expanded", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "context");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-rag-toggle")).toBeVisible();
    });

    await user.click(screen.getByTestId("llm-section-rag-toggle"));

    await waitFor(() => {
      expect(screen.getByTestId("enable-workflow-rag")).toBeVisible();
    });
  });

  it("renders add KB reference button", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "context");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-rag-toggle")).toBeVisible();
    });

    await user.click(screen.getByTestId("llm-section-rag-toggle"));

    await waitFor(() => {
      expect(screen.getByTestId("add-kb-ref")).toBeVisible();
    });
  });

  it("adds a KB reference when button is clicked", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "context");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-rag-toggle")).toBeVisible();
    });

    await user.click(screen.getByTestId("llm-section-rag-toggle"));

    await waitFor(() => {
      expect(screen.getByTestId("add-kb-ref")).toBeVisible();
    });

    await user.click(screen.getByTestId("add-kb-ref"));

    await waitFor(() => {
      expect(screen.getByTestId("kb-name-0")).toBeVisible();
    });
  });

  // ─── Interaction tests ───────────────────────────────────────────────

  it("clicking add task button adds a new task editor", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("add-task-btn")).toBeVisible();
    });

    const initialTasks = screen.getAllByTestId("llm-task-editor").length;
    await user.click(screen.getByTestId("add-task-btn"));

    await waitFor(() => {
      expect(screen.getAllByTestId("llm-task-editor").length).toBe(
        initialTasks + 1
      );
    });
  });

  it("changing model type to azure-openai", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("model-type-select").length).toBeGreaterThan(0);
    });

    const select = screen.getAllByTestId("model-type-select")[0] as HTMLSelectElement;
    await user.selectOptions(select, "azure-openai");

    await waitFor(() => {
      expect(select.value).toBe("azure-openai");
    });
  });

  it("switching to JSON tab shows JSON view", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("tab-json")).toBeVisible();
    });

    await user.click(screen.getByTestId("tab-json"));

    await waitFor(() => {
      expect(screen.getByTestId("json-view")).toBeVisible();
    });
  });

  it("changing counterweight level dropdown to strict", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-level")).toBeVisible();
    });

    const select = screen.getByTestId("counterweight-level") as HTMLSelectElement;
    await user.selectOptions(select, "strict");

    await waitFor(() => {
      expect(select.value).toBe("strict");
    });
  });

  it("toggling identity masking enables it", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "safety");
    await waitFor(() => {
      expect(screen.getByTestId("identity-masking-enabled")).toBeVisible();
    });

    const toggle = screen.getByTestId("identity-masking-enabled") as HTMLInputElement;
    expect(toggle.checked).toBe(false);

    await user.click(toggle);

    await waitFor(() => {
      expect(toggle.checked).toBe(true);
    });
  });

  it("toggling counterweight to disabled", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-enabled")).toBeVisible();
    });

    const toggle = screen.getByTestId("counterweight-enabled") as HTMLInputElement;
    expect(toggle.checked).toBe(true);

    await user.click(toggle);

    await waitFor(() => {
      expect(toggle.checked).toBe(false);
    });
  });

  it("marks dirty indicator when task description is changed", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("llm-task-editor").length).toBeGreaterThan(0);
    });

    // The description input shows "Main AI assistant task" from mock data
    const descInput = screen.getByDisplayValue("Main AI assistant task");
    await user.clear(descInput);
    await user.type(descInput, "Changed description");

    await waitFor(() => {
      expect(screen.getByTestId("dirty-indicator")).toBeVisible();
    });
  });

  it("renders add A2A agent button and clicking it adds an agent row", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("add-a2a-agent")).toBeVisible();
    });

    const initialAgents = screen.getAllByTestId(/^a2a-agent-/).length;
    await user.click(screen.getByTestId("add-a2a-agent"));

    await waitFor(() => {
      expect(screen.getAllByTestId(/^a2a-agent-/).length).toBe(initialAgents + 1);
    });
  });

  it("changing tool response strategy to paginate", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-toolResponses-toggle")).toBeVisible();
    });
    await openSection(user, "toolResponses");
    await waitFor(() => {
      expect(screen.getByTestId("tool-response-strategy")).toBeVisible();
    });

    const select = screen.getByTestId("tool-response-strategy") as HTMLSelectElement;
    await user.selectOptions(select, "paginate");

    await waitFor(() => {
      expect(select.value).toBe("paginate");
    });
  });

  // ─── NEW: Coverage expansion tests ──────────────────────────────────

  it("disables built-in tools checkbox and hides tool selection", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools", "context");
    await waitFor(() => {
      const checkboxes = screen.getAllByTestId("enable-builtin-tools");
      expect((checkboxes[0] as HTMLInputElement).checked).toBe(true);
    });

    await user.click(screen.getAllByTestId("enable-builtin-tools")[0]!);

    await waitFor(() => {
      expect((screen.getAllByTestId("enable-builtin-tools")[0] as HTMLInputElement).checked).toBe(false);
    });
    // Tool selection mode should not be visible when unchecked
    expect(screen.queryByTestId("tool-selection-mode")).not.toBeInTheDocument();
  });

  it("switches to Select Specific tool mode and shows tool chips", async () => {
    userEvent.setup();
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByTestId("tool-mode-specific")).toBeVisible();
    });

    // Mock data has builtInToolsWhitelist: ["calculator", "datetime"]
    // so it's already in "specific" mode
    const specificBtn = screen.getByTestId("tool-mode-specific");
    expect(specificBtn.getAttribute("aria-checked")).toBe("true");

    // The tool chip for "calculator" should be visible and pressed
    expect(screen.getByTestId("tool-chip-calculator")).toBeVisible();
    expect(screen.getByTestId("tool-chip-calculator").getAttribute("aria-pressed")).toBe("true");
  });

  it("clicking All Tools mode clears built-in tool whitelist", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("tool-mode-all")).toBeVisible();
    });

    await user.click(screen.getByTestId("tool-mode-all"));

    await waitFor(() => {
      // All tools info callout should now be visible
      expect(screen.getByTestId("all-tools-info")).toBeVisible();
    });
  });

  it("toggles a tool chip off and on in specific mode", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("tool-chip-calculator")).toBeVisible();
    });

    // Calculator should be selected (aria-pressed=true)
    const chip = screen.getByTestId("tool-chip-calculator");
    expect(chip.getAttribute("aria-pressed")).toBe("true");

    // Click to deselect
    await user.click(chip);

    await waitFor(() => {
      expect(screen.getByTestId("tool-chip-calculator").getAttribute("aria-pressed")).toBe("false");
    });
  });

  // The backend reads an empty whitelist as "no whitelist", i.e. EVERY tool, so
  // deselecting the last chip used to flip the task to all tools.
  it("cannot deselect the last whitelisted tool", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("tool-chip-calculator")).toBeVisible();
    });

    // Mock whitelist is ["calculator", "datetime"]; drop datetime first.
    await user.click(screen.getByTestId("tool-chip-datetime"));
    await waitFor(() => {
      expect(screen.getByTestId("tool-chip-datetime").getAttribute("aria-pressed")).toBe("false");
    });

    const last = screen.getByTestId("tool-chip-calculator");
    expect(last).toBeDisabled();
    await user.click(last);

    expect(screen.getByTestId("tool-chip-calculator").getAttribute("aria-pressed")).toBe("true");
    expect(screen.getByTestId("tool-mode-specific").getAttribute("aria-checked")).toBe("true");
    expect(screen.queryByTestId("all-tools-info")).not.toBeInTheDocument();
  });

  it("unchecks enable-httpcall-tools checkbox", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools", "context");
    await waitFor(() => {
      expect(screen.getByTestId("enable-httpcall-tools")).toBeVisible();
    });

    const checkbox = screen.getByTestId("enable-httpcall-tools") as HTMLInputElement;
    expect(checkbox.checked).toBe(true);

    await user.click(checkbox);

    await waitFor(() => {
      expect(checkbox.checked).toBe(false);
    });
  });

  it("unchecks enable-mcpcall-tools checkbox", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools", "context");
    await waitFor(() => {
      expect(screen.getByTestId("enable-mcpcall-tools")).toBeVisible();
    });

    const checkbox = screen.getByTestId("enable-mcpcall-tools") as HTMLInputElement;
    expect(checkbox.checked).toBe(true);

    await user.click(checkbox);

    await waitFor(() => {
      expect(checkbox.checked).toBe(false);
    });
  });

  it("renders system prompt preview toggle and toggles preview mode", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByTestId("system-prompt-preview-toggle")).toBeVisible();
    });

    // Initially in edit mode
    expect(screen.getByTestId("system-prompt-preview-toggle")).toHaveTextContent("Preview");

    await user.click(screen.getByTestId("system-prompt-preview-toggle"));

    await waitFor(() => {
      expect(screen.getByTestId("system-prompt-preview-toggle")).toHaveTextContent("Edit");
    });
  });

  it("expands Budget & Costs section and shows cost tracking fields", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "cost");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-budget-toggle")).toBeVisible();
    });

    await openSection(user, "budget");

    await waitFor(() => {
      // Verify cost tracking and tool caching labels are visible
      expect(screen.getByText("Cost Tracking")).toBeVisible();
      expect(screen.getByText("Tool Caching")).toBeVisible();
    });
  });

  it("expands Execution section without the removed parallel execution control", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "cost");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-toolLimits-toggle")).toBeVisible();
    });

    await user.click(screen.getByTestId("llm-section-toolLimits-toggle"));

    await waitFor(() => {
      expect(screen.getByText("Max Tool Iterations")).toBeVisible();
    });
    // enableParallelExecution / parallelExecutionTimeoutMs were removed from
    // LlmConfiguration.Task and are read by nothing, so no control is offered.
    expect(screen.queryByTestId("enable-parallel-execution")).not.toBeInTheDocument();
    expect(screen.queryByText("Parallel Tool Execution")).not.toBeInTheDocument();
  });

  it("sets counterweight level to strict and shows strict info note", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-level")).toBeVisible();
    });

    await user.selectOptions(screen.getByTestId("counterweight-level"), "strict");

    await waitFor(() => {
      // Strict mode should show the info warning about batch execution downgrade
      expect(screen.getByText(/automatically downgraded to Cautious/)).toBeVisible();
    });
  });

  it("renders counterweight placement dropdown with suffix selected", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-placement")).toBeVisible();
    });
    const select = screen.getByTestId("counterweight-placement") as HTMLSelectElement;
    expect(select.value).toBe("suffix");
  });

  it("changes counterweight placement to prefix", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "safety");
    await waitFor(() => {
      expect(screen.getByTestId("counterweight-placement")).toBeVisible();
    });

    await user.selectOptions(screen.getByTestId("counterweight-placement"), "prefix");

    await waitFor(() => {
      expect((screen.getByTestId("counterweight-placement") as HTMLSelectElement).value).toBe("prefix");
    });
  });

  it("renders pre/post instructions section", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "advanced");
    await waitFor(() => {
      expect(screen.getByText("Before and after each reply")).toBeVisible();
    });
  });

  it("renders tool response default chars input", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-toolResponses-toggle")).toBeVisible();
    });

    await openSection(user, "toolResponses");

    await waitFor(() => {
      expect(screen.getByTestId("tool-response-default-chars")).toBeVisible();
    });
    const input = screen.getByTestId("tool-response-default-chars") as HTMLInputElement;
    expect(input.value).toBe("50000");
  });

  it("renders tool sources info callout when both sources enabled", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByTestId("tool-sources-info")).toBeVisible();
    });
  });

  it("changes model type to ollama", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("model-type-select").length).toBeGreaterThan(0);
    });

    const select = screen.getAllByTestId("model-type-select")[0] as HTMLSelectElement;
    await user.selectOptions(select, "ollama");

    await waitFor(() => {
      expect(select.value).toBe("ollama");
    });
  });

  it("changes model type to anthropic", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getAllByTestId("model-type-select").length).toBeGreaterThan(0);
    });

    const select = screen.getAllByTestId("model-type-select")[0] as HTMLSelectElement;
    await user.selectOptions(select, "anthropic");

    await waitFor(() => {
      expect(select.value).toBe("anthropic");
    });
  });

  it("renders action tags from mock data (help, chat)", async () => {
    renderLlmPage();
    await waitFor(() => {
      expect(screen.getByText("help")).toBeVisible();
      expect(screen.getByText("chat")).toBeVisible();
    });
  });

  it("renders tool URI from mock data", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "tools");
    await waitFor(() => {
      expect(screen.getByDisplayValue("eddi://ai.labs.apicalls/apicallstore/apicalls/weather?version=1")).toBeVisible();
    });
  });

  it("selecting summarize strategy shows summarizer model input", async () => {
    const user = userEvent.setup();
    renderLlmPage();
    await openGroups(user, "tools");
    await waitFor(() => {
      expect(screen.getByTestId("llm-section-toolResponses-toggle")).toBeVisible();
    });

    await openSection(user, "toolResponses");

    await waitFor(() => {
      expect(screen.getByTestId("tool-response-strategy")).toBeVisible();
    });

    await user.selectOptions(screen.getByTestId("tool-response-strategy"), "summarize");

    await waitFor(() => {
      expect(screen.getByText("Summarizer Model")).toBeVisible();
    });
  });

  it("renders memory section header", async () => {
    renderLlmPage();
    await openGroups(userEvent.setup(), "context");
    await waitFor(() => {
      const header = screen.getByTestId("llm-section-summary-toggle");
      expect(header).toBeVisible();
      expect(header).toHaveTextContent("Summarize older turns");
    });
  });
});
