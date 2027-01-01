import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, fireEvent } from "@testing-library/react";
import { renderWithProviders, renderPage } from "@eddi/app-kit/test/test-utils";

import { HomeAuthorSection } from "@/components/workforce/home-author-section";
import { WorkforceBottomTabs } from "@/components/workforce/workforce-bottom-tabs";

/**
 * Regressions for reported navigation bugs in the Workforce app.
 *
 * The pre-existing tests here asserted only that *some* link contained
 * "/workforce" and that three tab buttons rendered, which is why a tile that
 * linked to the page it sat on and a tab that matched no route both shipped.
 */

const mockNavigate = vi.fn();
vi.mock("react-router-dom", async () => {
  const actual = await vi.importActual<typeof import("react-router-dom")>(
    "react-router-dom",
  );
  return { ...actual, useNavigate: () => mockNavigate };
});

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

beforeEach(() => {
  mockNavigate.mockClear();
});

describe("Home's author section", () => {
  beforeEach(() => localStorage.removeItem("workforce-home-author-open"));

  it('"Manage agents" links to the Manager\'s agent list, not to the page it sits on', () => {
    // A "Manage" tile once pointed at "/workforce" — the page hosting it — so
    // clicking it navigated to the current route and appeared to do nothing.
    renderWithProviders(<HomeAuthorSection />, { initialRoute: "/workforce" });
    fireEvent.click(screen.getByTestId("home-author-toggle"));
    expect(screen.getByTestId("home-manage-agents")).toHaveAttribute("href", "/manage/agents");
  });

  it("is closed until asked for, mounts nothing while closed and remembers the choice", () => {
    const first = renderWithProviders(<HomeAuthorSection />, { initialRoute: "/workforce" });
    const toggle = screen.getByTestId("home-author-toggle");
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("home-manage-agents")).toBeNull();
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute("aria-expanded", "true");
    first.unmount();

    renderWithProviders(<HomeAuthorSection />, { initialRoute: "/workforce" });
    expect(screen.getByTestId("home-author-toggle")).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByTestId("home-manage-agents")).toBeInTheDocument();
  });
});

describe("WorkforceBottomTabs", () => {
  it("Team targets the board from a board sub-page", () => {
    renderPage(
      "/workforce/board123/history",
      <WorkforceBottomTabs />,
      "/workforce/:boardId/history",
    );
    fireEvent.click(screen.getByText("Team"));
    // Never "/workforce/board123/thread/" — that has no :memberId, matches no
    // route, and fell through to the catch-all redirect to /welcome.
    expect(mockNavigate).toHaveBeenCalledWith("/workforce/board123");
  });

  it("Team carries ?version= through so the board is not pinned to v1", () => {
    renderPage(
      "/workforce/board123/history?version=7",
      <WorkforceBottomTabs />,
      "/workforce/:boardId/history",
    );
    fireEvent.click(screen.getByText("Team"));
    expect(mockNavigate).toHaveBeenCalledWith("/workforce/board123?version=7");
  });

  it("Team is the current page on the board root, where a tap does nothing", () => {
    // Navigating to the location already displayed changes nothing visible and
    // pushes a duplicate history entry.
    renderPage("/workforce/board123", <WorkforceBottomTabs />, "/workforce/:boardId");
    const team = screen.getByText("Team").closest("button");
    expect(team).toHaveAttribute("aria-current", "page");
    fireEvent.click(team!);
    expect(mockNavigate).not.toHaveBeenCalled();
  });

  it("offers no Team tab on Home, where no team is open", () => {
    renderPage("/workforce", <WorkforceBottomTabs />, "/workforce");
    expect(screen.queryByText("Team")).not.toBeInTheDocument();
  });

  it.each(["new", "analytics", "chat"])(
    "treats /workforce/%s as a page, not a board id",
    (subpage) => {
      renderPage(
        `/workforce/${subpage}`,
        <WorkforceBottomTabs />,
        `/workforce/${subpage}`,
      );
      expect(screen.queryByText("Team")).not.toBeInTheDocument();
    },
  );

  it("Home and Insights stay enabled and target real routes", () => {
    renderPage("/workforce", <WorkforceBottomTabs />, "/workforce");

    fireEvent.click(screen.getByText(/insights/i));
    expect(mockNavigate).toHaveBeenCalledWith("/workforce/analytics");

    mockNavigate.mockClear();
    fireEvent.click(screen.getByText(/home/i));
    expect(mockNavigate).toHaveBeenCalledWith("/workforce");
  });
});
