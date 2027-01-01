import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { blankRule, WATCH_ALERT_EVENTS } from "@eddi/app-kit/lib/api/alerts";
import { AlertRuleEditor } from "@/components/alerts/alert-rule-editor";
import { AlertsPage } from "@/pages/alerts";
import { ruleProblems } from "@/lib/alert-rules";

describe("WATCH alert rules", () => {
  it("names no agent and needs at least one event", () => {
    const rule = { ...blankRule("WATCH", "agent1"), name: "Feeds" };
    expect(rule.scope).toEqual({ allAgents: false, agentIds: [] });
    expect(rule.condition).toEqual({ watchIds: [], watchEvents: WATCH_ALERT_EVENTS });
    expect(ruleProblems(rule)).toEqual([]);
    expect(ruleProblems({ ...rule, condition: { watchEvents: [] } })).toEqual(["condition"]);
  });

  it("edits watches and events, without an agent scope, and saves them", async () => {
    let saved: unknown;
    server.use(
      http.get("*/channelstore/channels/descriptors", () =>
        HttpResponse.json([{ resource: "eddi://ai.labs.channel/channelstore/channels/ch-watch?version=1", name: "City feeds", createdOn: 1, lastModifiedOn: 1 }]),
      ),
      http.post("*/alerts/rules", async ({ request }) => {
        saved = await request.json();
        return HttpResponse.json(saved as object, { status: 201 });
      }),
    );
    const onDone = vi.fn();
    renderWithProviders(<AlertRuleEditor initial={{ ...blankRule("RATING", ""), name: "Feeds" }} isAdmin onDone={onDone} />);
    const user = userEvent.setup();
    await user.selectOptions(screen.getByTestId("alert-rule-source"), "WATCH");
    expect(screen.queryByTestId("alert-rule-all-agents")).not.toBeInTheDocument();
    await user.click(await screen.findByTestId("alert-rule-watch-id-ch-watch"));
    await user.click(screen.getByTestId("alert-rule-watch-event-WAITING_OVERFLOW"));
    await user.click(screen.getByTestId("alert-rule-save"));
    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(saved).toMatchObject({
      source: "WATCH",
      scope: { allAgents: false, agentIds: [] },
      condition: { watchIds: ["ch-watch"], watchEvents: WATCH_ALERT_EVENTS.filter((e) => e !== "WAITING_OVERFLOW") },
    });
  });

  it("offers a watch that is not on the first page of integrations", async () => {
    const descriptor = (id: string) => ({ resource: `eddi://ai.labs.channel/channelstore/channels/${id}?version=1`, name: id, createdOn: 1, lastModifiedOn: 1 });
    server.use(
      http.get("*/channelstore/channels/descriptors", ({ request }) => {
        const index = Number(new URL(request.url).searchParams.get("index"));
        const pages = [Array.from({ length: 100 }, (_, i) => descriptor(`hook-${i}`)), [descriptor("far-watch")]];
        return HttpResponse.json(pages[index] ?? []);
      }),
      http.get("*/channelstore/channels/:id", ({ params }) =>
        HttpResponse.json({ name: String(params.id), channelType: params.id === "far-watch" ? "watch" : "webhook", platformConfig: {}, targets: [] }),
      ),
    );
    renderWithProviders(<AlertRuleEditor initial={{ ...blankRule("WATCH", ""), name: "Feeds" }} isAdmin onDone={() => {}} />);
    // A hundred and one configs are read first.
    expect(await screen.findByTestId("alert-rule-watch-id-far-watch", {}, { timeout: 5000 })).not.toBeChecked();
  });

  it("links an alert in the inbox to its watch", async () => {
    server.use(
      http.get("*/alerts/events", () =>
        HttpResponse.json({
          total: 1, index: 0, limit: 20,
          events: [{
            id: "e1", ruleId: "r1", ruleName: "Feeds", source: "WATCH", kind: "ALERT", firedAt: "2026-12-29T14:42:43Z", summary: "Feeds: limit reached",
            match: { matched: ["limit"], watchId: "ch-watch", watchEvent: "DAILY_DELIVERY_LIMIT", count: 1 }, deliveries: [], state: "INBOX_ONLY", duplicates: 0,
          }],
        }),
      ),
    );
    renderPage("/manage/alerts?source=WATCH", <AlertsPage />, "/manage/alerts");
    expect(await screen.findByTestId("alert-open-watch-e1")).toHaveAttribute("href", "/manage/channels/ch-watch");
  });

  it("opens a new rule for the watch named in the link", async () => {
    renderPage("/manage/alerts?tab=rules&newWatch=gone-watch", <AlertsPage />, "/manage/alerts");
    expect(await screen.findByTestId("alert-rule-watch-id-gone-watch")).toBeChecked();
    expect(screen.getByTestId("alert-rule-source")).toHaveValue("WATCH");
  });
});
