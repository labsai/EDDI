import { describe, it, expect, vi, beforeEach } from "vitest";
import { fireEvent, screen, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { evidenceProblem } from "@eddi/app-kit/components/groups/group-evidence-section";
import { EvidenceSheetsCard } from "@/components/groups/evidence-sheets";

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
    fireEvent.click(screen.getByRole("button", { name: "Remove team 1 from Shared with" }));
    fireEvent.click(screen.getByTestId("adv-save"));
    expect(saved()).toEqual({ allowEvidenceTools: true, sharedWith: ["g3"], readFrom: ["g4"] });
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
    expect(sheet).toHaveTextContent("Claims: 1");
    const claim = within(sheet).getByTestId("evidence-claim-c1");
    expect(claim).toHaveTextContent("Confirmed");
    expect(claim).toHaveTextContent("<b>The vote was 12 to 3</b>");
    expect(within(claim).getByRole("link", { name: "Council" })).toHaveAttribute("rel", "noopener noreferrer");
    expect(within(claim).queryByRole("link", { name: "Somewhere" })).not.toBeInTheDocument();
  });

  it("stays hidden when the caller may not read them", async () => {
    server.use(http.get("*/groupstore/groups/:groupId/evidence", () => new HttpResponse(null, { status: 403 })));
    const { container } = renderWithProviders(<EvidenceSheetsCard groupId="g1" />);
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(container.querySelector("[data-testid^='evidence']")).toBeNull();
  });
});
