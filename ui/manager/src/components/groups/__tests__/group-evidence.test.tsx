import { describe, it, expect, vi, beforeEach } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { evidenceProblem } from "@eddi/app-kit/lib/group-evidence";
import { EvidenceSheetsCard } from "@eddi/app-kit/components/groups/evidence-sheets";
import i18n from "@/i18n/config";

const mockMutate = vi.fn();
vi.mock("@eddi/app-kit/hooks/use-groups", () => ({
  useUpdateGroup: () => ({ mutate: mockMutate, isPending: false }),
}));

import { GroupAdvancedEditor } from "@eddi/app-kit/components/groups/group-advanced-editor";
import type { AgentGroupConfiguration } from "@eddi/app-kit/lib/api/groups";

function render(extra: Partial<AgentGroupConfiguration> = {}) {
  const config = { name: "G", style: "ROUND_TABLE", maxRounds: 1, members: [], phases: [], ...extra } as AgentGroupConfiguration;
  renderWithProviders(<GroupAdvancedEditor config={config} groupId="g1" groupVersion={1} onDone={vi.fn()} />);
}

const saved = () => (mockMutate.mock.calls[0]![0].config as AgentGroupConfiguration).evidenceConfig;

describe("evidence settings in the advanced editor", () => {
  beforeEach(() => mockMutate.mockClear());

  it("is absent unless switched on", () => {
    render();
    fireEvent.click(screen.getByTestId("adv-save"));
    expect(saved()).toBeUndefined();
  });

  it("saves the switch with both lists", () => {
    render();
    fireEvent.click(screen.getByTestId("adv-evidence-enable"));
    fireEvent.click(screen.getByTestId("adv-save"));
    expect(saved()).toEqual({ allowEvidenceTools: true, sharedWith: [], readFrom: [] });
  });

  it("writes a stored block back untouched, and removes a listed team", () => {
    render({ evidenceConfig: { allowEvidenceTools: true, sharedWith: ["g2", "g3"], readFrom: ["g4"] } });
    fireEvent.click(screen.getByTestId("adv-evidence-shared-remove-0"));
    fireEvent.click(screen.getByTestId("adv-save"));
    expect(saved()).toEqual({ allowEvidenceTools: true, sharedWith: ["g3"], readFrom: ["g4"] });
  });

  it("keeps and shows the sharing lists when the tools are switched off", () => {
    render({ evidenceConfig: { allowEvidenceTools: true, sharedWith: ["g2"], readFrom: ["g4"] } });
    fireEvent.click(screen.getByTestId("adv-evidence-enable"));
    expect(screen.getByTestId("adv-evidence-shared")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("adv-save"));
    expect(saved()).toEqual({ allowEvidenceTools: false, sharedWith: ["g2"], readFrom: ["g4"] });
  });

  it("blocks a save with an empty row", () => {
    render({ evidenceConfig: { allowEvidenceTools: true } });
    fireEvent.click(screen.getByTestId("adv-evidence-shared-add"));
    expect(screen.getByTestId("adv-evidence-error")).toBeInTheDocument();
    expect(screen.getByTestId("adv-save")).toBeDisabled();
  });

  it("mirrors the server's list rules", () => {
    expect(evidenceProblem({ allowEvidenceTools: true, readFrom: ["a", "a"] })).toBe("twice");
    expect(evidenceProblem({ allowEvidenceTools: true, sharedWith: ["*"] })).toBe("badId");
    expect(evidenceProblem({ allowEvidenceTools: true, sharedWith: Array.from({ length: 21 }, (_, i) => `g${i}`) })).toBe("tooMany");
  });
});

describe("evidence sheets view", () => {
  it("shows claims with statuses and links only http(s) sources", async () => {
    server.use(
      http.get("*/groupstore/groups/:groupId/evidence", () =>
        HttpResponse.json([
          {
            id: "s1", ownerGroupId: "g1", title: "Tram line", status: "OPEN", version: 2,
            claims: [
              {
                id: "c1", text: "<b>The vote was 12 to 3</b>", status: "CONFIRMED",
                sources: [
                  { url: "https://council.example.org/m", publisher: "Council", kind: "PRIMARY" },
                  { url: "javascript:alert(1)", publisher: "Somewhere" },
                ],
              },
            ],
          },
        ]),
      ),
    );
    renderWithProviders(<EvidenceSheetsCard groupId="g1" />);
    const sheet = await screen.findByTestId("evidence-sheet-s1");
    expect(within(sheet).getByTestId("evidence-claim-count")).toHaveAttribute("data-count", "1");
    // Claims are mounted only once the sheet is opened.
    expect(within(sheet).queryByTestId("evidence-claim-c1")).toBeNull();
    fireEvent.click(sheet.querySelector("summary")!);
    const claim = await within(sheet).findByTestId("evidence-claim-c1");
    expect(within(claim).getByTestId("evidence-claim-status")).toHaveAttribute("data-status", "CONFIRMED");
    expect(claim).toHaveTextContent("<b>The vote was 12 to 3</b>");
    // One link only: the Council's. The javascript: source is plain text.
    const link = within(claim).getByTestId("evidence-source-link");
    expect(link).toHaveAttribute("href", "https://council.example.org/m");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
  });

  it("stays hidden when the caller may not read them", async () => {
    server.use(http.get("*/groupstore/groups/:groupId/evidence", () => new HttpResponse(null, { status: 403 })));
    const { container, queryClient } = renderWithProviders(<EvidenceSheetsCard groupId="g1" />);
    // The card renders nothing while it waits, too: wait for the refusal itself.
    await waitFor(() => expect(queryClient.getQueryCache().getAll()[0]?.state.status).toBe("error"));
    expect(container.querySelector("[data-testid^='evidence']")).toBeNull();
  });

  it("loads its labels for a language other than English", async () => {
    server.use(
      http.get("*/groupstore/groups/:groupId/evidence", () =>
        HttpResponse.json([{ id: "s1", ownerGroupId: "g1", title: "T", status: "OPEN", version: 1, claims: [{ id: "c1", text: "x", status: "CONFIRMED" }] }]),
      ),
    );
    await i18n.changeLanguage("de");
    try {
      renderWithProviders(<EvidenceSheetsCard groupId="g1" />);
      fireEvent.click((await screen.findByTestId("evidence-sheet-s1")).querySelector("summary")!);
      const status = await screen.findByTestId("evidence-claim-status");
      expect(i18n.exists("evidence.confirmed")).toBe(true);
      expect(status.textContent).toBe(i18n.t("evidence.confirmed"));
      expect(status.textContent).not.toBe("Confirmed");
    } finally {
      await i18n.changeLanguage("en");
    }
  });
});
