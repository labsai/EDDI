import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs, renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { Sidebar } from "@/components/layout/sidebar";

const row = (conversationId: string, extra: Record<string, unknown> = {}) => ({
  conversationId,
  pausedAt: "2026-06-01T10:00:00Z",
  pauseType: "RULE",
  ...extra,
});

describe("Sidebar approvals badge", () => {
  it("counts group phase approvals and human-member turns, deduped, like the approvals page", async () => {
    server.use(
      http.get("*/agents/pending-approvals", () => HttpResponse.json([row("c1"), row("shared")])),
      http.get("*/groups/pending-approvals", () =>
        HttpResponse.json([
          row("g1", { groupId: "grp" }),
          row("g2", { groupId: "grp", pauseType: "HUMAN_TURN", pendingMemberId: "ana" }),
          row("shared", { groupId: "grp" }),
        ]),
      ),
    );
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />);
    const badge = await screen.findByTestId("nav-approvals-badge");
    // c1 + shared + g1 + g2 — not just the two 1:1 rows.
    await waitFor(() => expect(badge.textContent).toBe("4"));
  });
});

describe("Sidebar for a dedicated eddi-viewer", () => {
  // The shipped realm's `viewer` holds eddi-viewer alone. Both pending-approvals
  // endpoints refuse it, and Workforce reads /catalog/*, which refuses it too: the
  // sidebar polled both every ten seconds into 403s and offered a Workforce that
  // could only say "Couldn't load your workspace".
  it("neither polls pending approvals nor offers Workforce", async () => {
    const asked: string[] = [];
    server.use(
      http.get("*/agents/pending-approvals", ({ request }) => {
        asked.push(request.url);
        return HttpResponse.json([], { status: 403 });
      }),
      http.get("*/groups/pending-approvals", ({ request }) => {
        asked.push(request.url);
        return HttpResponse.json([], { status: 403 });
      }),
    );
    renderAs(["eddi-viewer", "offline_access"], "/manage/coordinator", [
      ["/manage/*", <Sidebar collapsed={false} onToggle={() => {}} />],
    ]);
    expect((await screen.findAllByRole("navigation")).length).toBeGreaterThan(0);
    // Give a mounted query the time to fire.
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(asked).toEqual([]);
    expect(screen.queryByTestId("mode-option-workforce")).not.toBeInTheDocument();
    expect(screen.queryByTestId("mode-switcher-trigger")).not.toBeInTheDocument();
  });

  it("an eddi-user still polls and is offered Workforce", async () => {
    const asked: string[] = [];
    server.use(
      http.get("*/agents/pending-approvals", ({ request }) => {
        asked.push(request.url);
        return HttpResponse.json([]);
      }),
    );
    renderAs(["eddi-user"], "/manage/approvals", [["/manage/*", <Sidebar collapsed={false} onToggle={() => {}} />]]);
    expect(await screen.findByTestId("mode-option-workforce")).toBeInTheDocument();
    await waitFor(() => expect(asked.length).toBeGreaterThan(0));
  });
});
