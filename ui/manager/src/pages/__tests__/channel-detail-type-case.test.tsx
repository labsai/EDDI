import { describe, it, expect } from "vitest";
import { screen } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { ChannelDetailPage } from "@/pages/channel-detail";

const DISCORD_UPPER = {
  name: "Discord Helpdesk",
  // The server matches channel types case-insensitively and stores what it was given.
  channelType: "DISCORD",
  platformConfig: { applicationId: "123456789012345678", publicKey: "a".repeat(64), connection: "discord-bot" },
  targets: [{ name: "default", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null }],
  defaultTargetName: "default",
};

describe("ChannelDetailPage — a channel type stored in another case", () => {
  it("shows the Discord setup for a REST-created DISCORD integration", async () => {
    server.use(http.get("*/channelstore/channels/dc1", () => HttpResponse.json(DISCORD_UPPER)));
    renderPage("/manage/channels/dc1?version=1", <ChannelDetailPage />, "/manage/channels/:id");

    expect(await screen.findByTestId("discord-setup-section")).toBeInTheDocument();
  });
});
