import { beforeEach, describe, expect, it, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { Sidebar } from "@/components/layout/sidebar";
import { useOnboarding } from "@/hooks/use-onboarding";

describe("Sidebar — Help & Tour menu", () => {
  beforeEach(() => {
    localStorage.clear();
    useOnboarding.setState({
      showWelcome: false,
      activeChapter: null,
      currentStep: 0,
      offeredChapter: null,
      completedChapters: new Set(["dashboard"]),
    });
  });

  it("announces which chapters are done, not just draws a tick", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />);

    await user.click(screen.getByTestId("sidebar-help"));
    const menu = await screen.findByTestId("help-menu-dropdown");

    expect(within(within(menu).getByTestId("help-chapter-dashboard")).getByText("Completed")).toBeInTheDocument();
    expect(within(within(menu).getByTestId("help-chapter-agents")).queryByText("Completed")).toBeNull();
  });

  it("returns focus to the trigger when an outside link closes the menu", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />);
    await user.click(screen.getByTestId("sidebar-help"));
    await user.click(await screen.findByTestId("help-docs"));
    expect(screen.queryByTestId("help-menu-dropdown")).not.toBeInTheDocument();
    expect(screen.getByTestId("sidebar-help")).toHaveFocus();
  });

  it("replays a chapter on the current page straight away", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />, { initialRoute: "/manage" });

    await user.click(screen.getByTestId("sidebar-help"));
    await user.click(await screen.findByTestId("help-chapter-dashboard"));

    expect(useOnboarding.getState().activeChapter).toBe("dashboard");
  });

  it("waits for the destination page before starting a chapter on another route", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />, { initialRoute: "/manage" });

    await user.click(screen.getByTestId("sidebar-help"));
    await user.click(await screen.findByTestId("help-chapter-agents"));

    // No <Routes> in this tree, so the location does change, and the chapter
    // starts once it has — never from a fixed delay.
    await vi.waitFor(() => expect(useOnboarding.getState().activeChapter).toBe("agents"));
  });

  it.each([false, true])("offers the documentation and the API reference in a new tab (collapsed: %s)", async (collapsed) => {
    const user = userEvent.setup();
    renderWithProviders(<Sidebar collapsed={collapsed} onToggle={() => {}} />);

    await user.click(screen.getByTestId("sidebar-help"));
    for (const [id, href] of [["help-docs", "https://docs.labs.ai"], ["help-openapi", "/q/swagger-ui"]] as const) {
      const link = await screen.findByTestId(id);
      expect(link).toHaveAttribute("href", href);
      expect(link).toHaveAttribute("target", "_blank");
      expect(link).toHaveAttribute("rel", "noopener noreferrer");
    }
  });
});
