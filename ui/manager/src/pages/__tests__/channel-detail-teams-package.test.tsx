import { describe, it, expect } from "vitest";
import { screen } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { Toaster } from "sonner";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderPage, userEvent } from "@eddi/app-kit/test/test-utils";
import { ChannelDetailPage } from "@/pages/channel-detail";

const TEAMS = {
  name: "Teams Helpdesk",
  channelType: "teams",
  platformConfig: {
    appId: "11111111-2222-3333-4444-555555555555",
    tenantId: "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
    connection: "teams-bot",
  },
  targets: [{ name: "default", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null }],
  defaultTargetName: "default",
};

function render(id: string) {
  return renderPage(
    `/manage/channels/${id}?version=1`,
    <>
      <Toaster />
      <ChannelDetailPage />
    </>,
    "/manage/channels/:id",
  );
}

describe("ChannelDetailPage — the Teams app package", () => {
  it("is offered only once the saved channel is a Teams integration", async () => {
    const user = userEvent.setup();
    render("ch1");
    const select = await screen.findByTestId("channel-type-select");
    await user.selectOptions(select, "teams");

    expect(screen.getByTestId("teams-app-package-download")).toBeDisabled();
    expect(screen.getByTestId("teams-app-package-save-first")).toBeInTheDocument();
  });

  it("says in the user's words that the download failed, with the status", async () => {
    server.use(
      http.get("*/channelstore/channels/teams1", () => HttpResponse.json(TEAMS)),
      http.get("*/channelstore/teams/teams1/app-package", () => new HttpResponse(null, { status: 403 })),
    );
    const user = userEvent.setup();
    render("teams1");
    const button = await screen.findByTestId("teams-app-package-download");
    expect(button).toBeEnabled();
    expect(screen.queryByTestId("teams-app-package-save-first")).not.toBeInTheDocument();

    await user.click(button);
    expect(await screen.findByText("Could not download the app package (HTTP 403).")).toBeInTheDocument();
  });

  it("downloads the package version the administrator chose, and refuses one Teams would not accept", async () => {
    let requested: URL | null = null;
    server.use(
      http.get("*/channelstore/channels/teams1", () => HttpResponse.json(TEAMS)),
      http.get("*/channelstore/teams/teams1/app-package", ({ request }) => {
        requested = new URL(request.url);
        return new HttpResponse(null, { status: 403 });
      }),
    );
    const user = userEvent.setup();
    render("teams1");
    const input = await screen.findByTestId("teams-package-version");
    expect(input).toHaveValue("1.0.0");

    await user.clear(input);
    await user.type(input, "1.02.0");
    expect(screen.getByTestId("teams-app-package-download")).toBeDisabled();

    await user.clear(input);
    await user.type(input, "1.0.1");
    await user.click(screen.getByTestId("teams-app-package-download"));
    await screen.findByText("Could not download the app package (HTTP 403).");
    expect(requested!.searchParams.get("packageVersion")).toBe("1.0.1");
  });
});
