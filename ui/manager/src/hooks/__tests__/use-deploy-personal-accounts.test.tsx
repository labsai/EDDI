import { describe, it, expect, vi, beforeEach } from "vitest";
import { useState } from "react";
import { render, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { createTestQueryClient, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { PersonalAccountApprovalHost } from "@eddi/app-kit/components/agents/personal-account-approval-host";
import { server } from "@eddi/app-kit/test/mocks/server";
import { useDeployWithGrants, type DeployWithGrantsOutcome } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";
import { agentWriteInvalidations } from "@eddi/app-kit/lib/query-keys";
import type { DeploymentNotice, DeploymentPreflight, PersonalAccountUse } from "@eddi/app-kit/lib/api/agents";

/**
 * Deploying an agent that acts with people's own accounts and that nobody has
 * approved: what an administrator and an editor are shown, and what is deployed.
 */

const AGENT = "agent-personal";
const NEEDS_APPROVAL: DeploymentNotice = {
  code: "PERSONAL_ACCOUNTS_NEED_APPROVAL",
  blocking: false,
  message: "This agent acts with people's own accounts (connection 'personal-mail'). An administrator approves it.",
};

function preflight(notices: DeploymentNotice[]): DeploymentPreflight {
  return { agentId: AGENT, version: 3, enforcement: "ENFORCE", checked: true, ready: true, grantIssues: [], notices };
}

const USE: PersonalAccountUse = {
  agentId: AGENT,
  version: 3,
  connections: ["personal-mail"],
  notSavedByAnAuthor: ["agent agent-personal version 3 was saved without an author role"],
  needsApproval: true,
  alsoForwardsSignInToken: true,
};

let calls: string[];

function serve(options: { notices?: DeploymentNotice[]; warnings?: string[]; approval?: () => Response; use?: Partial<PersonalAccountUse> } = {}) {
  server.use(
    http.get("*/administration/:env/deploy/:agentId/preflight", () => {
      calls.push("preflight");
      return HttpResponse.json(preflight(options.notices ?? [NEEDS_APPROVAL]));
    }),
    http.get("*/agentstore/agents/:agentId/personal-accounts", () => {
      calls.push("read");
      return HttpResponse.json({ ...USE, ...options.use });
    }),
    http.post("*/agentstore/agents/:agentId/personal-accounts/approval", ({ request }) => {
      calls.push(`approve v${new URL(request.url).searchParams.get("version")}`);
      return options.approval?.() ?? HttpResponse.json({ agentId: AGENT, approvedVersion: 4, changed: true });
    }),
    http.post("*/administration/:env/deploy/:agentId", ({ request }) => {
      const version = Number(new URL(request.url).searchParams.get("version"));
      calls.push(`deploy v${version}`);
      return HttpResponse.json({
        status: "READY",
        agentId: AGENT,
        version,
        environment: "production",
        ...(options.warnings ? { warnings: options.warnings } : {}),
      });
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
        onClick={() => void deploy({ agentId: AGENT, agentName: "Mail Helper", version: 3 }).then(setOutcome)}
      />
      <span data-testid="outcome">{outcome ? outcome.kind : "pending"}</span>
      <span data-testid="message">{outcome?.kind === "failed" ? (outcome.message ?? "") : ""}</span>
    </div>
  );
}

const EDITOR = { ...GUEST_CONTEXT, method: "keycloak" as const, roles: ["eddi-editor"] };

function renderAsEditor() {
  return render(
    <MemoryRouter>
      <QueryClientProvider client={createTestQueryClient()}>
        <AuthContext.Provider value={EDITOR}>
          <Harness />
          <PersonalAccountApprovalHost />
        </AuthContext.Provider>
      </QueryClientProvider>
    </MemoryRouter>,
  );
}

describe("deploying an agent that acts with people's own accounts", () => {
  beforeEach(() => {
    calls = [];
    window.sessionStorage.clear();
    vi.restoreAllMocks();
  });

  it("an administrator sees what is vouched for, approves, and deploys the approved version", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    const dialog = await screen.findByTestId("personal-account-dialog");
    expect(dialog).toHaveAttribute("role", "dialog");
    expect(await screen.findByTestId("personal-account-connections")).toHaveTextContent("personal-mail");
    expect(screen.getByTestId("personal-account-parts")).toHaveTextContent("saved without an author role");
    // The same approval releases the sign-in token: said before the click.
    expect(screen.getByTestId("personal-account-sign-in-token")).toBeInTheDocument();
    // Nothing is approved or deployed while the question is open.
    expect(calls).toEqual(["preflight", "read"]);

    await user.click(screen.getByTestId("personal-account-approve"));
    const deployApproved = await screen.findByTestId("personal-account-deploy-approved");
    expect(screen.getByTestId("personal-account-approved")).toHaveTextContent("4");
    expect(screen.getByTestId("personal-account-deploy-approved")).toHaveFocus();
    // Approving deploys nothing by itself.
    // (The assessment may be read again: the approval refreshes what is known about the agent.)
    const acted = () => calls.filter((call) => call !== "read");
    expect(acted()).toEqual(["preflight", "approve v3"]);

    await user.click(deployApproved);
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));
    expect(acted()).toEqual(["preflight", "approve v3", "deploy v4"]);
    expect(screen.queryByTestId("personal-account-dialog")).not.toBeInTheDocument();
  });

  it("is usable from the keyboard: the dialog takes focus and Escape cancels without deploying", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    const dialog = await screen.findByTestId("personal-account-dialog");
    await waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));
    await user.keyboard("{Escape}");
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("cancelled"));
    expect(calls).not.toContain("deploy v3");
  });

  it("nobody approves what could not be loaded: a retry shows it first", async () => {
    serve();
    server.use(
      http.get("*/agentstore/agents/:agentId/personal-accounts", () => new HttpResponse(null, { status: 500 }), { once: true }),
    );
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    expect(await screen.findByTestId("personal-account-not-read")).toBeInTheDocument();
    expect(screen.getByTestId("personal-account-approve")).toBeDisabled();

    await user.click(screen.getByTestId("personal-account-retry"));
    expect(await screen.findByTestId("personal-account-connections")).toHaveTextContent("personal-mail");
    expect(screen.queryByTestId("personal-account-not-read")).not.toBeInTheDocument();
    expect(screen.getByTestId("personal-account-approve")).toBeEnabled();
    expect(calls.filter((call) => call.startsWith("approve"))).toEqual([]);
  });

  it("nobody approves while what they were shown is read again", async () => {
    serve();
    const user = userEvent.setup();
    const queryClient = createTestQueryClient();
    render(
      <MemoryRouter>
        <QueryClientProvider client={queryClient}>
          <AuthContext.Provider value={{ ...EDITOR, roles: ["eddi-admin"] }}>
            <Harness />
            <PersonalAccountApprovalHost />
          </AuthContext.Provider>
        </QueryClientProvider>
      </MemoryRouter>,
    );
    await user.click(screen.getByTestId("go"));
    await waitFor(() => expect(screen.getByTestId("personal-account-approve")).toBeEnabled());

    let answer = () => {};
    const held = new Promise<void>((resolve) => (answer = resolve));
    server.use(
      http.get("*/agentstore/agents/:agentId/personal-accounts", async () => {
        await held;
        return HttpResponse.json({ ...USE, connections: ["personal-mail", "personal-files"] });
      }),
    );
    void queryClient.invalidateQueries({ queryKey: ["agents", "personal-accounts"] });
    await waitFor(() => expect(screen.getByTestId("personal-account-approve")).toBeDisabled());
    answer();
    await waitFor(() => expect(screen.getByTestId("personal-account-approve")).toBeEnabled());
    expect(screen.getByTestId("personal-account-connections")).toHaveTextContent("personal-files");
  });

  it("a refused approval is said in the dialog and nothing is deployed", async () => {
    serve({
      approval: () =>
        HttpResponse.json({ error: "Version 3 is not this agent's current version (5)." }, { status: 409 }),
    });
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("personal-account-approve"));

    expect(await screen.findByTestId("personal-account-error")).toHaveTextContent("current version");
    expect(screen.getByTestId("outcome")).toHaveTextContent("pending");
    expect(calls.filter((call) => call.startsWith("deploy"))).toEqual([]);
  });

  it("an editor gets no approve button, a request to copy, and may deploy for their own testing", async () => {
    serve({ warnings: [NEEDS_APPROVAL.message] });
    const user = userEvent.setup();
    // After setup(): user-event installs a clipboard stub of its own.
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);
    const warned = vi.spyOn(toast, "warning");
    renderAsEditor();
    await user.click(screen.getByTestId("go"));

    await screen.findByTestId("personal-account-non-admin");
    expect(screen.queryByTestId("personal-account-approve")).not.toBeInTheDocument();
    await screen.findByTestId("personal-account-connections");

    await user.click(screen.getByTestId("personal-account-copy"));
    expect(writeText).toHaveBeenCalledTimes(1);
    const copied = writeText.mock.calls[0]![0] as string;
    expect(copied).toContain("Mail Helper");
    expect(copied).toContain("personal-mail");
    expect(copied).toContain(`/agentstore/agents/${AGENT}/personal-accounts/approval?version=3`);

    await user.click(screen.getByTestId("personal-account-deploy-unapproved"));
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));
    expect(calls).toEqual(["preflight", "read", "deploy v3"]);
    expect(calls).not.toContain("approve v3");
    // The dialog said it already: the deploy's own warning is not repeated.
    expect(warned).not.toHaveBeenCalled();
  });

  it("whoever the deployment lets approve gets the approve button, whatever the role is called", async () => {
    serve({ use: { mayApprove: true } });
    const user = userEvent.setup();
    renderAsEditor();
    await user.click(screen.getByTestId("go"));

    await user.click(await screen.findByTestId("personal-account-approve"));
    expect(await screen.findByTestId("personal-account-approved")).toHaveTextContent("4");
    expect(screen.queryByTestId("personal-account-non-admin")).not.toBeInTheDocument();
    expect(calls).toContain("approve v3");
  });

  it("an administrator the deployment does not let approve gets the request to copy instead", async () => {
    serve({ use: { mayApprove: false } });
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    await screen.findByTestId("personal-account-non-admin");
    expect(screen.queryByTestId("personal-account-approve")).not.toBeInTheDocument();
  });

  it("an approval that was stored before something failed is offered for deployment, with what went wrong", async () => {
    serve({
      approval: () =>
        HttpResponse.json(
          { error: "Version 4 is approved, but its capabilities were not registered.", approved: true, approvedVersion: 4, deployable: true },
          { status: 500 },
        ),
    });
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("personal-account-approve"));

    expect(await screen.findByTestId("personal-account-approved")).toHaveTextContent("4");
    expect(screen.getByTestId("personal-account-deploy-approved")).toHaveFocus();
    expect(screen.getByTestId("personal-account-error")).toHaveTextContent("capabilities were not registered");
    await user.click(screen.getByTestId("personal-account-deploy-approved"));
    await waitFor(() => expect(calls).toContain("deploy v4"));
  });

  it("one that is stored but not deployable yet is finished by approving the stored version", async () => {
    let attempts = 0;
    serve({
      approval: () =>
        ++attempts === 1
          ? HttpResponse.json(
              { error: "Repeat the approval for version 4.", approved: true, approvedVersion: 4, deployable: false },
              { status: 500 },
            )
          : HttpResponse.json({ agentId: AGENT, approvedVersion: 4, changed: false }),
    });
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("personal-account-approve"));

    expect(await screen.findByTestId("personal-account-error")).toHaveTextContent("Repeat the approval");
    expect(screen.queryByTestId("personal-account-deploy-approved")).toBeNull();
    await user.click(screen.getByTestId("personal-account-approve"));

    expect(await screen.findByTestId("personal-account-approved")).toHaveTextContent("4");
    expect(calls).toContain("approve v3");
    expect(calls).toContain("approve v4");
  });

  it.each([
    ["an approval", undefined],
    ["a failed one", () => HttpResponse.json({ error: "down" }, { status: 500 })],
  ])("%s refreshes the agent and its workflows", async (_, approval) => {
    serve({ approval });
    const invalidated = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("personal-account-approve"));

    const keys = () => invalidated.mock.calls.map(([filters]) => JSON.stringify(filters?.queryKey));
    await waitFor(() => expect(keys()).toContain(JSON.stringify(["workflows"])));
    for (const key of agentWriteInvalidations(AGENT)) expect(keys()).toContain(JSON.stringify(key));
  });

  it("two warnings that only differ late are both shown", async () => {
    const lead = "Deployed, but one of the connections this agent uses to reach other systems is not reachable yet: ";
    serve({ notices: [], warnings: [`${lead}crm`, `${lead}mail`] });
    const warned = vi.spyOn(toast, "warning");
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    await waitFor(() => expect(warned).toHaveBeenCalledTimes(2));
    expect(new Set(warned.mock.calls.map(([, options]) => options?.id)).size).toBe(2);
  });

  it("the same version is not asked about twice, and an approved agent is not asked at all", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));
    await user.click(await screen.findByTestId("personal-account-deploy-unapproved"));
    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));

    // Deployed again, unchanged: the answer stands.
    calls = [];
    await user.click(screen.getByTestId("go"));
    await waitFor(() => expect(calls).toEqual(["preflight", "deploy v3"]));
    expect(screen.queryByTestId("personal-account-dialog")).not.toBeInTheDocument();

    // Approved: the preflight has nothing to say, so nothing is asked.
    serve({ notices: [] });
    calls = [];
    window.sessionStorage.clear();
    await user.click(screen.getByTestId("go"));
    await waitFor(() => expect(calls).toEqual(["preflight", "deploy v3"]));
    expect(screen.queryByTestId("personal-account-dialog")).not.toBeInTheDocument();
  });

  it("a deployment that would be refused is not started, and the reason with its next step is the outcome", async () => {
    serve({
      notices: [
        {
          code: "DEPLOY_NOT_PERMITTED",
          blocking: true,
          message: "This agent uses connection 'crm', which is not shared with you. Ask its owner to share it.",
        },
      ],
    });
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("failed"));
    expect(screen.getByTestId("message")).toHaveTextContent("Ask its owner to share it");
    expect(calls).toEqual(["preflight"]);
  });

  it("what a deployment went through with is shown as a warning that stays", async () => {
    serve({ notices: [], warnings: ["Deployed, but connection 'crm' is not reachable yet."] });
    const warned = vi.spyOn(toast, "warning");
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("go"));

    await waitFor(() => expect(screen.getByTestId("outcome")).toHaveTextContent("deployed"));
    expect(warned).toHaveBeenCalledWith(
      "Deployed, but connection 'crm' is not reachable yet.",
      expect.objectContaining({ duration: Infinity }),
    );
  });
});
