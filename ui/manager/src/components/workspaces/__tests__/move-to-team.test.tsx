import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ShareDialog } from "@/components/workspaces/share-dialog";

const RESOURCE_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
const SHARES = `*/descriptorstore/descriptors/${RESOURCE_ID}/shares`;

vi.mock("@eddi/app-kit/hooks/use-auth", () => ({
  useAuth: () => ({ authenticated: true, loading: false, user: null, roles: ["eddi-editor"], method: "keycloak", login: () => {}, logout: () => {} }),
  useHasRole: () => false,
}));

// The caller is a member of two teams.
vi.mock("@/hooks/use-spaces", () => ({
  useSpaces: () => ({
    spaces: [
      { id: "user:alice", kind: "personal", label: "My space" },
      { id: "team:A", kind: "team", label: "Team A" },
      { id: "team:B", kind: "team", label: "Team B" },
    ],
  }),
}));

/**
 * Moving a leaf resource (an LLM config) applies directly, with no preview, so
 * the move section stays mounted while the team just moved into drops out of
 * its list. The select then SHOWS the next team; pressing Move again must send
 * that team, not the id the first move left behind.
 */
describe("ShareDialog: move to a team, twice", () => {
  let spaceId: string;
  let moves: { spaceId: string | null; dryRun: boolean }[];

  beforeEach(() => {
    spaceId = "user:alice";
    moves = [];
    vi.spyOn(toast, "success").mockImplementation(() => "id");
    vi.spyOn(toast, "error").mockImplementation(() => "id");
    server.use(
      http.get(SHARES, () =>
        HttpResponse.json({
          resourceId: RESOURCE_ID,
          ownerId: "alice",
          spaceId,
          visibility: "space",
          grants: [],
          callerLevel: "OWN",
        }),
      ),
      // Like the backend: the caller may move it into any space they belong
      // to, the current one included, and a leaf resource is one target.
      http.put(`${SHARES}/space`, ({ request }) => {
        const params = new URL(request.url).searchParams;
        const dryRun = params.get("dryRun") === "true";
        moves.push({ spaceId: params.get("spaceId"), dryRun });
        if (!dryRun) spaceId = params.get("spaceId") ?? spaceId;
        return HttpResponse.json({ updated: [{ id: RESOURCE_ID, name: "LLM config" }], skipped: [], dryRun });
      }),
    );
  });

  afterEach(() => vi.restoreAllMocks());

  it("sends the team the select shows after the first move, not the one already moved into", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ShareDialog open onClose={vi.fn()} resourceId={RESOURCE_ID} resourceName="LLM config" />);

    const select = (await screen.findByTestId("move-team-select")) as HTMLSelectElement;
    expect(select.value).toBe("team:A");
    await user.click(screen.getByTestId("move-submit"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledTimes(1));
    expect(spaceId).toBe("team:A");

    // Team A is where it lives now, so only Team B is offered.
    await waitFor(() =>
      expect([...(screen.getByTestId("move-team-select") as HTMLSelectElement).options].map((o) => o.value)).toEqual(["team:B"]),
    );

    await user.click(screen.getByTestId("move-submit"));
    await waitFor(() => expect(toast.success).toHaveBeenCalledTimes(2));

    const applied = moves.filter((m) => !m.dryRun).map((m) => m.spaceId);
    expect(applied).toEqual(["team:A", "team:B"]);
    expect(spaceId).toBe("team:B");
  });
});
