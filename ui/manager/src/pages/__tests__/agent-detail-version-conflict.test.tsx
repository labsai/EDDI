import { beforeEach, describe, expect, it, vi } from "vitest";
import { openTab } from "./open-tab";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes, useNavigate, type NavigateFunction } from "react-router-dom";
import { http, HttpResponse } from "msw";
import { ThemeProvider } from "@eddi/ui";
import { AgentDetailPage } from "@/pages/agent-detail";
import { ChangeNotePrompt } from "@eddi/app-kit/components/shared/change-note-prompt";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import { server } from "@eddi/app-kit/test/mocks/server";

vi.mock("sonner", async () => {
  const actual = await vi.importActual<typeof import("sonner")>("sonner");
  return { ...actual, toast: { ...actual.toast, error: vi.fn(), success: vi.fn(), warning: vi.fn() } };
});
import { toast } from "sonner";

/**
 * Page-level recovery from a conflicting save.
 *
 * Edits collect in a draft and Save writes it as one new version. A save
 * addressed to a version another client has already superseded answers 409:
 * the page must move onto the newer version and carry the user's edits over —
 * only the blocks they changed — so the next Save lands without undoing the
 * other client's work.
 */

let seq = 0;
let agentId: string;
let current: number;
let docs: Record<number, Agent>;
let puts: number[];

beforeEach(() => {
  vi.mocked(toast.error).mockReset();
  // A fresh agent per test, so cached queries from one cannot leak into the next.
  agentId = `conflict-agent-${++seq}`;
  current = 1;
  docs = { 1: { workflows: [], description: "original" } };
  puts = [];
  const versionOf = (request: Request) => Number(new URL(request.url).searchParams.get("version") ?? "1");

  server.use(
    // Before the `:id` handler below, which would otherwise match "descriptors".
    http.get("*/agentstore/agents/descriptors", ({ request }) => {
      const url = new URL(request.url);
      if (url.searchParams.get("filter") !== agentId) return;
      const v = versionOf(request);
      if (v > current) return HttpResponse.json([]);
      return HttpResponse.json([
        {
          resource: `eddi://ai.labs.agent/agentstore/agents/${agentId}?version=${v}`,
          name: "Conflict Agent",
          description: "",
          lastModifiedOn: 1_700_000_000_000 + v,
        },
      ]);
    }),
    http.get("*/agentstore/agents/:id/currentversion", ({ params }) => {
      if (params.id !== agentId) return;
      return HttpResponse.json(current);
    }),
    http.get("*/agentstore/agents/:id", ({ request, params }) => {
      if (params.id !== agentId) return;
      const doc = docs[versionOf(request)];
      return doc ? HttpResponse.json(doc) : new HttpResponse(null, { status: 404 });
    }),
    http.put("*/agentstore/agents/:id", async ({ request, params }) => {
      if (params.id !== agentId) return;
      const v = versionOf(request);
      puts.push(v);
      if (v !== current) return HttpResponse.json({ message: "Conflict" }, { status: 409 });
      current += 1;
      docs[current] = (await request.json()) as Agent;
      return new HttpResponse(null, {
        status: 200,
        headers: { Location: `eddi://ai.labs.agent/agentstore/agents/${agentId}?version=${current}` },
      });
    }),
  );
});

/** The router's navigate, for a test that changes `:id` while the page is mounted. */
let navigateTo: NavigateFunction | null = null;
/** The page's cache, for a test that stands in for a background refetch. */
let pageCache: QueryClient;
function NavigateProbe() {
  navigateTo = useNavigate();
  return null;
}

function renderPage(alongside?: React.ReactNode) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  pageCache = queryClient;
  return render(
    <MemoryRouter initialEntries={[`/manage/agentview/${agentId}`]}>
      <QueryClientProvider client={queryClient}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test-version-conflict">
          <NavigateProbe />
          {alongside}
          <Routes>
            <Route path="/manage/agentview/:id" element={<AgentDetailPage />} />
          </Routes>
        </ThemeProvider>
      </QueryClientProvider>
    </MemoryRouter>,
  );
}

/** Refetches everything, as a window focus would, and waits until the page has seen the new list. */
async function refetchAll() {
  await act(() => pageCache.invalidateQueries({ queryKey: ["agents"] }));
  await act(() => new Promise((r) => setTimeout(r, 50)));
  await waitFor(() => expect(pageCache.isFetching()).toBe(0));
}

function snapshotToggle() {
  return screen.getByTestId("auto-snapshot-enabled") as HTMLInputElement;
}

describe("Agent detail — a save that conflicts", () => {
  it("edits stay local until Save, which writes exactly one version", async () => {
    const user = userEvent.setup();
    renderPage();

    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Memory");
    await user.click(screen.getByText("Checkpoints"));
    await user.click(snapshotToggle());

    expect(snapshotToggle().checked).toBe(true);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.getAllByTestId("section-modified").length).toBeGreaterThan(0);
    expect(puts).toEqual([]);

    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(2));
    expect(puts).toEqual([1]);
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());
    expect(docs[2]).toMatchObject({ sessionManagement: { autoSnapshot: { enabled: true } } });
  });

  it("Discard puts every field back to the saved version", async () => {
    const user = userEvent.setup();
    renderPage();

    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Memory");
    await user.click(screen.getByText("Checkpoints"));
    await user.click(snapshotToggle());
    expect(snapshotToggle().checked).toBe(true);

    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));

    expect(snapshotToggle().checked).toBe(false);
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
    expect(puts).toEqual([]);
  });

  it("after a 409 the page moves onto the newer version and keeps the edit", async () => {
    const user = userEvent.setup();
    renderPage();

    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Memory");
    await user.click(screen.getByText("Checkpoints"));

    // 1. A save that succeeds: v1 -> v2, and the page follows it.
    await user.click(snapshotToggle());
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());

    // 2. Another client writes v3. The page has no way to know yet.
    current = 3;
    docs[3] = { ...docs[2]!, description: "edited elsewhere" };

    // 3. The next save is addressed to v2 and conflicts. The page must move
    //    onto v3 with the edit still pending.
    await user.click(snapshotToggle());
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("3"));
    expect(puts).toEqual([1, 2]);
    expect(snapshotToggle().checked).toBe(false);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();

    // 4. Saving again lands on v3 and keeps the other client's edit.
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(4));
    expect(puts).toEqual([1, 2, 3]);
    expect(docs[4]).toMatchObject({
      description: "edited elsewhere",
      sessionManagement: { autoSnapshot: { enabled: false } },
    });
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("4"));
    expect(toast.error).toHaveBeenCalledTimes(1);
  });

  it("'Reload the current version' after a refused delete carries an open draft onto the newer version", async () => {
    server.use(
      http.delete("*/agentstore/agents/:id", ({ params }) => {
        if (params.id !== agentId) return;
        return HttpResponse.json({ message: "Version is not current" }, { status: 409 });
      }),
    );
    const user = userEvent.setup();
    renderPage();

    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Memory");
    await user.click(screen.getByText("Checkpoints"));
    await user.click(snapshotToggle());
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();

    // Another client writes v2 meanwhile.
    current = 2;
    docs[2] = { ...docs[1]!, description: "edited elsewhere" };

    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await user.click(await screen.findByTestId("delete-agent-reload"));

    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
    expect(snapshotToggle().checked).toBe(true);
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();

    // The save lands on v2 and keeps the other client's change.
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(3));
    expect(puts).toEqual([2]);
    expect(docs[3]).toMatchObject({
      description: "edited elsewhere",
      sessionManagement: { autoSnapshot: { enabled: true } },
    });
  });

  it.each([
    ["true", 1],
    [null, 0],
  ])("a delete answered with X-Conversations-Left-Open: %s warns %i time(s)", async (header, warnings) => {
    vi.mocked(toast.warning).mockClear();
    vi.mocked(toast.success).mockClear();
    server.use(
      http.delete("*/agentstore/agents/:id", ({ params }) => {
        if (params.id !== agentId) return;
        return new HttpResponse(null, {
          status: 200,
          headers: header ? { "X-Conversations-Left-Open": header } : {},
        });
      }),
    );
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));

    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));

    await waitFor(() => expect(toast.success).toHaveBeenCalled());
    expect(toast.warning).toHaveBeenCalledTimes(warnings);
    if (warnings > 0) {
      expect(String(vi.mocked(toast.warning).mock.calls[0]![0])).toContain("could not be ended");
      expect(vi.mocked(toast.warning).mock.calls[0]![1]).toMatchObject({ duration: Infinity });
    }
  });

  it("a delete refused for active conversations asks, and only the confirmation sends endAllActiveConversations", async () => {
    const deletes: boolean[] = [];
    server.use(
      http.delete("*/agentstore/agents/:id", ({ params, request }) => {
        if (params.id !== agentId) return;
        const endAll = new URL(request.url).searchParams.get("endAllActiveConversations") === "true";
        deletes.push(endAll);
        if (endAll) return new HttpResponse(null, { status: 204 });
        // ResourceInUseGuard.requireNoOpenConversations' body, field for field.
        return HttpResponse.json(
          {
            error: "2 active conversation(s) are open on this deployed agent and it was not deleted.",
            code: "AGENT_HAS_OPEN_CONVERSATIONS",
            resource: { type: "agent", id: agentId },
            openConversations: { "1": 2 },
            openConversationsCount: 2,
            override: "endAllActiveConversations=true",
          },
          { status: 409 },
        );
      }),
    );
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));

    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));

    // Refused once, without the flag: the dialog says why and offers to end them.
    expect(await screen.findByTestId("delete-agent-open-conversations")).toHaveTextContent("2");
    expect(screen.queryByTestId("delete-agent-reload")).toBeNull();
    expect(deletes).toEqual([false]);

    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(deletes).toEqual([false, true]));
    await waitFor(() => expect(toast.success).toHaveBeenCalled());
  });

  it("a refusal does not follow the page to another agent: its first delete asks again, without endAllActiveConversations", async () => {
    const otherId = `${agentId}-other`;
    const deletes: { id: string; endAll: boolean }[] = [];
    server.use(
      http.get("*/agentstore/agents/descriptors", ({ request }) => {
        if (new URL(request.url).searchParams.get("filter") !== otherId) return;
        return HttpResponse.json([
          {
            resource: `eddi://ai.labs.agent/agentstore/agents/${otherId}?version=1`,
            name: "Other Agent",
            description: "",
            lastModifiedOn: 1_700_000_000_000,
          },
        ]);
      }),
      http.get("*/agentstore/agents/:id/currentversion", ({ params }) => (params.id === otherId ? HttpResponse.json(1) : undefined)),
      http.get("*/agentstore/agents/:id", ({ params }) =>
        params.id === otherId ? HttpResponse.json({ workflows: [], description: "other" }) : undefined,
      ),
      http.delete("*/agentstore/agents/:id", ({ params, request }) => {
        deletes.push({
          id: String(params.id),
          endAll: new URL(request.url).searchParams.get("endAllActiveConversations") === "true",
        });
        return HttpResponse.json(
          { error: "open", code: "AGENT_HAS_OPEN_CONVERSATIONS", openConversationsCount: 1 },
          { status: 409 },
        );
      }),
    );
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await screen.findByTestId("delete-agent-open-conversations");

    // The browser's back button, say: same page component, another :id.
    act(() => navigateTo!(`/manage/agentview/${otherId}`));

    await waitFor(() => expect(screen.queryByTestId("delete-agent-open-conversations")).toBeNull());
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await screen.findByTestId("delete-agent-open-conversations");
    expect(deletes).toEqual([
      { id: agentId, endAll: false },
      { id: otherId, endAll: false },
    ]);
  });

  it("cancelling after an open-conversations refusal sends nothing more", async () => {
    const deletes: boolean[] = [];
    server.use(
      http.delete("*/agentstore/agents/:id", ({ params, request }) => {
        if (params.id !== agentId) return;
        deletes.push(new URL(request.url).searchParams.get("endAllActiveConversations") === "true");
        return HttpResponse.json(
          { error: "open", code: "AGENT_HAS_OPEN_CONVERSATIONS", openConversationsCount: 1 },
          { status: 409 },
        );
      }),
    );
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));

    await user.click(screen.getByTestId("delete-agent-btn"));
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await screen.findByTestId("delete-agent-open-conversations");
    await user.click(screen.getByTestId("alert-dialog-cancel"));

    await waitFor(() => expect(screen.queryByTestId("delete-agent-open-conversations")).toBeNull());
    expect(deletes).toEqual([false]);
  });
});

/** The reason for a change and a save that is refused: neither may cost the other. */
describe("Agent detail — a conflicting save with a reason", () => {
  /** The change headers of every PUT, in order, refused ones included. */
  let sent: { note: string | null; changeset: string | null }[];

  beforeEach(() => {
    sent = [];
    server.use(
      http.get("*/workspaces", () =>
        HttpResponse.json({
          enabled: false,
          spaces: [],
          seesEverything: true,
          changeNotes: { mode: "required", maxLength: 280 },
        }),
      ),
      // Records, then falls through to the handler that writes or refuses.
      http.put("*/agentstore/agents/:id", ({ request }) => {
        sent.push({
          note: request.headers.get("X-EDDI-Change-Note"),
          changeset: request.headers.get("X-EDDI-Changeset"),
        });
      }),
    );
  });

  async function refusedSave(theirs: Agent) {
    docs[1] = { workflows: [], hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", review: { allowAnswerEdits: false } } };
    const user = userEvent.setup();
    renderPage(<ChangeNotePrompt client="manager" />);
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Safety & approvals");
    await user.click(screen.getByTestId("hitl-review-allow-edits"));
    await user.type(await screen.findByTestId("change-note-input"), "allow edits");

    current = 2;
    docs[2] = theirs;
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
    return user;
  }

  it("keeps the reason and the edit after a 409, sends the reason once with the retry, then clears it", async () => {
    const user = await refusedSave({
      workflows: [],
      description: "edited elsewhere",
      hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", review: { allowAnswerEdits: false } },
    });

    expect(screen.getByTestId("change-note-input")).toHaveValue("allow edits");
    expect(screen.getByTestId("hitl-review-allow-edits")).toBeChecked();
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(sent).toHaveLength(1);

    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(3));
    expect(puts).toEqual([1, 2]);
    // One header each (a second copy would read "a, a"), and a changeset per save.
    expect(sent.map((s) => s.note)).toEqual(["allow%20edits", "allow%20edits"]);
    expect(sent[1]!.changeset).not.toBe(sent[0]!.changeset);
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
    await waitFor(() => expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument());

    await openTab("Safety & approvals");
    await user.click(screen.getByTestId("hitl-review-allow-edits"));
    expect(screen.getByTestId("change-note-input")).toHaveValue("");
  });

  it("sends nothing and opens no dialog while a conflict is open, and keeps the reason", async () => {
    const user = await refusedSave({
      workflows: [],
      hitlConfig: {
        timeoutPolicy: "WAIT_INDEFINITELY",
        review: { allowAnswerEdits: false, approvalCategory: "a.b" },
      },
    });
    expect(screen.getByTestId("merge-conflict-review")).toBeInTheDocument();

    await user.click(screen.getByTestId("save-btn"));
    await user.keyboard("{Control>}s{/Control}");
    await act(() => new Promise((r) => setTimeout(r, 50)));
    expect(puts).toEqual([1]);
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
    expect(screen.getByTestId("change-note-input")).toHaveValue("allow edits");

    await user.click(screen.getByTestId("merge-keep-mine-review"));
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(3));
    expect(sent.map((s) => s.note)).toEqual(["allow%20edits", "allow%20edits"]);
  });
});

/** Both editors work on `hitlConfig`; the other one's change must survive the retry. */
describe("Agent detail — a conflicting save over hitlConfig", () => {
  const review = { allowAnswerEdits: false };

  async function refusedReviewSave(theirs: Agent["hitlConfig"]) {
    docs[1] = { workflows: [], hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", review } };
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Safety & approvals");
    await user.click(screen.getByTestId("hitl-review-allow-edits"));

    current = 2;
    docs[2] = { workflows: [], hitlConfig: theirs };
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
    return user;
  }

  it("keeps a tool-approval requirement somebody else restored", async () => {
    const toolApprovals = { requireApproval: ["http.post:*"] };
    const user = await refusedReviewSave({ timeoutPolicy: "WAIT_INDEFINITELY", toolApprovals, review });

    expect(screen.queryByTestId("merge-conflicts")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(3));
    expect(docs[3]!.hitlConfig).toEqual({
      timeoutPolicy: "WAIT_INDEFINITELY",
      toolApprovals,
      review: { allowAnswerEdits: true },
    });
  });

  it("an open choice stays single and unresolved when yet another version arrives by refetch", async () => {
    const user = await refusedReviewSave({ review: { allowAnswerEdits: false, approvalCategory: "a.b" } });
    expect(screen.getByTestId("merge-conflict-review")).toBeInTheDocument();

    current = 3;
    docs[3] = { ...docs[2]!, description: "edited again" };
    await refetchAll();

    expect(screen.getByTestId("version-picker")).toHaveValue("2");
    expect(screen.getAllByTestId("merge-conflict-review")).toHaveLength(1);
    await user.click(screen.getByTestId("save-btn"));
    expect(puts).toEqual([1]);

    await user.click(screen.getByTestId("merge-keep-mine-review"));
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("3"));
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(4));
    expect(puts).toEqual([1, 2, 3]);
    expect(docs[4]).toMatchObject({ description: "edited again", hitlConfig: { review: { allowAnswerEdits: true } } });
  });

  it.each([
    ["merge-keep-mine-review", { allowAnswerEdits: true }],
    ["merge-use-saved-review", { allowAnswerEdits: false, approvalCategory: "a.b" }],
  ])("asks which value to keep when both changed it, and saves nothing until then (%s)", async (choice, saved) => {
    const user = await refusedReviewSave({ review: { allowAnswerEdits: false, approvalCategory: "a.b" } });

    expect(screen.getByTestId("merge-conflict-review")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-btn"));
    expect(puts).toEqual([1]);

    await user.click(screen.getByTestId(choice));
    expect(screen.queryByTestId("merge-conflicts")).not.toBeInTheDocument();
    if (choice === "merge-keep-mine-review") {
      await user.click(screen.getByTestId("save-btn"));
      await waitFor(() => expect(current).toBe(3));
      expect(docs[3]!.hitlConfig?.review).toEqual(saved);
    } else {
      // The saved value was all there was to change.
      expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
    }
  });
});

/** A window focus or an invalidation can bring in a version somebody else saved while a draft is open. */
describe("Agent detail — a newer version arriving by refetch while a draft is open", () => {
  const review = { allowAnswerEdits: false };
  const toolApprovals = { requireApproval: ["http.post:*"] };

  async function openDraft() {
    docs[1] = { workflows: [], description: "original", hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", review } };
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Safety & approvals");
    await user.click(screen.getByTestId("hitl-review-allow-edits"));
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    return user;
  }

  function saveElsewhere() {
    current = 2;
    docs[2] = {
      workflows: [],
      description: "edited elsewhere",
      hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", toolApprovals, review },
    };
  }

  it("does not overwrite the other change: the save is refused, merged, and lands with both", async () => {
    const user = await openDraft();
    saveElsewhere();
    await refetchAll();

    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(puts.length).toBe(1));
    await act(() => new Promise((r) => setTimeout(r, 50)));
    // Addressed to the version the draft was built on, so the backend refuses it.
    expect(puts).toEqual([1]);
    await waitFor(() => expect(toast.error).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));

    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(current).toBe(3));
    expect(puts).toEqual([1, 2]);
    expect(docs[3]).toEqual({
      workflows: [],
      description: "edited elsewhere",
      hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", toolApprovals, review: { allowAnswerEdits: true } },
    });
  });

  it("stays on the draft's version, keeping the edit, and follows the newest again once discarded", async () => {
    const user = await openDraft();
    saveElsewhere();
    await refetchAll();

    expect(screen.getByTestId("version-picker")).toHaveValue("1");
    expect(screen.getByTestId("non-latest-warning")).toBeInTheDocument();
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();

    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));
    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
  });

  it("follows the newest version when the edit was undone by hand, leaving no stale draft", async () => {
    const user = await openDraft();
    await openTab("Safety & approvals");
    await user.click(screen.getByTestId("hitl-review-allow-edits"));
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();

    saveElsewhere();
    await refetchAll();

    await waitFor(() => expect(screen.getByTestId("version-picker")).toHaveValue("2"));
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
  });

  it("an unchanged refetch leaves the draft alone", async () => {
    await openDraft();
    await refetchAll();

    expect(screen.getByTestId("version-badge")).toHaveTextContent("v1");
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("merge-conflicts")).not.toBeInTheDocument();
    expect(toast.error).not.toHaveBeenCalled();
  });
});

describe("Agent detail — edits held outside the draft", () => {
  it("a refused outcome action counts as unsaved, and Discard drops it", async () => {
    docs[1] = { workflows: [], healthConfig: {} };
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Quality");
    expect(screen.getByTestId("discard-btn")).toBeDisabled();

    await user.type(screen.getByTestId("outcome-actions-input"), "CONVERSATION_START");
    await user.tab();

    expect(screen.getByTestId("discard-btn")).toBeEnabled();
    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));
    expect(screen.queryByTestId("dirty-indicator")).not.toBeInTheDocument();
  });

  it("Discard also forgets the memory rules the section had kept", async () => {
    docs[1] = { workflows: [], enableMemoryTools: false };
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Memory");
    await user.click(screen.getByTestId("memory-own-rules"));
    await user.selectOptions(screen.getByTestId("memory-default-visibility"), "global");
    await user.click(screen.getByTestId("discard-btn"));
    await user.click(screen.getByTestId("unsaved-confirm"));

    await user.click(screen.getByTestId("memory-own-rules"));
    expect(screen.getByTestId("memory-default-visibility")).toHaveValue("self");
  });

  it("says that all-default pause settings next to review settings are not stored", async () => {
    docs[1] = { workflows: [], hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", onRejection: "SKIP", review: {} } };
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId("version-badge")).toHaveTextContent("v1"));
    await openTab("Safety & approvals");
    expect(screen.queryByTestId("hitl-defaults-not-stored")).not.toBeInTheDocument();

    await user.click(screen.getByTestId("hitl-config-enabled"));
    expect(screen.getByTestId("hitl-defaults-not-stored")).toBeInTheDocument();
  });
});
