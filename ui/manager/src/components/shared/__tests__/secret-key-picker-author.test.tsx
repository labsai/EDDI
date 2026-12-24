import { describe, it, expect, vi, beforeEach } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";
import { listSecretKeys, type SecretKeyUsage } from "@eddi/app-kit/lib/api/secrets";

/**
 * The picker for someone who builds agents but does not manage the vault. The
 * store itself answers them 403, which used to make the dropdown vanish.
 */
describe("SecretKeyPicker — for an editor", () => {
  const onChange = vi.fn();
  let storeCalls = 0;

  beforeEach(() => {
    onChange.mockReset();
    storeCalls = 0;
    server.use(
      http.get("*/secretstore/secrets/*", () => {
        storeCalls++;
        return new HttpResponse(null, { status: 403 });
      }),
      listing([
        { keyName: "locked-key", state: "AGENT_NOT_GRANTED" },
        { keyName: "open-key", state: "AVAILABLE", description: "For everyone" },
        { keyName: "wide-key", state: "NO_HOST_LIMIT" },
      ]),
    );
  });

  function listing(keys: unknown[], incomplete = false, workspacesEnforced = false) {
    return http.get("*/secretstore/keys", () => HttpResponse.json({ keys, incomplete, workspacesEnforced }));
  }

  function renderPicker(props: { value?: string; agentId?: string; usage?: "knowledge-base" | "signing" } = {}, roles = ["eddi-editor"]) {
    return renderWithProviders(
      <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles }}>
        <SecretKeyPicker value={props.value ?? ""} onChange={onChange} agentId={props.agentId} usage={props.usage} />
      </AuthContext.Provider>,
    );
  }

  async function open() {
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("secret-key-picker-vault-btn"));
    return user;
  }

  it("offers an open key, and never asks the admin-only store", async () => {
    renderPicker();
    const user = await open();
    await user.click(await screen.findByTestId("vault-key-open-key"));
    expect(onChange).toHaveBeenCalledWith("${vault:open-key}");
    expect(storeCalls).toBe(0);
  });

  it("does not insert a locked key, and offers a request naming key and agent", async () => {
    renderPicker({ agentId: "agent1" });
    const user = await open();
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue();
    await user.click(await screen.findByTestId("vault-key-locked-key"));
    expect(onChange).not.toHaveBeenCalled();
    expect(await screen.findByTestId("vault-popup-locked")).toHaveTextContent(/reserved for certain agents/i);
    await user.click(screen.getByTestId("vault-popup-locked-copy"));
    expect(writeText).toHaveBeenCalledWith(expect.stringMatching(/agent1.*locked-key/));
  });

  it("asks for the keys of this agent and this use", async () => {
    let query = "";
    server.use(
      http.get("*/secretstore/keys", ({ request }) => {
        query = new URL(request.url).search;
        return HttpResponse.json({ keys: [], incomplete: false });
      }),
    );
    renderPicker({ agentId: "agent1", usage: "signing" });
    await waitFor(() => expect(query).toBe("?usage=signing&agentId=agent1"));
  });

  it("says that a knowledge base needs a key every agent may use", async () => {
    renderPicker({ agentId: "agent1", usage: "knowledge-base" });
    const user = await open();
    await user.click(await screen.findByTestId("vault-key-locked-key"));
    expect(await screen.findByTestId("vault-popup-locked")).toHaveTextContent(/every agent may use/i);
  });

  it("warns about a knowledge base's stored key that not every agent may use", async () => {
    renderPicker({ value: "${vault:locked-key}", usage: "knowledge-base" });
    expect(await screen.findByTestId("secret-key-picker-knowledge-base-locked")).toHaveTextContent(/locked-key.*every agent may use/);
  });

  it("writes the reason into a live region that was there before", async () => {
    renderPicker();
    const user = await open();
    await screen.findByTestId("vault-key-locked-key");
    const region = screen.getByTestId("vault-popup").querySelector('[role="status"]');
    expect(region).toBeEmptyDOMElement();
    await user.click(screen.getByTestId("vault-key-locked-key"));
    await waitFor(() => expect(region).toHaveTextContent(/reserved for certain agents/i));
    expect(region).toBeInTheDocument();
  });

  it("copies over plain http, where the fallback moves the focus, without closing the popup", async () => {
    renderPicker({ value: "vault:half" });
    const user = await open();
    await user.click(await screen.findByTestId("vault-key-locked-key"));
    vi.spyOn(navigator.clipboard, "writeText").mockRejectedValue(new Error("not allowed"));
    let copied = "";
    const exec = vi.fn(() => {
      const area = document.querySelector("textarea")!;
      area.focus();
      copied = area.value;
      return true;
    });
    Object.defineProperty(document, "execCommand", { value: exec, configurable: true });
    try {
      await user.click(screen.getByTestId("vault-popup-locked-copy"));
      await waitFor(() => expect(copied).toMatch(/locked-key.* for an agent/));
      expect(screen.getByTestId("vault-popup")).toBeInTheDocument();
      expect(onChange).not.toHaveBeenCalled();
      exec.mockReturnValue(false);
      await user.click(screen.getByTestId("vault-popup-locked-copy"));
      expect(await screen.findByTestId("vault-popup-locked-request")).toHaveTextContent("locked-key");
    } finally {
      Reflect.deleteProperty(document, "execCommand");
    }
  });

  it("closes the popup when the list fails while it is open, so the reason can be read", async () => {
    let refuse = () => {};
    const gate = new Promise<void>((r) => (refuse = r));
    server.use(
      http.get("*/secretstore/keys", async () => {
        await gate;
        return new HttpResponse(null, { status: 403 });
      }),
    );
    renderPicker();
    await open();
    expect(screen.getByTestId("vault-popup")).toBeInTheDocument();
    refuse();
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable")).toBeInTheDocument();
    expect(screen.queryByTestId("vault-popup")).not.toBeInTheDocument();
  });

  it("points to the Workspaces page where members can store their own keys", async () => {
    server.use(listing([], true, true));
    renderPicker({ value: "sk-fixturefixturefixture" });
    await waitFor(() => expect(screen.getByTestId("secret-key-picker-literal-nudge")).toHaveTextContent(/Workspaces page/));
    await open();
    expect(await screen.findByTestId("vault-popup")).toHaveTextContent(/Workspaces page/);
  });

  it("explains a key without a host limit differently", async () => {
    renderPicker();
    const user = await open();
    await user.click(await screen.findByTestId("vault-key-wide-key"));
    expect(onChange).not.toHaveBeenCalled();
    expect(await screen.findByTestId("vault-popup-locked")).toHaveTextContent(/any server/i);
  });

  it("does not insert a locked key from the keyboard either", async () => {
    renderPicker();
    const user = await open();
    await screen.findByTestId("vault-key-locked-key");
    await waitFor(() => expect(screen.getByTestId("vault-popup-filter")).toHaveFocus());
    await user.keyboard("{ArrowDown}{Enter}");
    expect(await screen.findByTestId("vault-popup-locked")).toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("does not offer to create a secret, in the popup or for a typed key", async () => {
    renderPicker({ value: "sk-fixturefixturefixture" });
    expect(await screen.findByTestId("secret-key-picker-literal-nudge")).toBeInTheDocument();
    expect(screen.queryByTestId("secret-key-picker-literal-vault")).not.toBeInTheDocument();
    await open();
    await screen.findByTestId("vault-key-open-key");
    expect(screen.queryByTestId("vault-popup-create")).not.toBeInTheDocument();
  });

  it("does not call a key missing when locked keys were left out of the list", async () => {
    server.use(listing([], true));
    renderPicker({ value: "${vault:somewhere}" });
    await screen.findByTestId("secret-key-picker-clear");
    await new Promise((r) => setTimeout(r, 100));
    expect(screen.queryByTestId("secret-key-picker-key-missing")).not.toBeInTheDocument();
  });

  it("does call it missing when the list is complete", async () => {
    renderPicker({ value: "${vault:somewhere}" });
    expect(await screen.findByTestId("secret-key-picker-key-missing")).toBeInTheDocument();
  });

  it("says why there is no dropdown when the list is refused", async () => {
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status: 403 })));
    renderPicker();
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable")).toHaveTextContent("${vault:key-name}");
    expect(screen.queryByTestId("secret-key-picker-vault-btn")).not.toBeInTheDocument();
  });

  it("says so when there is no vault, instead of sending the user for a key name", async () => {
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status: 503 })));
    renderPicker();
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable")).toHaveTextContent(/set up the vault/i);
  });

  it("retries a server error, then says that loading failed", async () => {
    let calls = 0;
    server.use(
      http.get("*/secretstore/keys", () => {
        calls++;
        return new HttpResponse(null, { status: 500 });
      }),
    );
    renderPicker();
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable", {}, { timeout: 8000 })).toHaveTextContent(
      /could not be loaded/i,
    );
    expect(calls).toBe(3);
  }, 10_000);

  async function renderAndRefresh(status: number, value = "") {
    const client = new QueryClient();
    render(
      <QueryClientProvider client={client}>
        <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles: ["eddi-editor"] }}>
          <SecretKeyPicker value={value} onChange={onChange} />
        </AuthContext.Provider>
      </QueryClientProvider>,
    );
    const user = await open();
    await screen.findByTestId("vault-key-open-key");
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status })));
    await act(() => client.refetchQueries({ queryKey: ["secrets", "keys"] }));
    return { client, user };
  }

  it("keeps the dropdown when a later refresh fails for a moment", async () => {
    const { client } = await renderAndRefresh(500);
    expect(client.getQueryState(["secrets", "keys", "", "agent"])?.status).toBe("error");
    expect(screen.getByTestId("secret-key-picker-vault-btn")).toBeInTheDocument();
    expect(screen.queryByTestId("secret-key-picker-keys-unavailable")).not.toBeInTheDocument();
    expect(screen.getByTestId("vault-key-open-key")).toBeInTheDocument();
  }, 10_000);

  it("drops the names it had when a later refresh is refused, also if the one after fails", async () => {
    const { client } = await renderAndRefresh(403, "half-typed");
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable")).toHaveTextContent("${vault:key-name}");
    expect(screen.queryByTestId("vault-key-open-key")).not.toBeInTheDocument();
    expect(screen.queryByTestId("secret-key-picker-vault-btn")).not.toBeInTheDocument();
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status: 500 })));
    await act(() => client.refetchQueries({ queryKey: ["secrets", "keys"] }));
    expect(screen.queryByTestId("secret-key-picker-vault-btn")).not.toBeInTheDocument();
    expect(screen.getByTestId("secret-key-picker-input")).toHaveValue("half-typed");
    expect(onChange).not.toHaveBeenCalled();
  }, 10_000);

  it("says why the list is missing beside a reference that is already there", async () => {
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status: 503 })));
    renderPicker({ value: "${vault:open-key}" });
    expect(await screen.findByTestId("secret-key-picker-keys-unavailable")).toBeInTheDocument();
    expect(screen.getByTestId("secret-key-picker-clear")).toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("does not tell an editor to store a typed key themselves", async () => {
    renderPicker({ value: "sk-fixturefixturefixture" });
    expect(await screen.findByTestId("secret-key-picker-literal-nudge")).toHaveTextContent(/ask an administrator to store/i);
  });

  it("falls back to the key list for a token without EDDI roles that the store refuses", async () => {
    renderPicker({}, []);
    await waitFor(() => expect(storeCalls).toBeGreaterThan(0));
    await open();
    expect(await screen.findByTestId("vault-key-open-key")).toBeInTheDocument();
  });
});

/** The default mock has to answer by the rules of `RestSecretKeys`, or editor flows are tested against another server. */
describe("the key listing mock", () => {
  async function states(usage: SecretKeyUsage, agentId?: string) {
    const listing = await listSecretKeys(agentId, usage);
    return Object.fromEntries(listing!.keys.map((k) => [k.keyName, k.state]));
  }

  it("applies grants and host limits as each usage does", async () => {
    // openai-api-key: every agent, no host limit. google-gemini-key: agent5 among others, host limit.
    expect(await states("agent", "agent5")).toMatchObject({
      "openai-api-key": "NO_HOST_LIMIT",
      "google-gemini-key": "AVAILABLE",
    });
    expect(await states("knowledge-base", "agent5")).toMatchObject({ "google-gemini-key": "AGENT_NOT_GRANTED" });
    expect(await states("channel")).toMatchObject({
      "openai-api-key": "NO_HOST_LIMIT",
      "google-gemini-key": "AVAILABLE",
    });
    expect(await states("signing")).toMatchObject({ "openai-api-key": "AVAILABLE", "google-gemini-key": "AVAILABLE" });
  });
});
