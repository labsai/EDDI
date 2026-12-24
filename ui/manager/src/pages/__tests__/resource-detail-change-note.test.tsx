import { describe, it, expect } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { ResourceDetailPage } from "@/pages/resource-detail";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";

const PATH = "/manage/resources/llm/res1?wfId=wf1&wfVer=1&agentId=agent1&agentVer=1";
const ROUTE = "/manage/resources/:type/:id";

/** The three writes of a cascade; returns the change headers each one carried. */
function stubCascade(mode: "optional" | "required") {
  const writes: { note: string | null; changeset: string | null; client: string | null }[] = [];
  const write = (location: string) => ({ request }: { request: Request }) => {
    writes.push({
      note: request.headers.get("X-EDDI-Change-Note"),
      changeset: request.headers.get("X-EDDI-Changeset"),
      client: request.headers.get("X-EDDI-Client"),
    });
    return new HttpResponse(null, { status: 200, headers: { Location: location } });
  };
  server.use(
    http.get("*/workspaces", () =>
      HttpResponse.json({ enabled: false, spaces: [], seesEverything: true, changeNotes: { mode, maxLength: 280 } }),
    ),
    http.get("*/workflowstore/workflows/:id", () =>
      HttpResponse.json({
        workflowSteps: [{ config: { uri: "eddi://ai.labs.llm/llmstore/llms/res1?version=1" } }],
      }),
    ),
    http.get("*/agentstore/agents/:id", () =>
      HttpResponse.json({ workflows: ["eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=1"] }),
    ),
    http.put("*/llmstore/llms/:id", write("eddi://ai.labs.llm/llmstore/llms/res1?version=2")),
    http.put("*/workflowstore/workflows/:id", write("eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=2")),
    http.put("*/agentstore/agents/:id", write("eddi://ai.labs.agent/agentstore/agents/agent1?version=2")),
  );
  return writes;
}

async function edit(user: ReturnType<typeof userEvent.setup>) {
  await user.selectOptions(await screen.findByTestId("model-type-select"), "azure-openai");
  await screen.findByTestId("dirty-indicator");
}

describe("ResourceDetailPage: the reason for a change", () => {
  it("goes to every version one save writes, and starts empty again", async () => {
    const writes = stubCascade("optional");
    renderPage(PATH, <ResourceDetailPage />, ROUTE);
    const user = userEvent.setup();
    await edit(user);
    await user.type(screen.getByTestId("change-note-input"), "Move to Azure");
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(writes).toHaveLength(3));
    expect(writes[0]).toEqual({ note: "Move%20to%20Azure", changeset: expect.any(String), client: "manager" });
    expect(writes[1]).toEqual(writes[0]);
    expect(writes[2]).toEqual(writes[0]);
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());
    // A clean editor hides the field; the next edit must show it empty.
    await user.selectOptions(screen.getByTestId("model-type-select"), "anthropic");
    expect(await screen.findByTestId("change-note-input")).toHaveValue("");
  });

  it("writes nothing while a required reason is missing, and keeps the edit", async () => {
    const writes = stubCascade("required");
    renderPage(PATH, <ResourceDetailPage />, ROUTE);
    const user = userEvent.setup();
    await edit(user);
    await waitFor(() => expect(screen.getByTestId("change-note-input")).toBeRequired());
    await user.click(screen.getByTestId("save-btn"));

    expect(await screen.findByTestId("change-note-problem")).toHaveTextContent("Say why");
    expect(writes).toEqual([]);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();

    await user.type(screen.getByTestId("change-note-input"), "because");
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(writes).toHaveLength(3));
  });
});
