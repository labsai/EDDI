import { describe, expect, it, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import { healthConfigErrors, healthConfigInvalid, looksLikeIdentifier } from "@/lib/health-config";
import { HealthConfigSection } from "../health-config-section";

function Harness({ initial, onValidity, disabled }: { initial: Agent; onValidity?: (invalid: boolean) => void; disabled?: boolean }) {
  const [agent, setAgent] = useState<Agent>(initial);
  return (
    <>
      <HealthConfigSection agent={agent} agentId="agent1" onChange={setAgent} onValidityChange={onValidity} disabled={disabled} />
      <pre data-testid="draft">{JSON.stringify(agent.healthConfig ?? null)}</pre>
    </>
  );
}

const draft = () => JSON.parse(screen.getByTestId("draft").textContent ?? "null");
const base = { workflows: [] } as Agent;
/** What the backend serializes for a stored `healthConfig` (HealthConfig.java, every field). */
const stored = {
  outcomes: { order_confirmed: "RESOLVED" },
  assumeResolvedOnSilence: true,
  inactivityWindowHours: { email: 96 },
  selfReportTool: false,
  externalRefs: ["orderId"],
  outcomeEvents: { "order.placed": "RESOLVED" },
  hashRefs: false,
};

describe("healthConfigErrors — mirrors HealthConfigValidator", () => {
  it("accepts an absent and a valid config", () => {
    expect(healthConfigInvalid(healthConfigErrors(undefined))).toBe(false);
    expect(healthConfigInvalid(healthConfigErrors(null))).toBe(false);
    expect(healthConfigInvalid(healthConfigErrors({ ...stored, outcomes: { CONVERSATION_END: "RESOLVED" }, outcomeEvents: { "a:b/c": "NONE" } }))).toBe(false);
  });

  it.each([
    [{ outcomes: { x: "ASSUMED_RESOLVED" } }],
    [{ outcomes: { PAUSE_CONVERSATION: "RESOLVED" } }],
    [{ outcomes: { ["x".repeat(129)]: "RESOLVED" } }],
    [{ outcomes: Object.fromEntries(Array.from({ length: 101 }, (_, i) => [`a${i}`, "RESOLVED"])) }],
    [{ inactivityWindowHours: { api: 0 } }],
    [{ inactivityWindowHours: { api: 721 } }],
    [{ inactivityWindowHours: { api: 1.5 } }],
    [{ inactivityWindowHours: { teams: 5 } }],
    [{ externalRefs: ["1order"] }],
    [{ externalRefs: ["a", "a"] }],
    [{ externalRefs: ["customerEmail"] }],
    [{ externalRefs: Array.from({ length: 11 }, (_, i) => `r${String.fromCharCode(97 + i)}`) }],
    [{ outcomeEvents: { "order placed": "NONE" } }],
    [{ outcomeEvents: { order: "OPEN" } }],
  ])("refuses %j", (config) => {
    expect(healthConfigInvalid(healthConfigErrors(config))).toBe(true);
  });

  it("reads identifier names as whole words, like the server", () => {
    for (const name of ["customerEmail", "phone_no", "customerIPAddress", "SSNValue", "e_mail", "first_name", "name", "user_id"]) {
      expect(looksLikeIdentifier(name), name).toBe(true);
    }
    for (const name of ["orderId", "addressable", "productName", "cardType", "accountId", "ticketId"]) {
      expect(looksLikeIdentifier(name), name).toBe(false);
    }
  });
});

describe("HealthConfigSection", () => {
  it("is collapsed without a configuration, and shows the backend defaults when opened", () => {
    renderWithProviders(<Harness initial={base} />);
    expect(screen.queryByTestId("health-config-section")).toBeNull();
    fireEvent.click(screen.getByTestId("health-config-toggle"));
    expect(screen.getByTestId("outcome-silence")).toBeChecked();
    expect(screen.getByTestId("outcome-self-report")).not.toBeChecked();
    expect(draft()).toBeNull();
  });

  it("maps an action: a name first, then the outcome, which must be chosen", async () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, healthConfig: {} }} onValidity={onValidity} />);
    await userEvent.type(screen.getByTestId("outcome-actions-input"), "handoff{Enter}");
    expect(draft()).toEqual({ outcomes: { handoff: "" } });
    expect(screen.getByTestId("outcome-actions-error-handoff")).toBeInTheDocument();
    expect(onValidity).toHaveBeenLastCalledWith(true);
    fireEvent.change(screen.getByTestId("outcome-actions-outcome-handoff"), { target: { value: "ESCALATED" } });
    expect(draft()).toEqual({ outcomes: { handoff: "ESCALATED" } });
    expect(onValidity).toHaveBeenLastCalledWith(false);
  });

  it("adds a typed name when the box loses focus, so a save cannot drop it", async () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: {} }} />);
    await userEvent.type(screen.getByTestId("outcome-events-input"), "order.placed");
    await userEvent.tab();
    expect(draft()).toEqual({ outcomeEvents: { "order.placed": "NONE" } });
  });

  it("keeps a reserved action out of the draft and blocks the save while it is typed", async () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, healthConfig: {} }} onValidity={onValidity} />);
    await userEvent.type(screen.getByTestId("outcome-actions-input"), "PAUSE_CONVERSATION{Enter}");
    expect(screen.getByTestId("outcome-actions-pending-error")).toBeInTheDocument();
    expect(draft()).toEqual({});
    expect(onValidity).toHaveBeenLastCalledWith(true);
  });

  it("offers the actions that end conversations and maps one in a click", async () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: stored }} />);
    // order_confirmed is mapped already, so it is not suggested again.
    fireEvent.click(await screen.findByTestId("outcome-suggested-handoff_human"));
    expect(screen.queryByTestId("outcome-suggested-order_confirmed")).toBeNull();
    expect(draft().outcomes).toEqual({ order_confirmed: "RESOLVED", handoff_human: "ESCALATED" });
    // No heuristic matched this one: it is added, and the person chooses.
    fireEvent.click(screen.getByTestId("outcome-suggested-unconfirmed"));
    expect(draft().outcomes.unconfirmed).toBe("");
  });

  it("works without suggestions when they may not be read", async () => {
    let asked = false;
    server.use(
      http.get("*/agents/:agentId/health/outcome-suggestions", () => {
        asked = true;
        return HttpResponse.json({ error: "forbidden" }, { status: 403 });
      }),
    );
    renderWithProviders(<Harness initial={{ ...base, healthConfig: stored }} />);
    await waitFor(() => expect(asked).toBe(true));
    expect(screen.queryByTestId("outcome-suggested")).toBeNull();
    expect(screen.getByTestId("outcome-actions-outcome-order_confirmed")).toHaveValue("RESOLVED");
  });

  it("asks for hashes when a reference looks like personal data", async () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: stored }} />);
    await userEvent.type(screen.getByTestId("outcome-refs-input"), "customerEmail{Enter}");
    expect(screen.getByTestId("outcome-refs-error")).toHaveTextContent("customerEmail");
    fireEvent.click(screen.getByTestId("outcome-hash-refs"));
    expect(screen.queryByTestId("outcome-refs-error")).toBeNull();
    expect(draft()).toMatchObject({ externalRefs: ["orderId", "customerEmail"], hashRefs: true });
  });

  it("clears an inactivity window back to the deployment default and flags one out of range", () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: stored }} />);
    fireEvent.change(screen.getByTestId("outcome-window-email"), { target: { value: "" } });
    expect(draft().inactivityWindowHours).toEqual({});
    fireEvent.change(screen.getByTestId("outcome-window-slack"), { target: { value: "900" } });
    expect(screen.getByTestId("outcome-window-error-slack")).toBeInTheDocument();
  });

  it("keeps fields it does not know", () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: { ...stored, future: { a: 1 } } as Agent["healthConfig"] }} />);
    fireEvent.click(screen.getByTestId("outcome-silence"));
    expect(draft()).toEqual({ ...stored, future: { a: 1 }, assumeResolvedOnSilence: false });
  });

  it("is readable but not editable for a viewer", () => {
    renderWithProviders(<Harness initial={{ ...base, healthConfig: stored }} disabled />);
    expect(screen.getByTestId("outcome-actions-outcome-order_confirmed")).toBeDisabled();
    expect(screen.queryByTestId("outcome-actions-input")).toBeNull();
    expect(screen.queryByTestId("outcome-actions-remove-order_confirmed")).toBeNull();
  });

  it("opens from the Health panel's link", () => {
    renderWithProviders(<Harness initial={base} />, { initialRoute: "/manage/agentview/agent1#outcomes" });
    expect(screen.getByTestId("health-config-section")).toBeInTheDocument();
  });
});
