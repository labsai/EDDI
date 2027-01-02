import { describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs, renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { UpdatesPage } from "@/pages/updates";

describe("UpdatesPage", () => {
  it("titles the screen and hosts the check", async () => {
    renderWithProviders(<UpdatesPage />);

    const title = screen.getByTestId("updates-page-title");
    expect(title).toHaveTextContent(/^Updates$/);
    // The page owns the heading now that the card has none — so this has to be
    // the h1, or the screen has no top-level heading at all (WCAG 2.4.6).
    expect(title.tagName).toBe("H1");
    expect(await screen.findByTestId("update-check-card")).toBeInTheDocument();
  });

  it("states the check's privacy contract on the page itself", async () => {
    // The page is the whole context an operator has before pressing the button,
    // so that the check runs by default, and that it can be turned off, has to
    // be readable here. With the server's switch off, nothing has run yet.
    server.use(
      http.get("*/administration/update-check", () =>
        HttpResponse.json({ enabled: false, lockedByConfig: false, uiEnabled: false }),
      ),
    );
    renderWithProviders(<UpdatesPage />);

    expect(screen.getByTestId("updates-page-description")).toHaveTextContent(
      /runs by default/,
    );
    expect(await screen.findByTestId("update-check-result")).toHaveTextContent(
      "No check run yet.",
    );
  });

  it("keeps a link to the user survey that does not reveal this deployment", async () => {
    renderWithProviders(<UpdatesPage />);

    const link = await screen.findByTestId("updates-survey-link");
    expect(link).toHaveAttribute("href", "https://eddi.technology/survey/");
    expect(link.getAttribute("rel")?.split(" ")).toContain("noreferrer");
  });

  it("drops the survey link when the server says it is off or white-labelled", async () => {
    let asked = 0;
    server.use(
      http.get("*/administration/user-survey", () => {
        asked++;
        return HttpResponse.json({ enabled: false, show: false });
      }),
    );
    renderWithProviders(<UpdatesPage />);

    await waitFor(() => expect(asked).toBe(1));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("updates-survey-link")).not.toBeInTheDocument();
  });

  it("offers the survey link to administrators only", async () => {
    renderAs(["eddi-editor"], "/manage/updates", [
      ["/manage/updates", <UpdatesPage key="updates" />],
    ]);

    expect(await screen.findByTestId("update-check-card")).toBeInTheDocument();
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("updates-survey-link")).not.toBeInTheDocument();
  });

  it("says the title once — the card no longer repeats it", async () => {
    renderWithProviders(<UpdatesPage />);

    const card = await screen.findByTestId("update-check-card");
    expect(within(card).queryByText("Updates")).not.toBeInTheDocument();
  });
});
