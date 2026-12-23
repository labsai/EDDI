import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";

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

  function listing(keys: unknown[], incomplete = false) {
    return http.get("*/secretstore/keys", () => HttpResponse.json({ keys, incomplete }));
  }

  function renderPicker(props: { value?: string; agentId?: string } = {}, roles = ["eddi-editor"]) {
    return renderWithProviders(
      <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles }}>
        <SecretKeyPicker value={props.value ?? ""} onChange={onChange} agentId={props.agentId} />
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
    await screen.findByText("somewhere");
    await new Promise((r) => setTimeout(r, 100));
    expect(screen.queryByTitle(/not found in the vault/i)).not.toBeInTheDocument();
  });

  it("does call it missing when the list is complete", async () => {
    renderPicker({ value: "${vault:somewhere}" });
    expect(await screen.findByTitle(/not found in the vault/i)).toBeInTheDocument();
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
    expect(calls).toBeGreaterThan(0);
  }, 10_000);

  it("keeps the dropdown when a later refresh fails", async () => {
    const client = new QueryClient();
    render(
      <QueryClientProvider client={client}>
        <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles: ["eddi-editor"] }}>
          <SecretKeyPicker value="" onChange={onChange} />
        </AuthContext.Provider>
      </QueryClientProvider>,
    );
    await open();
    await screen.findByTestId("vault-key-open-key");
    server.use(http.get("*/secretstore/keys", () => new HttpResponse(null, { status: 403 })));
    await client.refetchQueries({ queryKey: ["secrets", "keys"] });
    expect(client.getQueryState(["secrets", "keys", ""])?.status).toBe("error");
    expect(screen.getByTestId("secret-key-picker-vault-btn")).toBeInTheDocument();
    expect(screen.queryByTestId("secret-key-picker-keys-unavailable")).not.toBeInTheDocument();
    expect(screen.getByTestId("vault-key-open-key")).toBeInTheDocument();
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
