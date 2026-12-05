import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { GroupsPage } from "@/pages/groups";

vi.mock("sonner", async () => {
  const actual = await vi.importActual<typeof import("sonner")>("sonner");
  return { ...actual, toast: { ...actual.toast, error: vi.fn(), success: vi.fn(), warning: vi.fn() } };
});
import { toast } from "sonner";

/**
 * Deleting a group with its agents when a member is deployed and has active
 * conversations: the backend refuses that member with
 * `409 AGENT_HAS_OPEN_CONVERSATIONS` (#1492). The Manager asks before ending
 * them — it never sends `endAllActiveConversations` on its own.
 */

const GROUP = {
  id: "grp-open",
  name: "Busy team",
  description: "",
  style: "ROUND_TABLE",
  moderatorAgentId: null,
  members: [
    { agentId: "agent-one", displayName: "Ana" },
    { agentId: "agent-busy", displayName: "Ben" },
  ],
};

interface DeleteCall {
  agentId: string;
  endAll: boolean;
}

/** `busy` decides how agent-busy's delete is answered when the flag is absent. */
function serve(calls: DeleteCall[], busy: "open-conversations" | "server-error" = "open-conversations") {
  server.use(
    http.get("*/groupstore/groups/descriptors", () =>
      HttpResponse.json([
        {
          resource: `eddi://ai.labs.group/groupstore/groups/${GROUP.id}?version=1`,
          name: GROUP.name,
          description: "",
          createdOn: 1,
          lastModifiedOn: 2,
        },
      ]),
    ),
    http.get(`*/groupstore/groups/${GROUP.id}`, () => HttpResponse.json(GROUP)),
    http.get("*/agentstore/agents/:agentId/currentversion", () => HttpResponse.text("1")),
    http.delete("*/agentstore/agents/:agentId", ({ params, request }) => {
      const agentId = String(params.agentId);
      const endAll = new URL(request.url).searchParams.get("endAllActiveConversations") === "true";
      calls.push({ agentId, endAll });
      if (agentId === "agent-busy" && !endAll) {
        if (busy === "server-error") return HttpResponse.json({ error: "boom" }, { status: 500 });
        // ResourceInUseGuard.requireNoOpenConversations' body, field for field.
        return HttpResponse.json(
          {
            error: "3 active conversation(s) are open on this deployed agent and it was not deleted.",
            code: "AGENT_HAS_OPEN_CONVERSATIONS",
            resource: { type: "agent", id: agentId },
            openConversations: { "1": 3 },
            openConversationsCount: 3,
            override: "endAllActiveConversations=true",
          },
          { status: 409 },
        );
      }
      return new HttpResponse(null, { status: 204 });
    }),
    http.delete(`*/groupstore/groups/${GROUP.id}`, () => new HttpResponse(null, { status: 204 })),
  );
}

/** Open the card menu, choose Delete, tick "also delete its agents", confirm. */
async function deleteGroupWithAgents() {
  renderPage("/manage/groups", <GroupsPage />);
  await userEvent.click(await screen.findByTestId(`group-menu-${GROUP.id}`));
  await userEvent.click(await screen.findByRole("button", { name: /^delete$/i }));
  await userEvent.click(await screen.findByTestId("delete-members-checkbox"));
  await userEvent.click(screen.getByTestId("alert-dialog-confirm"));
}

describe("GroupsPage — members with active conversations", () => {
  beforeEach(() => {
    vi.mocked(toast.error).mockClear();
    vi.mocked(toast.success).mockClear();
    vi.mocked(toast.warning).mockClear();
  });

  it("asks before ending them, naming the agent and its count", async () => {
    const calls: DeleteCall[] = [];
    serve(calls);
    await deleteGroupWithAgents();

    const list = await screen.findByTestId("end-member-conversations-list");
    expect(within(list).getByText(/Ben/)).toBeInTheDocument();
    expect(list.textContent).toContain("3");
    // Nothing was sent with the flag before the question was answered.
    expect(calls.some((c) => c.endAll)).toBe(false);
    expect(toast.error).not.toHaveBeenCalled();
  });

  it("confirm retries that member with endAllActiveConversations=true, and only it", async () => {
    const calls: DeleteCall[] = [];
    serve(calls);
    await deleteGroupWithAgents();
    await screen.findByTestId("end-member-conversations-list");
    const before = calls.length;

    await userEvent.click(screen.getByTestId("alert-dialog-confirm"));

    await waitFor(() => expect(toast.success).toHaveBeenCalled());
    expect(calls.slice(before)).toEqual([{ agentId: "agent-busy", endAll: true }]);
    expect(calls.filter((c) => c.endAll).map((c) => c.agentId)).toEqual(["agent-busy"]);
    await waitFor(() => expect(screen.queryByTestId("end-member-conversations-list")).toBeNull());
  });

  it("cancel deletes nothing more and reports the member as kept", async () => {
    const calls: DeleteCall[] = [];
    serve(calls);
    await deleteGroupWithAgents();
    await screen.findByTestId("end-member-conversations-list");
    const before = calls.length;

    await userEvent.click(screen.getByTestId("alert-dialog-cancel"));

    await waitFor(() => expect(toast.warning).toHaveBeenCalled());
    expect(String(vi.mocked(toast.warning).mock.calls[0]![0])).toContain("Ben");
    expect(calls.slice(before)).toEqual([]);
    expect(calls.some((c) => c.endAll)).toBe(false);
    expect(screen.queryByTestId("end-member-conversations-list")).toBeNull();
  });

  it("any other refusal is reported as before, without the question", async () => {
    const calls: DeleteCall[] = [];
    serve(calls, "server-error");
    await deleteGroupWithAgents();

    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    expect(String(vi.mocked(toast.error).mock.calls[0]![0])).toContain("agent-busy");
    expect(screen.queryByTestId("end-member-conversations-list")).toBeNull();
    expect(calls.some((c) => c.endAll)).toBe(false);
  });
});
