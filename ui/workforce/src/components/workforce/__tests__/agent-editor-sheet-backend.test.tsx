import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { delay, http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AgentEditorSheet } from "@/components/workforce/agent-editor-sheet";

/**
 * The shared mock reads a missing agent version as 1 and is happy with any step
 * type, which is how two defects passed every test:
 *
 * - `GET /agentstore/agents/{id}` without `?version=` answers 400 on EDDI (the
 *   version is required, RestVersionInfo.read), so the sheet never opened.
 * - Stored workflow step types carry the scheme (`eddi://ai.labs.llm`, or the
 *   pre-v6 `eddi://ai.labs.langchain`); matching the bare `ai.labs.llm` found no
 *   LLM step, so the System Prompt field was always empty and an edit to it
 *   was dropped on save.
 *
 * These handlers answer the way the backend does.
 */
const AGENT = "agent-x";
const WORKFLOW = "wf-x";
const LLM = "llm-x";

function backend(stepType: string) {
  const agentReads: (string | null)[] = [];
  server.use(
    http.get("*/agentstore/agents/descriptors", () =>
      HttpResponse.json([
        {
          resource: `eddi://ai.labs.agent/agentstore/agents/${AGENT}?version=3`,
          name: "Analyst",
          description: "",
          createdOn: 1,
          lastModifiedOn: 1,
        },
      ]),
    ),
    http.get(`*/agentstore/agents/${AGENT}`, ({ request }) => {
      const version = new URL(request.url).searchParams.get("version");
      agentReads.push(version);
      if (!version) {
        return HttpResponse.json({ error: "argument version must not be null" }, { status: 400 });
      }
      return HttpResponse.json({
        workflows: [`eddi://ai.labs.workflow/workflowstore/workflows/${WORKFLOW}?version=2`],
        description: "Finds things out",
      });
    }),
    http.get(`*/workflowstore/workflows/${WORKFLOW}`, () =>
      HttpResponse.json({
        workflowSteps: [
          { type: "eddi://ai.labs.parser", extensions: {}, config: {} },
          { type: stepType, extensions: {}, config: { uri: `eddi://ai.labs.llm/llmstore/llms/${LLM}?version=5` } },
        ],
      }),
    ),
    http.get(`*/llmstore/llms/${LLM}`, () =>
      HttpResponse.json({
        tasks: [{ actions: ["send_message"], type: "openai", parameters: { systemMessage: "You are a careful analyst." } }],
      }),
    ),
  );
  return agentReads;
}

describe("AgentEditorSheet against the backend's answers", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  // The version is a stand-in 1 until the descriptor search answers. A prompt
  // resolved at version 1 before that was synced into the field and kept: the
  // sheet opened dirty with an old prompt, and Save wrote it back.
  it("shows the prompt of the version it edits even when the descriptor search is the slow read", async () => {
    const agentReads: (string | null)[] = [];
    server.use(
      http.get("*/agentstore/agents/descriptors", async () => {
        await delay(150);
        return HttpResponse.json([
          { resource: `eddi://ai.labs.agent/agentstore/agents/${AGENT}?version=3`, name: "Analyst", description: "", createdOn: 1, lastModifiedOn: 1 },
        ]);
      }),
      http.get(`*/agentstore/agents/${AGENT}`, ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        agentReads.push(version);
        if (!version) return HttpResponse.json({ error: "argument version must not be null" }, { status: 400 });
        return HttpResponse.json({
          workflows: [`eddi://ai.labs.workflow/workflowstore/workflows/${WORKFLOW}?version=${version === "1" ? 1 : 2}`],
          description: "Finds things out",
        });
      }),
      http.get(`*/workflowstore/workflows/${WORKFLOW}`, ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        return HttpResponse.json({
          workflowSteps: [
            { type: "eddi://ai.labs.llm", extensions: {}, config: { uri: `eddi://ai.labs.llm/llmstore/llms/${LLM}?version=${version === "1" ? 1 : 5}` } },
          ],
        });
      }),
      http.get(`*/llmstore/llms/${LLM}`, ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        const systemMessage = version === "1" ? "The first prompt." : "You are a careful analyst.";
        return HttpResponse.json({ tasks: [{ actions: ["send_message"], type: "openai", parameters: { systemMessage } }] });
      }),
    );
    renderWithProviders(<AgentEditorSheet agentId={AGENT} onClose={vi.fn()} />);

    await waitFor(() => expect(screen.getByDisplayValue("You are a careful analyst.")).toBeInTheDocument());
    expect(screen.queryByDisplayValue("The first prompt.")).not.toBeInTheDocument();
    // Nothing is read at the stand-in version.
    expect(agentReads).not.toContain("1");
  });

  // A rule-based agent has no LLM step: what was typed into the field was
  // dropped on save, and the field showed the previous agent's prompt.
  it("offers no prompt field for an agent without an LLM step, and does not show the previous agent's", async () => {
    backend("eddi://ai.labs.llm");
    const { rerender } = renderWithProviders(<AgentEditorSheet agentId={AGENT} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByDisplayValue("You are a careful analyst.")).toBeInTheDocument());

    server.use(
      http.get("*/agentstore/agents/descriptors", () =>
        HttpResponse.json([
          { resource: "eddi://ai.labs.agent/agentstore/agents/agent-rules?version=1", name: "Greeter", description: "", createdOn: 1, lastModifiedOn: 1 },
        ]),
      ),
      http.get("*/agentstore/agents/agent-rules", () =>
        HttpResponse.json({ workflows: ["eddi://ai.labs.workflow/workflowstore/workflows/wf-rules?version=1"], description: "" }),
      ),
      http.get("*/workflowstore/workflows/wf-rules", () =>
        HttpResponse.json({
          workflowSteps: [
            { type: "eddi://ai.labs.parser", extensions: {}, config: {} },
            { type: "eddi://ai.labs.rules", extensions: {}, config: { uri: "eddi://ai.labs.rules/rulestore/rulesets/rs1?version=1" } },
          ],
        }),
      ),
    );
    rerender(<AgentEditorSheet agentId="agent-rules" onClose={vi.fn()} />);

    expect(await screen.findByTestId("agent-system-prompt-none")).toBeInTheDocument();
    const field = screen.getByRole("textbox", { name: /system prompt/i });
    expect(field).toBeDisabled();
    expect(field).toHaveValue("");
  });

  // Closed and reopened with every read cached: the per-agent reset must not
  // blank the prompt the sync just filled, or a description-only save writes "".
  it("still shows the prompt when the same agent is closed and reopened from the cache", async () => {
    backend("eddi://ai.labs.llm");
    const { rerender } = renderWithProviders(<AgentEditorSheet agentId={AGENT} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByDisplayValue("You are a careful analyst.")).toBeInTheDocument());

    rerender(<AgentEditorSheet agentId={null} onClose={vi.fn()} />);
    rerender(<AgentEditorSheet agentId={AGENT} onClose={vi.fn()} />);

    await waitFor(() => expect(screen.getByDisplayValue("You are a careful analyst.")).toBeInTheDocument());
  });

  it.each([["eddi://ai.labs.llm"], ["eddi://ai.labs.langchain"], ["ai.labs.llm"]])(
    "opens the agent at its version and shows the system prompt of a %s step",
    async (stepType) => {
      const agentReads = backend(stepType);
      renderWithProviders(<AgentEditorSheet agentId={AGENT} onClose={vi.fn()} />);

      await waitFor(() => expect(screen.getByDisplayValue("You are a careful analyst.")).toBeInTheDocument());
      expect(screen.queryByText(/Failed to load agent data/i)).not.toBeInTheDocument();
      // Never the version-less read the backend refuses.
      expect(agentReads).not.toContain(null);
      expect(agentReads).toContain("3");
    },
  );
});
