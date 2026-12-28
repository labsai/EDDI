import { describe, it, expect, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { toast } from "sonner";
import { http, HttpResponse } from "msw";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { MOCK_EMAIL_LOG } from "@eddi/app-kit/test/mocks/handlers";
import { EmailMailLog } from "@/components/channels/email-mail-log";
import { EmailPlatformFields } from "@/components/channels/email-settings";

/** How many mail-log list reads have come back to the hook: a completion signal at the API boundary. */
const api = vi.hoisted(() => ({ settled: 0 }));
vi.mock("@/lib/api/email-log", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/api/email-log")>();
  return {
    ...actual,
    getEmailLog: async (...args: Parameters<typeof actual.getEmailLog>) => {
      try {
        return await actual.getEmailLog(...args);
      } finally {
        api.settled++;
      }
    },
  };
});

describe("EmailMailLog", () => {
  it("lists the integration's rows with their state and reason", async () => {
    renderWithProviders(<EmailMailLog channelId="ch-email" />);

    expect(await screen.findByTestId("email-log-row-log-1")).toBeInTheDocument();
    expect(screen.getByTestId("email-log-row-log-2")).toBeInTheDocument();
    expect(screen.getByTestId("email-log-reason-log-1")).toHaveTextContent("blocked:not_allowlisted");
    expect(screen.getByTestId("email-log-state-log-1")).toHaveTextContent("REFUSED");
    expect(screen.queryByTestId("email-log-load-more")).not.toBeInTheDocument();
  });

  it("sends the filters to the server and starts a new list", async () => {
    const seen: string[] = [];
    const row = (id: string) => ({ ...MOCK_EMAIL_LOG[0], id });
    server.use(
      http.get("*/channelstore/channels/:id/email-log", ({ request }) => {
        const query = new URL(request.url).search;
        seen.push(query);
        const id = query.includes("state=") ? "filtered" : query.includes("reason=") ? "reason-only" : "unfiltered";
        return HttpResponse.json({ rows: [row(id)], nextCursor: null });
      }),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-unfiltered")).toBeInTheDocument();

    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "REFUSED");
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-reason"), "blocked");

    expect(await screen.findByTestId("email-log-row-filtered")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-row-unfiltered")).not.toBeInTheDocument();
    await waitFor(() => expect(seen.some((q) => q.includes("state=REFUSED") && q.includes("reason=blocked"))).toBe(true));
    expect(seen[0]).not.toContain("state=");

    // "All" removes each key again: state first leaves a reason-only list...
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "");
    expect(await screen.findByTestId("email-log-row-reason-only")).toBeInTheDocument();
    // ...and clearing the reason too is the unfiltered list.
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-reason"), "");
    expect(await screen.findByTestId("email-log-row-unfiltered")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-row-reason-only")).not.toBeInTheDocument();
  });

  it("explains the reasons an administrator can act on, and a withheld role", async () => {
    const row = (id: string, extra: object) => ({ ...MOCK_EMAIL_LOG[0], id, ...extra });
    server.use(
      http.get("*/channelstore/channels/:id/email-log", () =>
        HttpResponse.json({
          rows: [
            row("complex", { reason: "parse_error:TOO_COMPLEX", reasonCategory: "parse_error" }),
            row("limit", { reason: "daily_limit", reasonCategory: "daily_limit" }),
            row("role", { state: "DONE", reason: null, reasonCategory: null, notice: "role_withheld:owner" }),
            row("plain", { reason: "blocked:blocklist", reasonCategory: "blocked" }),
          ],
          nextCursor: null,
        }),
      ),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);

    expect(await screen.findByTestId("email-log-why-complex")).toHaveTextContent("plain text");
    expect(screen.getByTestId("email-log-why-limit")).toHaveTextContent("next UTC day");
    expect(screen.getByTestId("email-log-notice-role")).toHaveTextContent("owner");
    expect(screen.queryByTestId("email-log-why-plain")).not.toBeInTheDocument();
  });

  /** A reply whose `waiting` recipients an unproven report names; a decision about any other is a 404. */
  function serveUndelivered(waiting: string[], state = "FAILED") {
    const bodies: unknown[] = [];
    const rows = () => [
      {
        ...MOCK_EMAIL_LOG[0],
        id: "reply",
        direction: "OUT",
        kind: "REPLY",
        state,
        reason: "BOUNCED: 5.1.1",
        reasonCategory: "BOUNCED",
        undelivered: waiting.map((address) => ({ address, status: "5.1.1" })),
      },
    ];
    server.use(
      http.get("*/channelstore/channels/:id/email-log", () => HttpResponse.json({ rows: rows(), nextCursor: null })),
      http.post("*/channelstore/channels/:id/email-log/lookup", () => HttpResponse.json(rows())),
      http.post("*/channelstore/channels/:id/email-suppressions", async ({ request }) => {
        const body = (await request.json()) as { address: string };
        bodies.push(body);
        const at = waiting.indexOf(body.address);
        if (at < 0) return HttpResponse.json({ error: "gone" }, { status: 404 });
        waiting.splice(at, 1);
        return HttpResponse.json({ addressHash: "sha256:ab", domain: "example.com", reason: "suppressed", createdAt: null });
      }),
    );
    return bodies;
  }

  it("offers one button per recipient an unproven report names, whatever the row's state, and stops only that one", async () => {
    const bodies = serveUndelivered(["bob@example.com", "carol@example.com"]);
    renderWithProviders(<EmailMailLog channelId="ch-email" />);

    const bob = await screen.findByTestId("email-log-stop-reply-bob@example.com");
    expect(bob).toHaveAccessibleDescription("bob@example.com (5.1.1)");
    expect(screen.getByTestId("email-log-why-reply")).toHaveTextContent("nothing proves who wrote the report");
    await userEvent.click(bob);

    await waitFor(() => expect(screen.queryByTestId("email-log-stop-reply-bob@example.com")).not.toBeInTheDocument());
    expect(screen.getByTestId("email-log-stop-reply-carol@example.com")).toBeInTheDocument();
    expect(bodies).toEqual([{ logRowId: "reply", address: "bob@example.com" }]);
  });

  it("says that nothing was stopped, and refreshes, when somebody decided it meanwhile", async () => {
    const info = vi.spyOn(toast, "info");
    const waiting = ["bob@example.com"];
    serveUndelivered(waiting);
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const button = await screen.findByTestId("email-log-stop-reply-bob@example.com");
    waiting.splice(0, 1, "carol@example.com");

    await userEvent.click(button);

    expect(await screen.findByTestId("email-log-stop-reply-carol@example.com")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-stop-reply-bob@example.com")).not.toBeInTheDocument();
    await waitFor(() => expect(info).toHaveBeenCalledWith(expect.stringContaining("Nothing was stopped")));
    expect(waiting).toEqual(["carol@example.com"]);
  });

  it("refreshes the looked-up message too once mail to its recipient is stopped", async () => {
    serveUndelivered(["bob@example.com"]);
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    await screen.findByTestId("email-log-table");
    await userEvent.type(screen.getByTestId("email-log-lookup-input"), "<reply@example.com>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));
    const result = await screen.findByTestId("email-log-lookup-result");

    await userEvent.click(within(result).getByTestId("email-log-stop-reply-bob@example.com"));

    await waitFor(() => expect(screen.queryAllByTestId("email-log-stop-reply-bob@example.com")).toHaveLength(0));
    expect(screen.getByTestId("email-log-lookup-result")).toBeInTheDocument();
  });

  // ── Edit access withdrawn: one denial for the whole log ─────────────────────
  // A 403 from any mail-log request (or the lookup) drops every cached page of
  // the integration's log, stops fetching, and only Retry lifts it.

  const LOG_KEY = ["channels", "ch-email", "email-log"];
  type Mode = "ok" | "forbidden" | "down";
  function serveLog(state: { mode: Mode; downHits: number; okHits?: number }) {
    server.use(
      http.get("*/channelstore/channels/:id/email-log", ({ request }) => {
        if (state.mode === "forbidden") return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        if (state.mode === "down") {
          state.downHits++;
          return HttpResponse.error();
        }
        state.okHits = (state.okHits ?? 0) + 1;
        const filtered = new URL(request.url).searchParams.has("state");
        return HttpResponse.json({ rows: [{ ...MOCK_EMAIL_LOG[0], id: filtered ? "refused" : "all" }], nextCursor: null });
      }),
    );
  }

  it("hides rows already loaded once the log answers 403, and the lookup with them", async () => {
    const state = { mode: "ok" as Mode, downHits: 0 };
    serveLog(state);
    const { queryClient } = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();

    state.mode = "forbidden";
    await queryClient.refetchQueries({ queryKey: LOG_KEY });

    await waitFor(() => expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument());
    expect(screen.getByTestId("error-state")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
    // No page of the log is left in the cache (a disabled observer may keep an empty entry).
    await waitFor(() => expect(queryClient.getQueryCache().findAll({ queryKey: LOG_KEY }).every((q) => q.state.data === undefined)).toBe(true));
  });

  it("drops every cached filter on a 403: going back to another filter shows nothing and fetches nothing", async () => {
    const state = { mode: "ok" as Mode, downHits: 0 };
    let requests = 0;
    server.use(
      http.get("*/channelstore/channels/:id/email-log", () => {
        requests++;
        return state.mode === "forbidden"
          ? HttpResponse.json({ error: "forbidden" }, { status: 403 })
          : HttpResponse.json({ rows: [{ ...MOCK_EMAIL_LOG[0], id: "cached" }], nextCursor: null });
      }),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-cached")).toBeInTheDocument();

    state.mode = "forbidden";
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "REFUSED");
    expect(await screen.findByTestId("error-state")).toBeInTheDocument();
    const afterDenial = requests;

    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "");
    expect(screen.getByTestId("error-state")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-row-cached")).not.toBeInTheDocument();
    expect(requests).toBe(afterDenial); // nothing fetched while denied
  });

  it("only Retry lifts the denial, with a fresh request", async () => {
    const state = { mode: "forbidden" as Mode, downHits: 0 };
    serveLog(state);
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("error-state")).toBeInTheDocument();

    state.mode = "ok";
    await userEvent.click(screen.getByTestId("error-state-retry"));

    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();
    expect(screen.getByTestId("email-log-lookup-input")).toBeInTheDocument();
  });

  it("counts a 403 that arrives after the filter has already changed", async () => {
    let release: (() => void) | null = null;
    const state = { mode: "ok" as Mode, downHits: 0 };
    server.use(
      http.get("*/channelstore/channels/:id/email-log", async ({ request }) => {
        if (new URL(request.url).searchParams.has("state")) {
          await new Promise<void>((resolve) => {
            release = resolve;
          });
          return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        }
        if (state.mode === "down") {
          state.downHits++;
          return HttpResponse.error();
        }
        return HttpResponse.json({ rows: [{ ...MOCK_EMAIL_LOG[0], id: "all" }], nextCursor: null });
      }),
    );
    const { queryClient } = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();

    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "REFUSED");
    await waitFor(() => expect(release).not.toBeNull());
    state.mode = "down";
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "");
    await waitFor(() => expect(state.downHits).toBeGreaterThan(0));
    await waitFor(() => expect(queryClient.isFetching({ queryKey: [...LOG_KEY, {}], exact: true })).toBe(0));
    expect(screen.getByTestId("email-log-row-all")).toBeInTheDocument();

    release!(); // the off-screen request now comes back 403
    await waitFor(() => expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument());
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
  });

  it("does not let a response to a request sent before the denial lift it", async () => {
    let releaseAll: (() => void) | null = null;
    let holdAll = false;
    server.use(
      http.get("*/channelstore/channels/:id/email-log", async ({ request }) => {
        if (new URL(request.url).searchParams.has("state")) return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        if (holdAll) {
          await new Promise<void>((resolve) => {
            releaseAll = resolve;
          });
        }
        return HttpResponse.json({ rows: [{ ...MOCK_EMAIL_LOG[0], id: "late" }], nextCursor: null });
      }),
    );
    const { queryClient } = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-late")).toBeInTheDocument();

    // A refetch of the list passes the server's check and is still in flight...
    holdAll = true;
    void queryClient.refetchQueries({ queryKey: LOG_KEY });
    await waitFor(() => expect(releaseAll).not.toBeNull());
    // ...when another filter answers 403.
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "REFUSED");
    expect(await screen.findByTestId("error-state")).toBeInTheDocument();

    const settledBefore = api.settled;
    releaseAll!(); // the earlier request's success arrives afterwards
    await waitFor(() => expect(api.settled).toBeGreaterThan(settledBefore));
    await new Promise((resolve) => setTimeout(resolve, 0)); // and the hook's code after it has run
    await userEvent.selectOptions(screen.getByTestId("email-log-filter-state"), "");
    expect(queryClient.getQueryData(["email-log-denial", "ch-email"])).toBeTruthy();
    expect(screen.queryByTestId("email-log-row-late")).not.toBeInTheDocument();
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
    expect(screen.getByTestId("error-state")).toBeInTheDocument();
  });

  it("leaves no cached rows behind for a remount on the same cache", async () => {
    const state = { mode: "ok" as Mode, downHits: 0 };
    serveLog(state);
    const first = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const { queryClient } = first;
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();
    state.mode = "forbidden";
    await queryClient.refetchQueries({ queryKey: LOG_KEY });
    await waitFor(() => expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument());
    first.unmount();

    // Back later, same cache: the denial is still recorded, nothing is cached,
    // nothing is fetched until Retry.
    state.mode = "down";
    renderPage("/", <EmailMailLog channelId="ch-email" />, "/", queryClient);
    expect(await screen.findByTestId("error-state-retry")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument();
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
    expect(state.downHits).toBe(0);
  });

  it("a 403 from the Message-ID lookup denies the whole log", async () => {
    const state = { mode: "ok" as Mode, downHits: 0 };
    serveLog(state);
    server.use(
      http.post("*/channelstore/channels/:id/email-log/lookup", () => HttpResponse.json({ error: "forbidden" }, { status: 403 })),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();

    await userEvent.type(screen.getByTestId("email-log-lookup-input"), "<m@x.example>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));

    await waitFor(() => expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument());
    expect(screen.getByTestId("error-state")).toBeInTheDocument();
  });

  it("a Retry that fails on the network keeps rows and lookup hidden, with Retry still offered", async () => {
    const state = { mode: "forbidden" as Mode, downHits: 0, okHits: 0 };
    serveLog(state);
    const { queryClient } = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    expect(await screen.findByTestId("error-state")).toBeInTheDocument();

    state.mode = "down";
    await userEvent.click(screen.getByTestId("error-state-retry"));
    await waitFor(() => expect(state.downHits).toBeGreaterThan(0));
    // The hook retries a network error, so wait until the attempt has settled in
    // error: a click during its backoff would join it instead of starting one.
    await waitFor(
      () => {
        const query = queryClient.getQueryState([...LOG_KEY, {}]);
        expect(query?.status).toBe("error");
        expect(query?.fetchStatus).toBe("idle");
      },
      { timeout: 8000 },
    );
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
    expect(screen.getByTestId("error-state-retry")).toBeInTheDocument();

    state.mode = "ok";
    await userEvent.click(screen.getByTestId("error-state-retry"));
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();
    expect(state.okHits).toBe(1); // the click started a request of its own
    expect(screen.getByTestId("email-log-lookup-input")).toBeInTheDocument();
  }, 15000);

  it("keeps a denial past the cache's idle collection: nothing is fetched until Retry", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      const state = { mode: "forbidden" as Mode, downHits: 0, okHits: 0 };
      serveLog(state);
      const { queryClient } = renderWithProviders(<EmailMailLog channelId="ch-email" />);
      expect(await screen.findByTestId("error-state")).toBeInTheDocument();

      // Nothing observes the denial, and the default gcTime is five minutes: were
      // it collected, the section would fetch (and here show) the log unasked.
      state.mode = "ok";
      await vi.advanceTimersByTimeAsync(10 * 60 * 1000);
      expect(queryClient.getQueryData(["email-log-denial", "ch-email"])).toBeTruthy();
      expect(state.okHits).toBe(0);
      expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument();
      expect(screen.getByTestId("error-state-retry")).toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it("hides a lookup's outcome once the field names another Message-ID", async () => {
    server.use(
      http.post("*/channelstore/channels/:id/email-log/lookup", () => HttpResponse.json([{ ...MOCK_EMAIL_LOG[0], id: "found" }])),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const input = await screen.findByTestId("email-log-lookup-input");
    await userEvent.type(input, "<a@x.example>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));
    expect(await screen.findByTestId("email-log-lookup-result")).toBeInTheDocument();

    await userEvent.clear(input);
    await userEvent.type(input, "<b@x.example>");
    expect(screen.queryByTestId("email-log-lookup-result")).not.toBeInTheDocument();
  });

  it("a list 403 that arrives after the section unmounted still drops the cached rows", async () => {
    let release: (() => void) | null = null;
    let hold = false;
    const state = { mode: "ok" as Mode, downHits: 0 };
    server.use(
      http.get("*/channelstore/channels/:id/email-log", async () => {
        if (hold) {
          await new Promise<void>((resolve) => {
            release = resolve;
          });
          return HttpResponse.json({ error: "forbidden" }, { status: 403 });
        }
        if (state.mode === "down") {
          state.downHits++;
          return HttpResponse.error();
        }
        return HttpResponse.json({ rows: [{ ...MOCK_EMAIL_LOG[0], id: "all" }], nextCursor: null });
      }),
    );
    const first = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const { queryClient } = first;
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();

    hold = true;
    void queryClient.refetchQueries({ queryKey: LOG_KEY });
    await waitFor(() => expect(release).not.toBeNull());
    first.unmount();
    release!(); // 403 while nobody is looking
    await waitFor(() => expect(queryClient.getQueryCache().findAll({ queryKey: LOG_KEY })).toHaveLength(0));

    hold = false;
    state.mode = "down";
    renderPage("/", <EmailMailLog channelId="ch-email" />, "/", queryClient);
    expect(await screen.findByTestId("error-state")).toBeInTheDocument();
    expect(screen.queryByTestId("email-log-row-all")).not.toBeInTheDocument();
    expect(screen.queryByTestId("email-log-lookup-input")).not.toBeInTheDocument();
  });

  it("a lookup 403 that arrives after the section unmounted still drops the cached rows", async () => {
    let release: (() => void) | null = null;
    const state = { mode: "ok" as Mode, downHits: 0 };
    serveLog(state);
    server.use(
      http.post("*/channelstore/channels/:id/email-log/lookup", async () => {
        await new Promise<void>((resolve) => {
          release = resolve;
        });
        return HttpResponse.json({ error: "forbidden" }, { status: 403 });
      }),
    );
    const first = renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const { queryClient } = first;
    expect(await screen.findByTestId("email-log-row-all")).toBeInTheDocument();

    await userEvent.type(screen.getByTestId("email-log-lookup-input"), "<m@x.example>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));
    await waitFor(() => expect(release).not.toBeNull());
    first.unmount();
    release!();
    await waitFor(() => expect(queryClient.getQueryCache().findAll({ queryKey: LOG_KEY })).toHaveLength(0));
  });

  it("loads the next page with the cursor the server returned", async () => {
    const afters: (string | null)[] = [];
    server.use(
      http.get("*/channelstore/channels/:id/email-log", ({ request }) => {
        const after = new URL(request.url).searchParams.get("after");
        afters.push(after);
        const row = (id: string) => ({
          id, kind: "TRIGGER", direction: "IN", messageId: `<${id}@x.example>`, state: "DONE", reason: null, reasonCategory: null,
          conversationId: null, counterpart: "a@x.example", attempts: 0, createdAt: "2026-11-17T10:00:00Z", updatedAt: null,
        });
        return HttpResponse.json(after ? { rows: [row("p2")], nextCursor: null } : { rows: [row("p1")], nextCursor: "cursor-1" });
      }),
    );
    renderWithProviders(<EmailMailLog channelId="ch-email" />);

    await userEvent.click(await screen.findByTestId("email-log-load-more"));

    expect(await screen.findByTestId("email-log-row-p2")).toBeInTheDocument();
    expect(screen.getByTestId("email-log-row-p1")).toBeInTheDocument();
    expect(afters).toEqual([null, "cursor-1"]);
    expect(screen.queryByTestId("email-log-load-more")).not.toBeInTheDocument();
  });

  it("looks a Message-ID up, and says so when the log has none", async () => {
    renderWithProviders(<EmailMailLog channelId="ch-email" />);
    const input = await screen.findByTestId("email-log-lookup-input");

    await userEvent.type(input, "<CAF0002@mail.supplier-a.example>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));
    const result = await screen.findByTestId("email-log-lookup-result");
    expect(result).toHaveTextContent("DONE");
    expect(result).toHaveTextContent("6a1b2c3d4e5f60718293a4b5");
    expect(result).not.toHaveTextContent("SENT");

    await userEvent.clear(input);
    await userEvent.type(input, "<gone@x.example>");
    await userEvent.click(screen.getByTestId("email-log-lookup-btn"));
    expect(await screen.findByTestId("email-log-lookup-not-found")).toBeInTheDocument();
  });

  it("shows an error state when the log cannot be read", async () => {
    server.use(http.get("*/channelstore/channels/:id/email-log", () => HttpResponse.json({ error: "forbidden" }, { status: 403 })));
    renderWithProviders(<EmailMailLog channelId="ch-email" />);

    expect(await screen.findByTestId("error-state")).toBeInTheDocument();
  });
});

describe("ownerDigest field", () => {
  it("writes daily, and removes the key for off", async () => {
    const changes: Record<string, string>[] = [];
    const { rerender } = renderWithProviders(
      <EmailPlatformFields advancedOpen platformConfig={{ mode: "trigger" }} onChange={(pc) => changes.push(pc)} />,
    );
    const select = screen.getByTestId("email-owner-digest");
    expect(select).toHaveValue("off");

    await userEvent.selectOptions(select, "daily");
    expect(changes[changes.length - 1]).toEqual({ mode: "trigger", ownerDigest: "daily" });

    rerender(<EmailPlatformFields advancedOpen platformConfig={{ mode: "trigger", ownerDigest: "daily" }} onChange={(pc) => changes.push(pc)} />);
    await userEvent.selectOptions(screen.getByTestId("email-owner-digest"), "off");
    expect(changes[changes.length - 1]).toEqual({ mode: "trigger" });
  });
});
