import { describe, it, expect } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { SchedulesPage } from "@/pages/schedules";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

function renderSchedules() {
  return renderWithProviders(<SchedulesPage />, {
    initialRoute: "/manage/schedules",
  });
}

function scheduleRow(overrides: Record<string, unknown>) {
  return {
    triggerType: "CRON",
    agentId: "agent1",
    agentVersion: 0,
    environment: "production",
    cronExpression: "0 3 * * *",
    message: "tick",
    conversationStrategy: "new",
    enabled: true,
    fireStatus: "PENDING",
    failCount: 0,
    timeZone: "UTC",
    ...overrides,
  };
}

// ── Editing must not rewire a schedule's fire path ─────────────────────────
//
// The edit form can only express a chat schedule and a PUT is a full replace,
// so saving a RAG-ingestion, dream or team-cadence schedule dropped its
// metadata marker and turned it into one that messages an agent.

describe("SchedulesPage — system-managed schedules", () => {
  it.each([
    ["rag-1", { ragIngestion: true, ragConfigId: "kb1", sourceId: "s1" }],
    ["dream-1", { dreamType: "dream_consolidation" }],
    ["cadence-1", { teamCadenceType: "standup", groupId: "g1" }],
  ])(
    "offers no edit action for %s and marks it as system-managed",
    async (id, metadata) => {
      server.use(
        http.get("*/schedulestore/schedules", () =>
          HttpResponse.json([
            scheduleRow({ id, name: `System ${id}`, metadata }),
            scheduleRow({ id: "chat-1", name: "Chat schedule" }),
          ])
        )
      );

      renderSchedules();
      await waitFor(() =>
        expect(
          screen.getByTestId(`system-schedule-badge-${id}`)
        ).toBeInTheDocument()
      );
      expect(screen.queryByTestId(`edit-${id}`)).not.toBeInTheDocument();
      // An ordinary chat schedule keeps its edit action.
      expect(screen.getByTestId("edit-chat-1")).toBeInTheDocument();
      expect(
        screen.queryByTestId("system-schedule-badge-chat-1")
      ).not.toBeInTheDocument();
    }
  );

  it("shows the alerts-maintenance schedule as system-managed, with no edit, toggle or delete", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({ id: "alerts-1", name: "alerts-maintenance", metadata: { alertType: "alert_maintenance" } }),
          scheduleRow({ id: "chat-1", name: "Chat schedule" }),
        ])
      )
    );
    renderSchedules();
    await waitFor(() => expect(screen.getByTestId("system-schedule-badge-alerts-1")).toBeInTheDocument());
    expect(screen.queryByTestId("edit-alerts-1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("toggle-alerts-1")).not.toBeInTheDocument();
    expect(screen.queryByTestId("delete-alerts-1")).not.toBeInTheDocument();
    expect(screen.getByTestId("delete-chat-1")).toBeInTheDocument();
    expect(screen.getByTestId("toggle-chat-1")).toBeInTheDocument();
  });

  it("offers no retry or dismiss for a dead-lettered server-owned schedule — not on the row, not in Failed fires", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({
            id: "alerts-1",
            name: "alerts-maintenance",
            metadata: { alertType: "alert_maintenance" },
            fireStatus: "DEAD_LETTERED",
            failCount: 5,
          }),
          scheduleRow({ id: "dl-1", name: "Dead one", fireStatus: "DEAD_LETTERED", failCount: 3 }),
        ])
      ),
      http.get("*/schedulestore/schedules/admin/failed", () =>
        HttpResponse.json([
          { id: "log-alerts", scheduleId: "alerts-1", fireTime: new Date().toISOString(), status: "DEAD_LETTERED", attemptNumber: 5 },
          { id: "log-dl", scheduleId: "dl-1", fireTime: new Date().toISOString(), status: "DEAD_LETTERED", attemptNumber: 3 },
        ])
      )
    );
    const user = userEvent.setup();
    renderSchedules();
    await waitFor(() => expect(screen.getByTestId("retry-dl-1")).toBeInTheDocument());
    expect(screen.queryByTestId("retry-alerts-1")).not.toBeInTheDocument();

    await user.click(await screen.findByTestId("tab-failed"));
    const table = await screen.findByTestId("failed-fires-table");
    await waitFor(() => expect(within(table).getByTestId("failed-retry-dl-1")).toBeInTheDocument());
    expect(within(table).queryByTestId("failed-retry-alerts-1")).not.toBeInTheDocument();
    expect(within(table).queryByTestId("failed-dismiss-alerts-1")).not.toBeInTheDocument();
    expect(within(table).getByTestId("failed-no-action-log-alerts")).toBeInTheDocument();
  });

  it("links an ingestion schedule to the knowledge base it is changed on", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({
            id: "rag-1",
            name: "rag-ingestion:kb1:s1",
            metadata: { ragIngestion: true, ragConfigId: "kb1", ragConfigVersion: 3, sourceId: "s1" },
          }),
          scheduleRow({ id: "dream-1", name: "Dream", metadata: { dreamType: "dream_consolidation" } }),
        ])
      )
    );

    renderSchedules();
    const link = await screen.findByTestId("rag-schedule-link-rag-1");
    expect(link).toHaveAttribute("href", "/manage/resources/rag/kb1?version=3");
    // Only ingestion schedules know which knowledge base they belong to.
    expect(screen.queryByTestId("rag-schedule-link-dream-1")).not.toBeInTheDocument();
  });
});

describe("SchedulesPage — edit keeps what the form does not own", () => {
  it("echoes tenantId, allowSelfScheduling and metadata from the freshest row, and never sends enabled", async () => {
    let enabledNow = true;
    let putBody: Record<string, unknown> | null = null;
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({
            id: "chat-1",
            name: "Chat schedule",
            enabled: enabledNow,
            tenantId: "tenant-a",
            allowSelfScheduling: true,
            metadata: { origin: "import" },
            conversationStrategy: "persistent",
            persistentConversationId: "conv-kept",
          }),
        ])
      ),
      http.put("*/schedulestore/schedules/:id", async ({ request }) => {
        putBody = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 200 });
      })
    );

    const user = userEvent.setup();
    const { queryClient } = renderSchedules();
    await user.click(await screen.findByTestId("edit-chat-1"));
    const dialog = await screen.findByRole("dialog");

    // The persistent conversation id is fixed at creation — the backend
    // carries it over on every update, so the field must not pretend otherwise.
    const convInput = within(dialog).getByTestId("persistent-conv-input");
    expect(convInput).toHaveValue("conv-kept");
    expect(convInput).toHaveAttribute("readonly");
    expect(
      within(dialog).getByTestId("persistent-conv-readonly-hint")
    ).toBeInTheDocument();

    // Someone disables the schedule while the dialog is open.
    enabledNow = false;
    await queryClient.refetchQueries({ queryKey: ["schedules"] });

    await user.click(within(dialog).getByTestId("schedule-submit-btn"));
    await waitFor(() => expect(putBody).not.toBeNull());

    // enabled is not part of the configuration PUT at all: the server keeps
    // the stored value, and toggling goes through /enable and /disable.
    expect(putBody).not.toHaveProperty("enabled");
    expect(putBody!.tenantId).toBe("tenant-a");
    expect(putBody!.allowSelfScheduling).toBe(true);
    expect(putBody!.metadata).toEqual({ origin: "import" });
    expect(putBody!.persistentConversationId).toBeUndefined();
  });
});

describe("SchedulesPage — a disable between snapshot and save", () => {
  it("is not overwritten when the list never saw the disable", async () => {
    // The snapshot the dialog opened on still says enabled=true, and no poll
    // lands before Save: another operator's POST /disable happened meanwhile.
    // The PUT must carry nothing that could re-enable the schedule, and must
    // not call /enable either.
    let putBody: Record<string, unknown> | null = null;
    let enableCalls = 0;
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({ id: "chat-2", name: "Nightly", enabled: true }),
        ])
      ),
      http.put("*/schedulestore/schedules/:id", async ({ request }) => {
        putBody = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 200 });
      }),
      http.post("*/schedulestore/schedules/:id/enable", () => {
        enableCalls++;
        return new HttpResponse(null, { status: 200 });
      })
    );

    const user = userEvent.setup();
    renderSchedules();
    await user.click(await screen.findByTestId("edit-chat-2"));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByTestId("schedule-submit-btn"));
    await waitFor(() => expect(putBody).not.toBeNull());

    expect(putBody).not.toHaveProperty("enabled");
    expect(enableCalls).toBe(0);
  });
});

// ── The dead-letter panel lists fire logs but acts on schedules ────────────

describe("SchedulesPage — dead-letter panel acts on schedules, not logs", () => {
  it("offers retry/dismiss only on the newest log of a schedule that is dead-lettered now", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([
          scheduleRow({
            id: "dl-1",
            name: "Dead one",
            enabled: false,
            fireStatus: "DEAD_LETTERED",
            failCount: 3,
          }),
          scheduleRow({
            id: "backoff-1",
            name: "Backing off",
            fireStatus: "FAILED",
            failCount: 1,
          }),
        ])
      ),
      http.get("*/schedulestore/schedules/deleted-1", () =>
        new HttpResponse(null, { status: 404 })
      ),
      http.get("*/schedulestore/schedules/admin/failed", () =>
        HttpResponse.json([
          {
            id: "log-new",
            scheduleId: "dl-1",
            fireTime: new Date().toISOString(),
            status: "DEAD_LETTERED",
            attemptNumber: 3,
          },
          {
            id: "log-old",
            scheduleId: "dl-1",
            fireTime: new Date(Date.now() - 60_000).toISOString(),
            status: "FAILED",
            attemptNumber: 2,
          },
          {
            id: "log-backoff",
            scheduleId: "backoff-1",
            fireTime: new Date().toISOString(),
            status: "FAILED",
            attemptNumber: 1,
          },
          {
            id: "log-gone",
            scheduleId: "deleted-1",
            fireTime: new Date().toISOString(),
            status: "DEAD_LETTERED",
            attemptNumber: 3,
          },
        ])
      )
    );

    const user = userEvent.setup();
    renderSchedules();
    await user.click(await screen.findByTestId("tab-failed"));
    const table = await screen.findByTestId("failed-fires-table");

    // Exactly one retry/dismiss pair — for the dead-lettered schedule.
    await waitFor(() =>
      expect(within(table).getAllByTestId("failed-retry-dl-1")).toHaveLength(1)
    );
    expect(within(table).getAllByTestId("failed-dismiss-dl-1")).toHaveLength(1);
    // A FAILED schedule waiting out its backoff: retry would 404 and dismiss
    // could clear a live claim, so neither is offered.
    expect(
      within(table).queryByTestId("failed-retry-backoff-1")
    ).not.toBeInTheDocument();
    expect(
      within(table).queryByTestId("failed-dismiss-backoff-1")
    ).not.toBeInTheDocument();
    expect(
      within(table).getByTestId("failed-no-action-log-backoff")
    ).toHaveTextContent("Failed");
    expect(
      within(table).getByTestId("failed-no-action-log-old")
    ).toBeInTheDocument();
    expect(
      within(table).getByTestId("failed-no-action-log-gone")
    ).toHaveTextContent("Schedule no longer exists");
  });
});

describe("SchedulesPage — dead-letter panel beyond the listed page", () => {
  // The list is one page (and hides HITL timeouts from non-admins). A
  // dead-lettered schedule not on it was reported as gone and lost its actions.
  it("looks an unlisted schedule up by id and keeps its actions when it is dead-lettered", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([scheduleRow({ id: "listed-1", name: "Listed" })])
      ),
      http.get("*/schedulestore/schedules/admin/failed", () =>
        HttpResponse.json([
          {
            id: "log-far",
            scheduleId: "far-1",
            fireTime: new Date().toISOString(),
            status: "DEAD_LETTERED",
            attemptNumber: 3,
          },
          {
            id: "log-flaky",
            scheduleId: "flaky-1",
            fireTime: new Date().toISOString(),
            status: "DEAD_LETTERED",
            attemptNumber: 3,
          },
        ])
      ),
      http.get("*/schedulestore/schedules/far-1", () =>
        HttpResponse.json(
          scheduleRow({ id: "far-1", name: "Far away", enabled: false, fireStatus: "DEAD_LETTERED", failCount: 3 })
        )
      ),
      // Not a 404 — a failed lookup must not be reported as "gone".
      http.get("*/schedulestore/schedules/flaky-1", () =>
        new HttpResponse(null, { status: 500 })
      )
    );

    const user = userEvent.setup();
    renderSchedules();
    await user.click(await screen.findByTestId("tab-failed"));
    const table = await screen.findByTestId("failed-fires-table");

    await waitFor(() =>
      expect(within(table).getByTestId("failed-retry-far-1")).toBeInTheDocument()
    );
    expect(within(table).getByText("Far away")).toBeInTheDocument();
    await waitFor(() =>
      expect(within(table).getByTestId("failed-no-action-log-flaky")).toHaveTextContent("—")
    );
    expect(within(table).queryByText("Schedule no longer exists")).not.toBeInTheDocument();
  });
});


// ── A $0 per-fire cap is no cap ────────────────────────────────────────────
//
// The server reads any maxCostPerFire of 0 or less as unlimited
// (ScheduleConfiguration). A form that saved 0 under "Unlimited" unticked
// promised a ceiling the fires never had.

describe("SchedulesPage — max cost per fire", () => {
  it("will not save a $0 cap, and saves the amount once it is above zero", async () => {
    let putBody: Record<string, unknown> | null = null;
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([scheduleRow({ id: "chat-3", name: "Nightly", maxCostPerFire: 2 })]),
      ),
      http.put("*/schedulestore/schedules/:id", async ({ request }) => {
        putBody = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    const user = userEvent.setup();
    renderSchedules();
    await user.click(await screen.findByTestId("edit-chat-3"));
    const dialog = await screen.findByRole("dialog");
    const cost = within(dialog).getByTestId("maxcost-input");
    expect(cost).toHaveValue(2);

    await user.clear(cost);
    expect(within(dialog).getByTestId("maxcost-error")).toBeInTheDocument();
    expect(within(dialog).getByTestId("schedule-submit-btn")).toBeDisabled();
    await user.type(cost, "0");
    expect(within(dialog).getByTestId("schedule-submit-btn")).toBeDisabled();
    await user.click(within(dialog).getByTestId("schedule-submit-btn"));
    expect(putBody).toBeNull();

    await user.clear(cost);
    await user.type(cost, "0.5");
    await user.click(within(dialog).getByTestId("schedule-submit-btn"));
    await waitFor(() => expect(putBody).not.toBeNull());
    expect(putBody!.maxCostPerFire).toBe(0.5);
  });

  it("shows a stored $0 cap as Unlimited, which is what the server does with it", async () => {
    server.use(
      http.get("*/schedulestore/schedules", () =>
        HttpResponse.json([scheduleRow({ id: "chat-4", name: "Nightly", maxCostPerFire: 0 })]),
      ),
    );
    const user = userEvent.setup();
    renderSchedules();
    await user.click(await screen.findByTestId("edit-chat-4"));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByTestId("maxcost-unlimited")).toBeChecked();
  });
});
