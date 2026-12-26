import { beforeEach, describe, expect, it, vi } from "vitest";
import { useState } from "react";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { useDeployWithGrants, type DeployWithGrantsOutcome } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import type { DeploymentNotice } from "@eddi/app-kit/lib/api/agents";

/** Deploying an agent that uses a personal knowledge base its owner has not approved it for. */

const AGENT = "agent-notes";

function notice(mine: boolean, approvable = true): DeploymentNotice {
  return {
    code: "KNOWLEDGE_BASE_NEEDS_APPROVAL",
    blocking: false,
    message: mine ? "Not searched until you approve it." : "Ask its owner to approve it.",
    knowledgeBase: { id: "kb1", name: "Notes", mine, approvable },
  };
}

let calls: string[];
/** The agent and version each list was asked for. */
let asked: string[];

const entry = {
  agentId: AGENT,
  version: 3,
  current: true,
  deployed: false,
  state: "CHANGED",
  approvedVersion: 1,
  changes: ["TOOLS"],
  destinations: [],
  seen: "v1:abc",
};

function serve(notices: DeploymentNotice[], approve: () => Response = () => HttpResponse.json({})) {
  server.use(
    http.get("*/administration/:env/deploy/:agentId/preflight", () =>
      HttpResponse.json({ agentId: AGENT, version: 3, enforcement: "OFF", checked: true, ready: true, grantIssues: [], notices }),
    ),
    http.get("*/ragstore/rags/kb1/approvals", ({ request }) => {
      // As the server: an older version is listed only when it is asked for.
      const params = new URL(request.url).searchParams;
      asked.push(`${params.get("agentId")} v${params.get("agentVersion")}`);
      const newest = { ...entry, version: 4, seen: "v1:newest" };
      const agents = params.get("agentId") === AGENT && params.get("agentVersion") === "3" ? [newest, entry] : [newest];
      return HttpResponse.json({ agents, notShown: 0, more: false, mayApprove: true });
    }),
    http.put("*/ragstore/rags/kb1/approvals/:agentId", ({ request }) => {
      const asked = new URL(request.url).searchParams;
      calls.push(`approve v${asked.get("agentVersion")} ${asked.get("seen")}`);
      return approve();
    }),
    http.post("*/administration/:env/deploy/:agentId", ({ request }) => {
      const version = Number(new URL(request.url).searchParams.get("version"));
      calls.push(`deploy v${version}`);
      const warnings = calls.some((call) => call.startsWith("approve")) ? undefined : notices.map((n) => n.message);
      return HttpResponse.json({ status: "READY", agentId: AGENT, version, environment: "production", warnings });
    }),
  );
}

function Harness() {
  const { deploy } = useDeployWithGrants();
  const [outcome, setOutcome] = useState<DeployWithGrantsOutcome | null>(null);
  return (
    <div>
      <button
        data-testid="go"
        onClick={() => void deploy({ agentId: AGENT, agentName: "Helper", version: 3 }).then(setOutcome)}
      />
      <span data-testid="outcome">{outcome ? outcome.kind : "pending"}</span>
    </div>
  );
}

describe("deploying an agent over a personal knowledge base", () => {
  beforeEach(() => {
    calls = [];
    asked = [];
    window.sessionStorage.clear();
    vi.restoreAllMocks();
  });

  it("the owner sees what changed, and one click approves and deploys the same version", async () => {
    serve([notice(true)]);
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    expect(await screen.findByTestId("agent-approval-changes")).toHaveTextContent("the tools and API calls");
    expect(screen.getByTestId("kb-approval-kb1")).toHaveTextContent("Notes");
    expect(calls).toEqual([]);

    await user.click(screen.getByTestId("kb-approval-approve"));
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));
    expect(calls).toEqual(["approve v3 v1:abc", "deploy v3"]);
    expect(new Set(asked)).toEqual(new Set([`${AGENT} v3`]));
  });

  it("offers to try again only after a failure that can pass", async () => {
    serve([notice(true)]);
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    const list = "*/ragstore/rags/kb1/approvals";
    const open = async (answer: () => Response) => {
      server.use(http.get(list, answer));
      await user.click(screen.getByTestId("go"));
      const said = await screen.findByTestId("kb-approval-not-shown");
      expect(screen.getByTestId("kb-approval-approve")).toBeDisabled();
      const again = screen.queryByTestId("kb-approval-retry") !== null;
      const text = said.textContent;
      await user.click(screen.getByTestId("kb-approval-cancel"));
      await waitFor(() => expect(screen.queryByTestId("kb-approval-dialog")).not.toBeInTheDocument());
      return { again, text };
    };

    expect((await open(() => new HttpResponse(null, { status: 503 }))).again).toBe(true);
    expect((await open(() => HttpResponse.error())).again).toBe(true);
    const refused = await open(() => HttpResponse.json({ error: "Not your knowledge base." }, { status: 403 }));
    expect(refused.again).toBe(false);
    expect(refused.text).toContain("Not your knowledge base.");
    const absent = await open(() => HttpResponse.json({ agents: [], notShown: 0, more: false, mayApprove: true }));
    expect(absent.again).toBe(false);
    expect(absent.text).toContain("You cannot approve this version here");
  });

  it("a version that can no longer be read says why, once, and is not offered again", async () => {
    serve([notice(true)]);
    const broken = { ...entry, seen: null, problem: "Part of this agent version cannot be read." };
    server.use(
      http.get("*/ragstore/rags/kb1/approvals", () =>
        HttpResponse.json({ agents: [broken], notShown: 0, more: false, mayApprove: true }),
      ),
    );
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    expect(await screen.findByTestId("agent-approval-problem")).toHaveTextContent("cannot be read");
    expect(screen.queryByTestId("kb-approval-not-shown")).not.toBeInTheDocument();
    expect(screen.getByTestId("kb-approval-approve")).toBeDisabled();
  });

  it("nothing is approved while what it covers cannot be shown, and it can be read again", async () => {
    serve([notice(true)]);
    server.use(http.get("*/ragstore/rags/kb1/approvals", () => new HttpResponse(null, { status: 500 }), { once: true }));
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    expect(await screen.findByTestId("kb-approval-not-shown")).toHaveTextContent("could not be loaded");
    expect(screen.getByTestId("kb-approval-approve")).toBeDisabled();
    expect(screen.getByTestId("kb-approval-deploy-unapproved")).toBeEnabled();

    await user.click(screen.getByTestId("kb-approval-retry"));
    await waitFor(() => expect(screen.getByTestId("kb-approval-approve")).toBeEnabled());
    expect(screen.queryByTestId("kb-approval-not-shown")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("kb-approval-approve"));
    await waitFor(() => expect(calls).toEqual(["approve v3 v1:abc", "deploy v3"]));
  });

  it("without approval it deploys, says nothing twice, and does not ask about the same version again", async () => {
    serve([notice(true)]);
    const warned = vi.spyOn(toast, "warning");
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("kb-approval-deploy-unapproved"));
    await waitFor(() => expect(calls).toEqual(["deploy v3"]));

    await user.click(screen.getByTestId("go"));
    await waitFor(() => expect(calls).toEqual(["deploy v3", "deploy v3"]));
    expect(screen.queryByTestId("kb-approval-dialog")).not.toBeInTheDocument();
    expect(warned).not.toHaveBeenCalled();
  });

  it("a refused approval is said in the dialog and nothing is deployed", async () => {
    serve([notice(true)], () => HttpResponse.json({ error: "Write the value out." }, { status: 400 }));
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("kb-approval-approve"));
    expect(await screen.findByTestId("kb-approval-error")).toHaveTextContent("Write the value out.");
    expect(calls).toEqual(["approve v3 v1:abc"]);
  });

  it("a version that cannot be approved offers no approval", async () => {
    serve([notice(true, false)]);
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await screen.findByTestId("kb-approval-dialog");
    expect(screen.queryByTestId("kb-approval-approve")).not.toBeInTheDocument();
  });

  it("anybody else is not asked, and is warned whom to ask", async () => {
    serve([notice(false)]);
    const warned = vi.spyOn(toast, "warning").mockReturnValue("t");
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));
    expect(screen.queryByTestId("kb-approval-dialog")).not.toBeInTheDocument();
    await waitFor(() => expect(warned).toHaveBeenCalledWith("Ask its owner to approve it.", expect.anything()));
  });
});
