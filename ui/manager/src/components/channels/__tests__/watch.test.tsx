import { describe, it, expect, vi } from "vitest";
import { screen, waitFor, fireEvent, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { useState } from "react";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { ChannelDetailPage } from "@/pages/channel-detail";
import { CreateChannelDialog } from "@/components/channels/create-channel-dialog";
import { WatchSettingsFields } from "@/components/channels/watch-settings";
import { WatchStatusPanel } from "@/components/channels/watch-status";
import { WatchItemsPanel } from "@/components/channels/watch-items";
import type { WatchSettings } from "@/lib/watch-channel";

function Editor({ initial, onChange }: { initial: WatchSettings; onChange: (next: WatchSettings) => void }) {
  const [watch, setWatch] = useState(initial);
  return (
    <WatchSettingsFields
      watch={watch}
      onChange={(next) => {
        setWatch(next);
        onChange(next);
      }}
    />
  );
}

const oneSource: WatchSettings = { sources: [{ id: "council", url: "https://council.example.org/rss" }] };

describe("watch settings editor", () => {
  it("writes only what was set and keeps unknown fields", async () => {
    const onChange = vi.fn();
    renderWithProviders(<Editor initial={{ ...oneSource, later: { a: 1 }, delivery: { extra: true } }} onChange={onChange} />);
    const user = userEvent.setup();
    await user.type(screen.getByTestId("watch-source-tags-0"), "primary, local");
    fireEvent.change(screen.getByTestId("watch-max-items"), { target: { value: "5" } });
    await user.type(screen.getByTestId("watch-exclude"), "horoscope{Enter}sports");
    const last = onChange.mock.lastCall![0];
    expect(last.sources[0].tags).toEqual(["primary", "local"]);
    expect(last.delivery).toEqual({ extra: true, maxItems: 5 });
    expect(last.filter).toEqual({ excludeAny: ["horoscope", "sports"] });
    expect(last.later).toEqual({ a: 1 });
    expect(last).not.toHaveProperty("limits");
    expect(screen.getByTestId("watch-source-tags-0")).toHaveValue("primary, local");
  });

  it("shows problems, adds and removes sources", async () => {
    renderWithProviders(<Editor initial={{ sources: [{ id: "a", url: "ftp://x" }] }} onChange={() => {}} />);
    expect(screen.getByTestId("watch-problems")).toHaveTextContent("http or https");
    expect(screen.getByTestId("watch-preview-button")).toBeDisabled();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("watch-add-source"));
    expect(screen.getByTestId("watch-source-id-1")).toHaveValue("source-2");
    await user.click(screen.getByRole("button", { name: "Remove source 1" }));
    expect(screen.getByTestId("watch-source-id-0")).toHaveValue("source-2");
    expect(screen.queryByTestId("watch-source-1")).not.toBeInTheDocument();
  });

  it("previews the draft and links only http(s) items", async () => {
    let sent: unknown;
    server.events.on("request:start", async ({ request }) => {
      if (request.url.includes("/watch/preview")) sent = await request.clone().json();
    });
    renderWithProviders(<Editor initial={oneSource} onChange={() => {}} />);
    await userEvent.setup().click(screen.getByTestId("watch-preview-button"));
    const result = await screen.findByTestId("watch-preview-result");
    expect(sent).toEqual(oneSource);
    expect(within(result).getByRole("link", { name: "Council approves new tram line" })).toHaveAttribute("rel", "noopener noreferrer");
    expect(within(result).queryByRole("link", { name: "Weekly horoscope" })).not.toBeInTheDocument();
    expect(result).toHaveTextContent("Matches an exclude term");
    server.events.removeAllListeners();
  });

  it("shows the server's message when the preview is refused", async () => {
    server.use(http.post("*/channelstore/watch/preview", () => new HttpResponse("Too many previews; wait a minute.", { status: 429 })));
    renderWithProviders(<Editor initial={oneSource} onChange={() => {}} />);
    await userEvent.setup().click(screen.getByTestId("watch-preview-button"));
    expect(await screen.findByTestId("watch-preview-error")).toHaveTextContent("Too many previews");
  });
});

describe("watch status", () => {
  it("shows limits, stopped sources, gaps and TDM reservations", async () => {
    renderWithProviders(<WatchStatusPanel integrationId="ch-watch" canEdit dirty={false} />);
    const panel = await screen.findByTestId("watch-status");
    expect(screen.getByTestId("watch-deliveries")).toHaveTextContent("4 of 100");
    expect(screen.getByRole("progressbar", { name: "Starts today" })).toHaveAttribute("aria-valuenow", "4");
    expect(screen.getByTestId("watch-pending")).toHaveTextContent("2");
    const police = within(panel).getByTestId("watch-status-source-police");
    expect(police).toHaveTextContent("410");
    expect(police).toHaveTextContent("Possible gap");
    expect(police).toHaveTextContent("RESERVED");
    expect(police).toHaveTextContent("Failures in a row: 3");
  });

  it("handles a poll refused as too soon", async () => {
    let polls = 0;
    server.use(
      http.post("*/channelstore/channels/:id/watch/poll", () => {
        polls += 1;
        return new HttpResponse("This watch was polled less than a minute ago.", { status: 429 });
      }),
    );
    const { toast } = await import("sonner");
    const warning = vi.spyOn(toast, "warning");
    renderWithProviders(<WatchStatusPanel integrationId="ch-watch" canEdit dirty />);
    await userEvent.setup().click(await screen.findByTestId("watch-poll-now"));
    await waitFor(() => expect(warning).toHaveBeenCalledWith(expect.stringContaining("less than a minute")));
    expect(polls).toBe(1);
    warning.mockRestore();
  });

  it("disables Poll now without edit access", async () => {
    renderWithProviders(<WatchStatusPanel integrationId="ch-watch" canEdit={false} dirty={false} />);
    expect(await screen.findByTestId("watch-poll-now")).toBeDisabled();
  });
});

describe("watch items", () => {
  const props = { integrationId: "ch-watch", sources: [{ id: "council", label: "City council" }], canEdit: true, groupHref: null };

  it("renders feed text safely, pages by cursor and filters", async () => {
    const queries: string[] = [];
    server.events.on("request:start", ({ request }) => {
      if (request.url.includes("/watch/items")) queries.push(new URL(request.url).search);
    });
    renderWithProviders(<WatchItemsPanel {...props} />);
    expect(await screen.findByRole("link", { name: "tram-line" })).toHaveAttribute("href", "https://council.example.org/tram-line");
    expect(screen.queryByRole("link", { name: "budget" })).not.toBeInTheDocument();
    expect(screen.getByText("Last error: agent not found")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open conversation" })).toHaveAttribute("href", "/manage/conversationview/conv-1");
    const user = userEvent.setup();
    await user.click(screen.getByTestId("watch-items-more"));
    expect(await screen.findByRole("link", { name: "older-item" })).toBeInTheDocument();
    expect(queries[queries.length - 1]).toContain("after=page-2");
    await user.selectOptions(screen.getByTestId("watch-items-state"), "FAILED");
    await user.selectOptions(screen.getByTestId("watch-items-source"), "council");
    await waitFor(() => expect(queries[queries.length - 1]).toBe("?sourceId=council&state=FAILED"));
    server.events.removeAllListeners();
  });

  it("asks before redelivering and words a 409", async () => {
    let url = "";
    server.use(
      http.post("*/channelstore/channels/:id/watch/items/:itemKey/redeliver", ({ request }) => {
        url = request.url;
        return new HttpResponse("The item is being delivered now.", { status: 409 });
      }),
    );
    const { toast } = await import("sonner");
    const warning = vi.spyOn(toast, "warning");
    renderWithProviders(<WatchItemsPanel {...props} />);
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Redeliver tram-line" }));
    expect(url).toBe("");
    await user.click(screen.getByTestId("alert-dialog-confirm"));
    await waitFor(() => expect(warning).toHaveBeenCalledWith(expect.stringContaining("being delivered now")));
    expect(url).toContain("/watch/items/tram-line/redeliver?sourceId=council");
    warning.mockRestore();
  });
});

describe("watch channel page", () => {
  it("keeps an unknown target type and unknown watch fields through a save", async () => {
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.get("*/channelstore/channels/:id", ({ params }) =>
        // `descriptors` matches the same pattern: leave it to the default handler.
        params.id === "descriptors" ? undefined : HttpResponse.json({
          name: "Wire",
          channelType: "watch",
          platformConfig: {},
          watch: { ...oneSource, later: "keep", delivery: { mode: "DIGEST", extra: 1 } },
          targets: [{ name: "desk", type: "FUTURE", targetId: "g1", triggers: [], observeMode: false, observeConfig: null, lane: "x" }],
          defaultTargetName: "desk",
        }),
      ),
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ location: "/channelstore/channels/ch-watch?version=2" });
      }),
    );
    renderPage("/manage/channels/ch-watch?version=1", <ChannelDetailPage />, "/manage/channels/:id");
    expect(await screen.findByTestId("target-type-0")).toHaveValue("FUTURE");
    expect(screen.getByTestId("target-id-0")).toHaveValue("g1");
    expect(screen.getByTestId("watch-status-section")).toBeInTheDocument();
    const user = userEvent.setup();
    await user.type(screen.getByTestId("channel-name-input"), "!");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.watch).toEqual({ ...oneSource, later: "keep", delivery: { mode: "DIGEST", extra: 1 } });
    expect((sent!.targets as Record<string, unknown>[])[0]).toMatchObject({ type: "FUTURE", targetId: "g1", lane: "x" });
    expect(sent!.platformConfig).toEqual({});
  });

  it("refuses to save an invalid source and drops the watch block on a type switch", async () => {
    let puts = 0;
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        puts += 1;
        sent = (await request.json()) as Record<string, unknown>;
        return HttpResponse.json({ location: "/channelstore/channels/ch-watch?version=2" });
      }),
    );
    renderPage("/manage/channels/ch-watch?version=1", <ChannelDetailPage />, "/manage/channels/:id");
    const url = await screen.findByTestId("watch-source-url-0");
    const user = userEvent.setup();
    await user.clear(url);
    await user.click(screen.getByTestId("save-channel-btn"));
    expect(puts).toBe(0);
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    expect(screen.queryByTestId("watch-settings")).not.toBeInTheDocument();
    fireEvent.change(screen.getByTestId("channel-name-input"), { target: { value: "Hooks" } });
    expect(sent).toBeNull();
  });
});

describe("creating a watch", () => {
  it("asks for feeds and posts them in the watch block", async () => {
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/channelstore/channels", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 201, headers: { Location: "/channelstore/channels/w1?version=1" } });
      }),
    );
    renderWithProviders(<CreateChannelDialog open onOpenChange={() => {}} defaultAgentId="agent1" />);
    const user = userEvent.setup();
    await user.type(screen.getByTestId("create-channel-name"), "Wire");
    await user.selectOptions(screen.getByTestId("create-channel-type"), "watch");
    await user.click(screen.getByTestId("create-channel-next"));
    expect(screen.getByTestId("create-channel-next")).toBeDisabled();
    await user.type(screen.getByTestId("watch-source-url-0"), "https://example.org/rss");
    await user.click(screen.getByTestId("create-channel-next"));
    await user.click(screen.getByTestId("create-channel-submit"));
    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.channelType).toBe("watch");
    expect(sent!.platformConfig).toEqual({});
    expect(sent!.watch).toEqual({ sources: [{ id: "source-1", url: "https://example.org/rss" }] });
  });
});

describe("watch answers with omitted null fields", () => {
  it("reads a status without a budget, errors, backoff or gap", async () => {
    server.use(
      http.get("*/channelstore/channels/:id/watch/status", () =>
        HttpResponse.json({
          integrationId: "ch-watch",
          pollSeconds: 900,
          pendingItems: 0,
          today: { day: "2026-12-29", deliveries: 1, maxDeliveries: 100, spentUsd: 0 },
          sources: [{ id: "council", label: "City council", url: "https://council.example.org/rss", failures: 0, stopped: false }],
        }),
      ),
    );
    renderWithProviders(<WatchStatusPanel integrationId="ch-watch" canEdit dirty={false} />);
    const panel = await screen.findByTestId("watch-status");
    expect(screen.getByTestId("watch-spent").textContent).toMatch(/^\$0(\.0+)?$/);
    expect(screen.getByTestId("watch-last-poll")).toHaveTextContent("—");
    expect(panel.textContent).not.toMatch(/undefined|NaN|Invalid Date|Backing off|Possible gap/);
  });

  it("reads rows without optional fields and a last page without a cursor", async () => {
    server.use(
      http.get("*/channelstore/channels/:id/watch/items", () =>
        HttpResponse.json({ items: [{ sourceId: "council", itemKey: "bare", change: "NEW", state: "BASELINE", attempts: 0 }] }),
      ),
    );
    renderWithProviders(<WatchItemsPanel integrationId="ch-watch" sources={[]} canEdit groupHref={null} />);
    const row = await screen.findByTestId("watch-item");
    expect(row).toHaveTextContent("(no title)");
    expect(row.textContent).not.toMatch(/undefined|Last error|Reference|Open conversation|Discussion/);
    expect(screen.queryByTestId("watch-items-more")).not.toBeInTheDocument();
  });
});

describe("watch schedule", () => {
  it("switches between an interval and fixed times, clearing the other", async () => {
    const onChange = vi.fn();
    renderWithProviders(<Editor initial={{ ...oneSource, pollSeconds: 600 }} onChange={onChange} />);
    const user = userEvent.setup();
    expect(screen.getByTestId("watch-poll-minutes")).toHaveValue(10);
    await user.selectOptions(screen.getByTestId("watch-schedule-mode"), "cron");
    let last = onChange.mock.lastCall![0];
    expect(last.cron).toBe("0 8 * * *");
    expect(last.timeZone).toBe("UTC");
    expect(last).not.toHaveProperty("pollSeconds");
    expect(screen.getByTestId("watch-cron-next")).toBeInTheDocument();
    fireEvent.change(screen.getByTestId("watch-cron"), { target: { value: "* * * * *" } });
    expect(screen.getByTestId("watch-problems")).toHaveTextContent("at least 5 minutes apart");
    fireEvent.change(screen.getByTestId("watch-cron"), { target: { value: "" } });
    expect(screen.getByTestId("watch-problems")).toHaveTextContent("5-field cron");
    await user.selectOptions(screen.getByTestId("watch-schedule-mode"), "interval");
    last = onChange.mock.lastCall![0];
    expect(last).not.toHaveProperty("cron");
    expect(last).not.toHaveProperty("timeZone");
    fireEvent.change(screen.getByTestId("watch-poll-minutes"), { target: { value: "30" } });
    expect(onChange.mock.lastCall![0].pollSeconds).toBe(1800);
    fireEvent.change(screen.getByTestId("watch-max-attempts"), { target: { value: "21" } });
    expect(screen.getByTestId("watch-problems")).toHaveTextContent("limits.maxAttempts");
  });
});
