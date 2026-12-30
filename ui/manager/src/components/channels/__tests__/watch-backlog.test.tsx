import { describe, it, expect } from "vitest";
import { screen, waitFor, fireEvent } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { handoffProblems } from "@eddi/app-kit/lib/api/team-handoffs";
import { ChannelDetailPage } from "@/pages/channel-detail";
import { WatchItemsPanel } from "@/components/channels/watch-items";
import { HandoffInbox } from "@/components/groups/handoff-inbox";
import { backlogProblems } from "@/lib/watch-channel";

const sources = [{ id: "council", url: "https://council.example.org/rss" }];
const target = (type: string, name: string, targetId: string) => ({ name, type, targetId, triggers: [], observeMode: false, observeConfig: null });

/** Serves a stored watch and records what is saved. */
function storeWatch(watch: object, targets: object[]) {
  const sent: Record<string, unknown>[] = [];
  server.use(
    http.get("*/channelstore/channels/:id", ({ params }) =>
      params.id === "descriptors"
        ? undefined
        : HttpResponse.json({ name: "Wire", channelType: "watch", platformConfig: {}, watch, targets, defaultTargetName: "team" }),
    ),
    http.put("*/channelstore/channels/:id", async ({ request }) => {
      sent.push((await request.json()) as Record<string, unknown>);
      return HttpResponse.json({ location: "/channelstore/channels/ch-watch?version=2" });
    }),
  );
  return sent;
}

const renderDetail = () => renderPage("/manage/channels/ch-watch?version=1", <ChannelDetailPage />, "/manage/channels/:id");

describe("backlog target rules", () => {
  it("refuses a digest, and a template only when every target is a backlog", () => {
    const backlog = [{ type: "BACKLOG" }];
    const codes = (watch: object, targets: { type: string }[]) => backlogProblems({ sources, ...watch }, targets).map((p) => p.code);
    expect(codes({ delivery: { mode: "digest" }, inputTemplate: "x" }, backlog)).toEqual(["backlogDigest", "backlogTemplate"]);
    expect(codes({ inputTemplate: "x" }, [...backlog, { type: "AGENT" }])).toEqual([]);
    expect(codes({ delivery: { mode: "PER_ITEM" } }, backlog)).toEqual([]);
    expect(codes({ delivery: { mode: "DIGEST" }, inputTemplate: "x" }, [{ type: "GROUP" }])).toEqual([]);
  });

  it("lets a team accept a watch source", () => {
    expect(handoffProblems({ targets: [], accept: { from: [{ source: "watch:abc" }] } })).toEqual([]);
    expect(handoffProblems({ targets: [], accept: { from: [{ source: "feed:abc" }] } }).map((p) => p.code)).toEqual(["source"]);
  });
});

describe("watch with a backlog target", () => {
  it("shows the accept entry and the team link", async () => {
    storeWatch({ sources }, [target("BACKLOG", "team", "g1")]);
    renderDetail();
    expect(await screen.findByTestId("watch-accept-entry")).toHaveTextContent('{"source":"watch:ch-watch","mode":"REVIEW"}');
    expect(screen.getByTestId("watch-accept-team-g1")).toHaveAttribute("href", "/manage/groups/g1");
    expect(screen.getByTestId("target-type-0")).toHaveValue("BACKLOG");
    expect(screen.getByTestId("watch-mode")).toHaveValue("PER_ITEM");
    expect(screen.getByTestId("watch-input-template")).toBeDisabled();
  });

  it("says when the team already accepts the watch, and when it does not", async () => {
    storeWatch({ sources }, [target("BACKLOG", "team", "g1"), target("BACKLOG", "other", "g2")]);
    server.use(
      http.get("*/groupstore/groups/g1", () => HttpResponse.json({ name: "A", members: [], handoffConfig: { targets: [], accept: { from: [{ source: "watch:ch-watch" }] } } })),
      http.get("*/groupstore/groups/g2", () => HttpResponse.json({ name: "B", members: [] })),
    );
    renderDetail();
    expect(await screen.findByTestId("watch-accept-state-g1")).toHaveTextContent("Accepted");
    expect(await screen.findByTestId("watch-accept-state-g2")).toHaveTextContent("Not accepted");
    expect(screen.getByTestId("watch-accept-entry")).toBeInTheDocument();
  });

  it("offers the backlog type for watches and keeps the group id from a group target", async () => {
    const sent = storeWatch({ sources, delivery: { mode: "PER_ITEM" } }, [target("GROUP", "team", "g1")]);
    renderDetail();
    const user = userEvent.setup();
    await user.selectOptions(await screen.findByTestId("target-type-0"), "BACKLOG");
    // Not saved yet, so there is nothing for the team to accept.
    expect(screen.queryByTestId("watch-backlog-accept")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect((sent[0]!.targets as object[])[0]).toMatchObject({ type: "BACKLOG", targetId: "g1" });
  });

  it("does not save a digest with a backlog target", async () => {
    const sent = storeWatch({ sources, delivery: { mode: "DIGEST" } }, [target("BACKLOG", "team", "g1")]);
    renderDetail();
    expect(await screen.findByTestId("watch-problems")).toHaveTextContent("one start per item");
    fireEvent.change(screen.getByTestId("channel-name-input"), { target: { value: "Wire 2" } });
    await userEvent.setup().click(screen.getByTestId("save-channel-btn"));
    expect(sent).toHaveLength(0);
    // The preview only reads the feeds, so target rules do not block it.
    expect(screen.getByTestId("watch-preview-button")).toBeEnabled();
  });
});

describe("filed items", () => {
  it("shows the task id as a reference", async () => {
    server.use(
      http.get("*/channelstore/channels/:id/watch/items", () =>
        HttpResponse.json({
          items: [{ sourceId: "council", itemKey: "a", change: "NEW", state: "DELIVERED", title: "A", url: null, taskId: "task-7", attempts: 1 }],
          nextCursor: null,
        }),
      ),
    );
    renderWithProviders(<WatchItemsPanel integrationId="ch-watch" sources={[]} canEdit groupHref={null} />);
    expect(await screen.findByTestId("watch-item-reference")).toHaveTextContent("Reference task-7");
  });

  it("labels an intake item filed by a watch", () => {
    const origin = {
      handoffId: "h1", sourceKind: "WATCH" as const, sourceId: "ch-watch", trigger: "WATCH" as const,
      hop: 0, lineage: [], dedupeKey: "k", filedAt: "2026-12-29T10:00:00Z", intake: "PENDING" as const,
    };
    renderWithProviders(<HandoffInbox groupId="g1" items={[{ handoffId: "h1", subject: "A", description: "", priority: 3, origin }]} />);
    expect(screen.getByTestId("handoff-from-h1")).toHaveTextContent("From source watch ch-watch · new feed item");
  });
});
