import { beforeEach, describe, expect, it } from "vitest";
import { act, screen, waitFor } from "@testing-library/react";
import i18n from "i18next";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import type { AgentApproval, ApprovalOverview } from "@eddi/app-kit/lib/api/knowledge-base-approvals";
import de from "../../../../../packages/app-kit/src/lib/approval-strings/i18n/locales/de.json";
import { RagApprovalsPanel } from "@/components/editors/rag-approvals-panel";

const waiting: AgentApproval = {
  agentId: "a1",
  name: "Helper",
  version: 2,
  current: true,
  deployed: true,
  state: "WAITING",
  changes: [],
  destinations: [{ kind: "MODEL", name: "openai / small", address: "models.example.com" }],
};

let overview: ApprovalOverview;
let calls: string[];

function overviewOf(agents: AgentApproval[], rest: Partial<ApprovalOverview> = {}): ApprovalOverview {
  return { agents, notShown: 0, more: false, mayApprove: true, ...rest };
}

beforeEach(() => {
  calls = [];
  server.use(
    http.get("*/ragstore/rags/kb1/approvals", () => HttpResponse.json(overview)),
    http.put("*/ragstore/rags/kb1/approvals/:agentId", ({ params, request }) => {
      calls.push(`approve ${params.agentId} ${new URL(request.url).search}`);
      overview = overviewOf([{ ...waiting, state: "APPROVED", approvedVersion: 2 }]);
      return HttpResponse.json(overview.agents[0]);
    }),
    http.delete("*/ragstore/rags/kb1/approvals/:agentId", ({ params, request }) => {
      calls.push(`revoke ${params.agentId} ${new URL(request.url).search}`);
      overview = overviewOf([waiting]);
      return new HttpResponse(null, { status: 204 });
    }),
  );
});

describe("the agents of a personal knowledge base", () => {
  it("lets the owner approve an agent and take it back, and says where the text can go", async () => {
    overview = overviewOf([waiting]);
    const user = userEvent.setup();
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);

    const row = await screen.findByTestId("rag-approval-a1-2");
    expect(row).toHaveTextContent("Waiting for your approval");
    expect(row).toHaveTextContent("Model: openai / smallAddress: models.example.com");

    await user.click(screen.getByRole("button", { name: "Approve Helper" }));
    await waitFor(() => expect(screen.getByTestId("rag-approval-a1-2")).toHaveTextContent("Approved"));
    await user.click(screen.getByRole("button", { name: "Take back the approval of Helper" }));
    await waitFor(() => expect(screen.getByTestId("rag-approval-a1-2")).toHaveTextContent("Waiting"));
    expect(calls).toEqual(["approve a1 ?agentVersion=2", "revoke a1 ?agentVersion=2"]);
  });

  it("names the built-in tools and says that they can send text out too, only when there are some", async () => {
    overview = overviewOf([
      { ...waiting, destinations: [{ kind: "BUILT_IN_TOOLS", name: "calculator, websearch" }] },
      { ...waiting, agentId: "a2", destinations: [{ kind: "BUILT_IN_TOOLS" }] },
      { ...waiting, agentId: "a3" },
    ]);
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    const named = await screen.findByTestId("rag-approval-a1-2");
    expect(named).toHaveTextContent("Built-in tools: calculator, websearch");
    expect(named).toHaveTextContent("can send text out too");
    expect(screen.getByTestId("rag-approval-a2-2")).toHaveTextContent("Built-in tools: all of them");
    expect(screen.getByTestId("rag-approval-a3-2")).not.toHaveTextContent("can send text out too");
  });

  it("keeps a name, an address and the settings apart", async () => {
    overview = overviewOf([
      {
        ...waiting,
        destinations: [
          {
            kind: "MODEL",
            name: "openai / small, api.openai.com",
            address: "models.example.com",
            settings: ["region: eu-west-1"],
            ignored: ["baseUrl"],
          },
          { kind: "API", address: "api.example.com" },
        ],
      },
    ]);
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    const names = await screen.findAllByTestId("destination-name");
    expect(names.map((name) => [name.tagName, name.textContent])).toEqual([
      ["BDI", "openai / small, api.openai.com"],
      ["BDI", "api.example.com"],
    ]);
    expect(screen.getByTestId("destination-address")).toHaveTextContent(/^models\.example\.com$/);
    expect(screen.getByTestId("destination-setting")).toHaveTextContent("region: eu-west-1");
    expect(screen.getByTestId("destination-ignored").parentElement).toHaveTextContent(
      "Set, but not used by this model provider: baseUrl",
    );
  });

  it("takes back the approval that is there when the agent changed since", async () => {
    overview = overviewOf([
      { ...waiting, version: 3, state: "CHANGED", approvedVersion: 1, changes: ["PROMPT"] },
      { ...waiting, agentId: "a2", state: "CHANGED", approvedVersion: 2, problem: "Write the values out." },
      { ...waiting, agentId: "a3" },
    ]);
    const user = userEvent.setup();
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    expect(await screen.findByTestId("rag-approve-a1-3")).toBeInTheDocument();
    expect(screen.getByTestId("rag-revoke-a2-2")).toBeInTheDocument();
    expect(screen.queryByTestId("rag-revoke-a3-2")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("rag-revoke-a1-3"));
    await waitFor(() => expect(calls).toEqual(["revoke a1 ?agentVersion=1"]));
  });

  it("says what changed since the approved version", async () => {
    overview = overviewOf([
      { ...waiting, state: "CHANGED", approvedVersion: 1, changes: ["PROMPT", "MODEL_ADDRESS"] },
    ]);
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    expect(await screen.findByTestId("agent-approval-changes")).toHaveTextContent(
      "Changed since version 1, which you approved: the prompt, the address of the model.",
    );
  });

  it("names the snippet or variable that changed", async () => {
    overview = overviewOf([
      {
        ...waiting,
        state: "CHANGED",
        approvedVersion: 2,
        changes: ["SNIPPETS_AND_VARIABLES"],
        changedValues: ["snippets.tone", "vars.model"],
      },
    ]);
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    expect(await screen.findByTestId("agent-approval-changes")).toHaveTextContent(
      "what a prompt snippet or a global variable holds (snippets.tone, vars.model).",
    );
  });

  it("sends back what the owner looked at", async () => {
    overview = overviewOf([{ ...waiting, seen: "v1:abc" }]);
    const user = userEvent.setup();
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    await user.click(await screen.findByTestId("rag-approve-a1-2"));
    await waitFor(() => expect(calls).toEqual(["approve a1 ?agentVersion=2&seen=v1%3Aabc"]));
  });

  it("loads its strings in the language of the app", async () => {
    overview = overviewOf([waiting]);
    try {
      await act(() => i18n.changeLanguage("de"));
      renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
      expect(await screen.findByTestId("rag-approval-a1-2")).toHaveTextContent(de.kbApproval.state.waiting);
    } finally {
      await act(() => i18n.changeLanguage("en"));
    }
  });

  it("offers no approval for a version that cannot have one, and says why", async () => {
    overview = overviewOf([{ ...waiting, problem: "Write the values out." }]);
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    expect(await screen.findByTestId("agent-approval-problem")).toHaveTextContent("Write the values out.");
    expect(screen.queryByTestId("rag-approve-a1-2")).not.toBeInTheDocument();
  });

  it("lets an administrator only take an approval back", async () => {
    overview = overviewOf([waiting, { ...waiting, agentId: "a2", state: "APPROVED" }], { mayApprove: false, notShown: 3 });
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    expect(await screen.findByTestId("rag-revoke-a2-2")).toBeInTheDocument();
    expect(screen.queryByTestId("rag-approve-a1-2")).not.toBeInTheDocument();
    expect(screen.getByTestId("rag-approvals-hidden")).toHaveTextContent("3");
  });

  it("shows the server's reason when an approval is refused", async () => {
    overview = overviewOf([waiting]);
    server.use(
      http.put("*/ragstore/rags/kb1/approvals/:agentId", () =>
        HttpResponse.json({ error: "Write the value out." }, { status: 400 }),
      ),
    );
    const user = userEvent.setup();
    renderWithProviders(<RagApprovalsPanel kbId="kb1" />);
    await user.click(await screen.findByTestId("rag-approve-a1-2"));
    expect(await screen.findByRole("alert")).toHaveTextContent("Write the value out.");
  });
});
