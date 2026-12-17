import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { GrantRequiredDialog } from "@eddi/app-kit/components/secrets/grant-required-dialog";
import { server } from "@eddi/app-kit/test/mocks/server";
import type { GrantRequest } from "@eddi/app-kit/hooks/use-deploy-with-grants";

/*
 * A request replaced while its grant is being written. The dialog remounts its
 * body when the request's key changes (here: offerAllowAll, so a replacement
 * that does not offer "allow every agent" never inherits a tick from the one
 * before). The write the superseded body started keeps running, so the busy
 * state must outlive that body: the newer body stays disabled, Escape does not
 * cancel, and the old write's `finally` must not clear a busy state it no
 * longer owns.
 */
const KEY = "operator-model-key";
const AGENT = "agent-new";

const first: GrantRequest = {
  agentId: AGENT,
  version: 1,
  environment: "production",
  enforcement: "ENFORCE",
  source: "preflight",
  issues: [{ tenantId: "default", keyName: KEY, reference: `\${vault:${KEY}}`, allowedAgents: ["agent5"] }],
};
const replacement: GrantRequest = { ...first, offerAllowAll: false };

describe("GrantRequiredDialog — a request replaced mid-write", () => {
  it("stays busy until the superseded body's write ends", async () => {
    let release!: () => void;
    const gate = new Promise<void>((r) => (release = r));
    const writes: string[] = [];
    server.use(
      http.post("*/secretstore/secrets/:tenantId/:keyName/grant/agents/:agentId", async ({ request, params }) => {
        const dryRun = new URL(request.url).searchParams.get("dryRun") === "true";
        if (!dryRun) {
          writes.push(String(params.agentId));
          await gate;
        }
        return HttpResponse.json({
          reference: `\${vault:${params.keyName}}`,
          tenantId: params.tenantId,
          keyName: params.keyName,
          dryRun,
          changed: true,
          allowedAgents: ["agent5", params.agentId],
          previousAllowedAgents: ["agent5"],
          grantsAllAgents: false,
          agentsLosingAccess: [],
        });
      }),
    );
    const onDecision = vi.fn();
    const user = userEvent.setup();
    const { rerender } = renderWithProviders(<GrantRequiredDialog request={first} onDecision={onDecision} />);

    await user.click(await screen.findByTestId("grant-required-confirm"));
    await waitFor(() => expect(writes).toEqual([AGENT]));

    // Replaced while the write is in flight: the body remounts.
    rerender(<GrantRequiredDialog request={replacement} onDecision={onDecision} />);
    expect(screen.getByTestId("grant-required-cancel")).toBeDisabled();
    expect(screen.getByTestId("grant-required-confirm")).toBeDisabled();
    await user.keyboard("{Escape}");
    expect(onDecision).not.toHaveBeenCalled();

    // Once the superseded write ends, the newer body is usable again.
    release();
    await waitFor(() => expect(screen.getByTestId("grant-required-cancel")).toBeEnabled());
    expect(screen.getByTestId("grant-required-confirm")).toBeEnabled();
    // The replacement never offered "allow every agent", so nothing inherited a tick.
    expect(screen.queryByTestId("grant-required-allow-all")).not.toBeInTheDocument();
  });
});
