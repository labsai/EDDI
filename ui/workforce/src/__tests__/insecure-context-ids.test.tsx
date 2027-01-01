import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, renderHook, screen, waitFor } from "@testing-library/react";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { TeamBuilder, type MemberSlot } from "@eddi/app-kit/components/workforce/wizard/team-builder";
import { INITIAL_LLM_DEFAULTS } from "@eddi/app-kit/components/workforce/wizard/member-validation";
import { clientId } from "@eddi/app-kit/lib/client-id";
import { WorkforceWizard } from "@/pages/workforce/workforce-wizard";
import { useTemplates } from "@/hooks/use-templates";

/**
 * Workforce served over plain http from an internal host name (http://eddi.internal:7070)
 * is not a secure context, and there `crypto.randomUUID` does not exist. jsdom has
 * it, so it is taken away here. Every id these screens make must still come out.
 */
class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

let original: PropertyDescriptor | undefined;

beforeEach(() => {
  original = Object.getOwnPropertyDescriptor(globalThis.crypto, "randomUUID");
  Object.defineProperty(globalThis.crypto, "randomUUID", { value: undefined, configurable: true, writable: true });
  localStorage.removeItem("workforce-templates:anonymous");
});

afterEach(() => {
  if (original) Object.defineProperty(globalThis.crypto, "randomUUID", original);
  else delete (globalThis.crypto as { randomUUID?: unknown }).randomUUID;
});

describe("ids outside a secure context", () => {
  it("clientId still returns distinct ids", () => {
    const ids = new Set(Array.from({ length: 50 }, () => clientId("slot")));
    expect(ids.size).toBe(50);
  });

  it("Add Advisor adds an advisor", async () => {
    const onMembersChange = vi.fn();
    renderWithProviders(
      <TeamBuilder
        boardName="Board"
        onBoardNameChange={vi.fn()}
        boardDescription=""
        onBoardDescriptionChange={vi.fn()}
        members={[] as MemberSlot[]}
        onMembersChange={onMembersChange}
        llmDefaults={INITIAL_LLM_DEFAULTS}
        onLlmDefaultsChange={vi.fn()}
      />,
    );
    await userEvent.setup().click(screen.getByTestId("add-advisor-btn"));
    expect(onMembersChange).toHaveBeenCalledTimes(1);
    const [added] = onMembersChange.mock.calls[0]![0] as MemberSlot[];
    expect(added!.id).toMatch(/\S/);
  });

  it("a ?template= deep link fills the team instead of crashing the page", async () => {
    renderPage("/workforce/new?template=custom", <WorkforceWizard />, "/workforce/new");
    const next = await waitFor(() => screen.getByRole("button", { name: /next|weiter/i }));
    await waitFor(() => expect(next).toBeEnabled());
  });

  it("a template can be saved", () => {
    const { result } = renderHook(() => useTemplates());
    act(() => {
      result.current.saveTemplate({
        name: "Board",
        description: "",
        style: "ROUND_TABLE",
        members: [{ displayName: "A", role: "r" }],
        maxRounds: 2,
      });
    });
    expect(result.current.templates).toHaveLength(1);
    expect(result.current.templates[0]!.id).toMatch(/\S/);
  });
});
