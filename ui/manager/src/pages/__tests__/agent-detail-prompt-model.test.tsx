import { afterEach, describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { PromptModelCard } from "@/components/agents/prompt-model-card";

const LLM_URI = "eddi://ai.labs.llm/llmstore/llms/llmA?version=2";

function workflow(steps: object[]) {
  server.use(http.get("*/workflowstore/workflows/:id", () => HttpResponse.json({ workflowSteps: steps })));
}
function llm(tasks: object[]) {
  server.use(http.get("*/llmstore/llms/:id", () => HttpResponse.json({ tasks })));
}
const llmStep = { type: "eddi://ai.labs.llm", extensions: {}, config: { uri: LLM_URI } };

function renderCard(props: Partial<Parameters<typeof PromptModelCard>[0]> = {}) {
  return renderPage(
    "/",
    <PromptModelCard
      agentId="agent1"
      agentVersion={4}
      workflowUris={["eddi://ai.labs.workflow/workflowstore/workflows/wfA?version=3"]}
      workflowsEdited={false}
      readOnly={false}
      {...props}
    />,
  );
}

afterEach(() => server.resetHandlers());

describe("Prompt & model card", () => {
  it("shows provider, model, prompt and tools, and links to the step's editor in the agent's context", async () => {
    workflow([llmStep, { type: "eddi://ai.labs.apicalls", extensions: {}, config: {} }]);
    llm([
      {
        id: "t",
        type: "openai",
        parameters: { modelName: "gpt-x", systemMessage: "Be kind.", apiKey: "sk-live-secret" },
        enableBuiltInTools: true,
        builtInToolsWhitelist: ["calculator"],
        tools: ["eddi://ai.labs.apicalls/apicallstore/apicalls/a?version=1"],
      },
    ]);
    renderCard();
    const task = await screen.findByTestId("prompt-model-task");
    expect(task).toHaveTextContent("OpenAI");
    expect(task).toHaveTextContent("gpt-x");
    expect(task).toHaveTextContent("Be kind.");
    expect(task).toHaveTextContent("Built-in tools: 1");
    // A legacy `tools` entry is not resolved by the server, so it is no tool.
    expect(task).not.toHaveTextContent("API tools");
    expect(task).toHaveTextContent("workflow’s API calls");
    expect(screen.queryByText(/sk-live-secret/)).not.toBeInTheDocument();

    const edit = screen.getByTestId("prompt-model-edit");
    expect(edit).toHaveTextContent("Edit prompt & model");
    expect(edit).toHaveAttribute("href", "/manage/resources/llm/llmA?version=2&wfId=wfA&wfVer=3&agentId=agent1&agentVer=4");
  });

  it("shows a vault reference as it is, and offers View to a read-only viewer", async () => {
    workflow([llmStep]);
    llm([{ type: "openai", parameters: { modelName: "${vars:model}" } }]);
    renderCard({ readOnly: true });
    expect(await screen.findByTestId("prompt-model-task")).toHaveTextContent("${vars:model}");
    expect(screen.getByTestId("prompt-model-edit")).toHaveTextContent("View prompt & model");
  });

  it("counts API calls and MCP tools of the agent's other workflows, and respects the task's switches", async () => {
    server.use(
      http.get("*/workflowstore/workflows/:id", ({ params }) =>
        HttpResponse.json({
          workflowSteps:
            params.id === "wfA"
              ? [llmStep]
              : [
                  { type: "eddi://ai.labs.apicalls", extensions: {}, config: {} },
                  { type: "eddi://ai.labs.mcpcalls", extensions: {}, config: {} },
                ],
        }),
      ),
    );
    llm([{ type: "openai", enableMcpCallTools: false }]);
    renderCard({
      workflowUris: ["wfA", "wfB"].map((id) => `eddi://ai.labs.workflow/workflowstore/workflows/${id}?version=3`),
    });
    const task = await screen.findByTestId("prompt-model-task");
    expect(task).toHaveTextContent("workflow’s API calls");
    expect(task).not.toHaveTextContent("MCP tools");
  });

  it("lists every task and step of a multi-step workflow", async () => {
    workflow([llmStep, { ...llmStep, config: { uri: "eddi://ai.labs.llm/llmstore/llms/llmB?version=1" } }]);
    llm([{ type: "openai" }, { type: "anthropic" }]);
    renderCard();
    // Each configuration loads on its own.
    await waitFor(() => expect(screen.getAllByTestId("prompt-model-task")).toHaveLength(4));
    expect(screen.getAllByTestId("prompt-model-step")).toHaveLength(2);
    expect(screen.getAllByTestId("prompt-model-edit")).toHaveLength(2);
  });

  it("says so for a rule-based agent and links to the workflow", async () => {
    workflow([{ type: "eddi://ai.labs.rules", extensions: {}, config: {} }]);
    renderCard();
    const note = await screen.findByTestId("prompt-model-no-llm");
    expect(within(note).getByTestId("prompt-model-workflow-link")).toHaveAttribute(
      "href",
      "/manage/workflowview/wfA?version=3&agentId=agent1&agentVer=4",
    );
  });

  it("says so for an agent without a workflow", async () => {
    renderCard({ workflowUris: [] });
    expect(await screen.findByTestId("prompt-model-no-workflow")).toBeInTheDocument();
  });

  it("shows an inline configuration and links to the workflow instead of an editor", async () => {
    workflow([{ type: "eddi://ai.labs.llm", extensions: {}, config: { tasks: [{ type: "ollama", parameters: { model: "llama" } }] } }]);
    renderCard();
    expect(await screen.findByTestId("prompt-model-task")).toHaveTextContent("llama");
    expect(screen.getByTestId("prompt-model-inline-link")).toBeInTheDocument();
    expect(screen.queryByTestId("prompt-model-edit")).not.toBeInTheDocument();
  });

  it("explains a refused configuration without offering a retry", async () => {
    workflow([llmStep]);
    server.use(http.get("*/llmstore/llms/:id", () => new HttpResponse(null, { status: 403 })));
    renderCard();
    const error = await screen.findByTestId("prompt-model-error");
    expect(error).toHaveTextContent("do not have access");
    expect(within(error).queryByRole("button")).not.toBeInTheDocument();
  });

  it("offers a retry for a configuration that failed to load", async () => {
    server.use(http.get("*/workflowstore/workflows/:id", () => new HttpResponse(null, { status: 500 })));
    renderCard();
    const error = await screen.findByTestId("prompt-model-error");
    const retry = within(error).getByTestId("prompt-model-error-retry");
    expect(retry).toHaveTextContent(/^Retry$/);
    expect(within(error).getByRole("button")).toBe(retry);
    expect(screen.queryByTestId("prompt-model-no-llm")).not.toBeInTheDocument();
  });

  it("warns that unsaved workflow edits are not reflected", async () => {
    renderCard({ workflowUris: [], workflowsEdited: true });
    expect(await screen.findByTestId("prompt-model-unsaved")).toBeInTheDocument();
  });
});
