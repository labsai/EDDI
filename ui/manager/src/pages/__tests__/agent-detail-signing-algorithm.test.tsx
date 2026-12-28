import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ThemeProvider } from "@eddi/ui";
import { http, HttpResponse } from "msw";
import { SecurityIdentitySection, type SigningKeyAction } from "@/components/editors/agent-config-sections";
import type { Agent, AgentPublicKey } from "@eddi/app-kit/lib/api/agents";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { AgentDetailPage } from "@/pages/agent-detail";
import { openTab } from "./open-tab";

/**
 * The key panel across signature algorithms: choosing one for a new key, what
 * each key shows, superseding a key, and the minimum signature algorithm.
 */

const ED25519: AgentPublicKey = { version: 1, publicKeyB64: "MCowBQYDK2VwAyEAkeyOne", validFromMs: 1, validUntilMs: 0, algorithm: "Ed25519" };
const ML_DSA_65: AgentPublicKey = { version: 2, publicKeyB64: "MIIHsjALBglghkgBZQMEAxIkeyTwo", validFromMs: 2, validUntilMs: 0, algorithm: "ML-DSA-65" };

function actions(overrides: Partial<SigningKeyAction> = {}): SigningKeyAction {
  return {
    onGenerate: vi.fn(),
    onRevoke: vi.fn(),
    onSupersede: vi.fn(),
    onSetMinimumAlgorithm: vi.fn(),
    pending: false,
    ...overrides,
  };
}

function renderSection(agent: Partial<Agent>, signingKeyAction?: SigningKeyAction) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-signing-algorithm">
        <SecurityIdentitySection agent={{ workflows: [], ...agent }} onChange={vi.fn()} signingKeyAction={signingKeyAction} />
      </ThemeProvider>
    </QueryClientProvider>,
  );
}

function optionNamed(select: HTMLElement, name: string): HTMLOptionElement {
  return within(select).getByRole("option", { name }) as HTMLOptionElement;
}

describe("SecurityIdentitySection — signature algorithm of a new key", () => {
  it("generates ML-DSA-65 by default, and the algorithm chosen when one is", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: {} }, action);
    // No key yet, so the section starts closed.
    await user.click(screen.getByText(/Identity & signing/i));

    await user.click(await screen.findByTestId("generate-signing-key"));
    expect(action.onGenerate).toHaveBeenLastCalledWith("ML-DSA-65");

    await user.selectOptions(screen.getByTestId("signing-key-algorithm-select"), "Ed25519");
    await user.click(screen.getByTestId("generate-signing-key"));
    expect(action.onGenerate).toHaveBeenLastCalledWith("Ed25519");

    await user.selectOptions(screen.getByTestId("signing-key-algorithm-select"), "ML-DSA-87");
    await user.click(screen.getByTestId("generate-signing-key"));
    expect(action.onGenerate).toHaveBeenLastCalledWith("ML-DSA-87");
  });

  it("does not offer an algorithm weaker than the agent's newest key, which the backend would refuse", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ED25519, ML_DSA_65] } }, action);

    const select = await screen.findByTestId("signing-key-algorithm-select");
    expect(optionNamed(select, "Ed25519").disabled).toBe(true);
    expect(optionNamed(select, "ML-DSA-65").disabled).toBe(false);
    expect(optionNamed(select, "ML-DSA-87").disabled).toBe(false);
    expect(select).toHaveValue("ML-DSA-65");
    await user.click(screen.getByTestId("generate-signing-key"));
    expect(action.onGenerate).toHaveBeenLastCalledWith("ML-DSA-65");
  });

  it("moves the preselection up when the agent's newest key is stronger than the default", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ED25519, { ...ML_DSA_65, algorithm: "ML-DSA-87" }] } }, action);

    expect(await screen.findByTestId("signing-key-algorithm-select")).toHaveValue("ML-DSA-87");
    await user.click(screen.getByTestId("generate-signing-key"));
    expect(action.onGenerate).toHaveBeenLastCalledWith("ML-DSA-87");
  });

  it("does not offer an algorithm weaker than the agent's minimum", async () => {
    renderSection({ identity: { keys: [ED25519] }, security: { minimumSignatureAlgorithm: "ML-DSA-87" } }, actions());

    const select = await screen.findByTestId("signing-key-algorithm-select");
    expect(optionNamed(select, "Ed25519").disabled).toBe(true);
    expect(optionNamed(select, "ML-DSA-65").disabled).toBe(true);
    expect(select).toHaveValue("ML-DSA-87");
  });

  it("a revoked newest key still sets the bar, as the backend counts it", async () => {
    renderSection({ identity: { keys: [ED25519, { ...ML_DSA_65, revoked: true }] } }, actions());

    const select = await screen.findByTestId("signing-key-algorithm-select");
    expect(optionNamed(select, "Ed25519").disabled).toBe(true);
  });
});

describe("SecurityIdentitySection — what each key shows", () => {
  it("shows each key's algorithm, and Ed25519 for a key stored before algorithms were recorded", async () => {
    const withoutAlgorithm: AgentPublicKey = { version: 1, publicKeyB64: "MCowBQYDK2VwAyEAkeyOne", validFromMs: 1, validUntilMs: 0 };
    renderSection({ identity: { publicKey: "MCowBQYDK2VwAyEAlegacy", keys: [withoutAlgorithm, ML_DSA_65] } }, actions());

    expect(await screen.findByTestId("signing-key-algorithm-1")).toHaveTextContent("Ed25519");
    expect(screen.getByTestId("signing-key-algorithm-2")).toHaveTextContent("ML-DSA-65");
    expect(screen.getByTestId("signing-key-algorithm-0")).toHaveTextContent("Ed25519");
  });

  it("marks a superseded key, which is not the same as a revoked one", async () => {
    renderSection(
      { identity: { keys: [{ ...ED25519, supersededAtMs: 1_700_000_000_000, validUntilMs: 1_700_000_120_000 }, ML_DSA_65] } },
      actions(),
    );

    expect(await screen.findByTestId("signing-key-superseded-1")).toHaveTextContent("Superseded");
    expect(screen.queryByTestId("signing-key-revoked-1")).not.toBeInTheDocument();
    // Nothing left to supersede on it; revoking stays possible.
    expect(screen.queryByTestId("supersede-signing-key-1")).not.toBeInTheDocument();
    expect(screen.getByTestId("revoke-signing-key-1")).toBeInTheDocument();
  });

  it("shows the algorithm and the state to a user who may not change keys, with no buttons", async () => {
    renderSection({ identity: { keys: [{ ...ED25519, supersededAtMs: 5 }, ML_DSA_65] } });

    expect(await screen.findByTestId("signing-key-algorithm-2")).toHaveTextContent("ML-DSA-65");
    expect(screen.getByTestId("signing-key-superseded-1")).toBeInTheDocument();
    expect(screen.queryByTestId("generate-signing-key")).not.toBeInTheDocument();
    expect(screen.queryByTestId("supersede-signing-key-1")).not.toBeInTheDocument();
    expect(screen.getByTestId("minimum-algorithm-select")).toBeDisabled();
  });
});

describe("SecurityIdentitySection — superseding a key", () => {
  it("offers Supersede only for a key that has a newer current key", async () => {
    renderSection({ identity: { publicKey: "MCowBQYDK2VwAyEAlegacy", keys: [ED25519, ML_DSA_65] } }, actions());

    expect(await screen.findByTestId("supersede-signing-key-1")).toBeInTheDocument();
    expect(screen.getByTestId("supersede-signing-key-0")).toBeInTheDocument();
    // The newest key: the backend refuses it, so it is not offered.
    expect(screen.queryByTestId("supersede-signing-key-2")).not.toBeInTheDocument();
  });

  it("does not offer it while the only newer key is revoked or superseded itself", async () => {
    renderSection({ identity: { keys: [ED25519, { ...ML_DSA_65, revoked: true }] } }, actions());

    await screen.findByTestId("signing-key-algorithm-1");
    expect(screen.queryByTestId("supersede-signing-key-1")).not.toBeInTheDocument();
  });

  it("supersedes only after the admin confirms: it cannot be undone", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ED25519, ML_DSA_65] } }, action);

    await user.click(await screen.findByTestId("supersede-signing-key-1"));
    expect(action.onSupersede).not.toHaveBeenCalled();
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent(/revoke it instead/i);
    await user.click(within(dialog).getByRole("button", { name: "Supersede" }));

    expect(action.onSupersede).toHaveBeenCalledWith(1);
    expect(action.onRevoke).not.toHaveBeenCalled();
  });

  it("marks a superseded legacy key", async () => {
    renderSection({ identity: { publicKey: "MCowBQYDK2VwAyEAlegacy", publicKeySupersededAtMs: 9, keys: [ML_DSA_65] } }, actions());

    expect(await screen.findByTestId("signing-key-superseded-0")).toBeInTheDocument();
    expect(screen.queryByTestId("supersede-signing-key-0")).not.toBeInTheDocument();
  });
});

describe("SecurityIdentitySection — minimum signature algorithm", () => {
  it("shows the agent's minimum, and none when it has none", async () => {
    const user = userEvent.setup();
    const { unmount } = renderSection({}, actions());
    await user.click(screen.getByText(/Identity & signing/i));
    expect(await screen.findByTestId("minimum-algorithm-select")).toHaveValue("none");
    unmount();

    renderSection({ identity: { keys: [ML_DSA_65] }, security: { minimumSignatureAlgorithm: "ML-DSA-65" } }, actions());
    expect(await screen.findByTestId("minimum-algorithm-select")).toHaveValue("ML-DSA-65");
  });

  it("raises it at once", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ML_DSA_65] }, security: { minimumSignatureAlgorithm: "Ed25519" } }, action);

    await user.selectOptions(await screen.findByTestId("minimum-algorithm-select"), "ML-DSA-65");

    expect(action.onSetMinimumAlgorithm).toHaveBeenCalledWith("ML-DSA-65");
  });

  it("asks before lowering or removing it, and sends nothing until the admin confirms", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ML_DSA_65] }, security: { minimumSignatureAlgorithm: "ML-DSA-65" } }, action);

    await user.selectOptions(await screen.findByTestId("minimum-algorithm-select"), "none");
    expect(action.onSetMinimumAlgorithm).not.toHaveBeenCalled();
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Lower" }));

    expect(action.onSetMinimumAlgorithm).toHaveBeenCalledWith("none");
  });

  it("cancelling a lowering changes nothing", async () => {
    const user = userEvent.setup();
    const action = actions();
    renderSection({ identity: { keys: [ML_DSA_65] }, security: { minimumSignatureAlgorithm: "ML-DSA-87" } }, action);

    await user.selectOptions(await screen.findByTestId("minimum-algorithm-select"), "Ed25519");
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));

    expect(action.onSetMinimumAlgorithm).not.toHaveBeenCalled();
    expect(screen.getByTestId("minimum-algorithm-select")).toHaveValue("ML-DSA-87");
  });

  it("is not part of the draft: choosing a value never edits the agent", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    const queryClient = new QueryClient();
    render(
      <QueryClientProvider client={queryClient}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-signing-algorithm">
          <SecurityIdentitySection agent={{ workflows: [], identity: { keys: [ML_DSA_65] } }} onChange={onChange} signingKeyAction={actions()} />
        </ThemeProvider>
      </QueryClientProvider>,
    );

    await user.selectOptions(await screen.findByTestId("minimum-algorithm-select"), "ML-DSA-65");

    expect(onChange).not.toHaveBeenCalled();
  });
});

describe("AgentDetailPage — signing-key requests", () => {
  let requests: URL[];

  beforeEach(() => {
    requests = [];
  });

  /** Records the requests to the three key endpoints, answered as the backend answers them. */
  function recordKeyRequests() {
    const answer = (request: Request, body: object) => {
      requests.push(new URL(request.url));
      return HttpResponse.json(body, { status: 200, headers: { Location: "eddi://ai.labs.agent/agentstore/agents/agent1?version=9" } });
    };
    server.use(
      http.post("*/agentstore/agents/:id/signing-keys", ({ request }) => answer(request, { version: 2, publicKeyB64: "k", validFromMs: 1 })),
      http.post("*/agentstore/agents/:id/signing-keys/:keyVersion/supersede", ({ request }) =>
        answer(request, { version: 0, publicKeyB64: "k", supersededAtMs: 5 }),
      ),
      http.post("*/agentstore/agents/:id/minimum-signature-algorithm/:algorithm", ({ request }) =>
        answer(request, { minimumSignatureAlgorithm: "ML-DSA-65" }),
      ),
    );
  }

  it("sends the algorithm shown, the default included", async () => {
    recordKeyRequests();
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const button = await screen.findByTestId("generate-signing-key");
    await waitFor(() => expect(button).toBeEnabled());
    await user.click(button);
    await waitFor(() => expect(requests).toHaveLength(1));
    expect(requests[0]!.pathname).toMatch(/\/agentstore\/agents\/agent1\/signing-keys$/);
    expect(requests[0]!.searchParams.get("algorithm")).toBe("ML-DSA-65");

    await waitFor(() => expect(screen.getByTestId("generate-signing-key")).toBeEnabled());
    await user.selectOptions(screen.getByTestId("signing-key-algorithm-select"), "Ed25519");
    await user.click(screen.getByTestId("generate-signing-key"));
    await waitFor(() => expect(requests).toHaveLength(2));
    expect(requests[1]!.searchParams.get("algorithm")).toBe("Ed25519");
    expect(requests[1]!.searchParams.get("version")).toBeTruthy();
  });

  it("supersedes the legacy key through its own endpoint, for the version on screen", async () => {
    recordKeyRequests();
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    // The mock agent has the legacy key and key v1: only the legacy key has a newer one.
    const supersede = await screen.findByTestId("supersede-signing-key-0");
    await waitFor(() => expect(supersede).toBeEnabled());
    await user.click(supersede);
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Supersede" }));

    await waitFor(() => expect(requests).toHaveLength(1));
    expect(requests[0]!.pathname).toMatch(/\/agentstore\/agents\/agent1\/signing-keys\/0\/supersede$/);
    expect(requests[0]!.searchParams.get("version")).toBeTruthy();
  });

  it("sets the minimum algorithm through its own endpoint, with the value in the path", async () => {
    recordKeyRequests();
    const user = userEvent.setup();
    renderPage("/manage/agentview/agent1", <AgentDetailPage />, "/manage/agentview/:id");
    await openTab("Safety & approvals");

    const select = await screen.findByTestId("minimum-algorithm-select");
    await waitFor(() => expect(select).toBeEnabled());
    await user.selectOptions(select, "ML-DSA-65");

    await waitFor(() => expect(requests).toHaveLength(1));
    expect(requests[0]!.pathname).toMatch(/\/agentstore\/agents\/agent1\/minimum-signature-algorithm\/ML-DSA-65$/);
    expect(requests[0]!.searchParams.get("version")).toBeTruthy();
  });
});
