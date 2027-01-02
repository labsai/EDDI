import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs, renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { UserSurveyCard } from "@/components/shared/user-survey-card";

const STATUS_URL = "*/administration/user-survey";

let answers: unknown[];

beforeEach(() => {
  answers = [];
  server.use(
    http.get(STATUS_URL, () => HttpResponse.json({ enabled: true, show: true })),
    http.put(STATUS_URL, async ({ request }) => {
      answers.push(await request.json());
      return HttpResponse.json({ enabled: true, show: false });
    }),
  );
});

describe("UserSurveyCard", () => {
  it("links out without telling the survey page where it was opened from", async () => {
    renderWithProviders(<UserSurveyCard />);

    const link = await screen.findByTestId("user-survey-take");
    // No query string: nothing about this deployment rides along.
    expect(link).toHaveAttribute("href", "https://eddi.technology/survey/");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link.getAttribute("rel")?.split(" ")).toContain("noreferrer");
  });

  it("contacts no other host, shown or answered", async () => {
    const offOrigin: string[] = [];
    const watch = ({ request }: { request: Request }) => {
      if (new URL(request.url).origin !== window.location.origin) offOrigin.push(request.url);
    };
    server.events.on("request:start", watch);
    try {
      renderWithProviders(<UserSurveyCard />);
      await userEvent.click(await screen.findByTestId("user-survey-later"));
      await waitFor(() => expect(answers).toHaveLength(1));
      expect(offOrigin).toEqual([]);
    } finally {
      server.events.removeListener("request:start", watch);
    }
  });

  it.each([
    ["user-survey-take", "TAKEN"],
    ["user-survey-later", "LATER"],
    ["user-survey-never", "NEVER"],
  ])("%s answers %s and removes the card", async (button, answer) => {
    renderWithProviders(<UserSurveyCard />);

    await userEvent.click(await screen.findByTestId(button));

    await waitFor(() => expect(answers).toEqual([{ answer }]));
    expect(screen.queryByTestId("user-survey-card")).not.toBeInTheDocument();
  });

  it("counts a middle click, which opens the survey without a click event", async () => {
    renderWithProviders(<UserSurveyCard />);

    await userEvent.pointer({ keys: "[MouseMiddle]", target: await screen.findByTestId("user-survey-take") });

    await waitFor(() => expect(answers).toEqual([{ answer: "TAKEN" }]));
  });

  it("stays away when the server says no, or cannot say", async () => {
    const asked = vi.fn();
    for (const reply of [HttpResponse.json({ enabled: true, show: false }), new HttpResponse(null, { status: 404 })]) {
      asked.mockClear();
      server.use(
        http.get(STATUS_URL, () => {
          asked();
          return reply;
        }),
      );
      const { unmount } = renderWithProviders(<UserSurveyCard />);
      await waitFor(() => expect(asked).toHaveBeenCalled());
      await new Promise((resolve) => setTimeout(resolve, 50));
      expect(screen.queryByTestId("user-survey-card")).not.toBeInTheDocument();
      unmount();
    }
  });

  it("is not even asked for by anyone but an administrator", async () => {
    const asked = vi.fn();
    server.use(
      http.get(STATUS_URL, () => {
        asked();
        return HttpResponse.json({ enabled: true, show: true });
      }),
    );
    renderAs(["eddi-editor"], "/manage", [["/manage", <UserSurveyCard key="card" />]]);
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(asked).not.toHaveBeenCalled();
    expect(screen.queryByTestId("user-survey-card")).not.toBeInTheDocument();
  });
});
