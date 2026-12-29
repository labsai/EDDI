import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { screen, fireEvent } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { Sidebar } from "@/components/layout/sidebar";

describe("Sidebar — collapsible sections", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("renders section toggle buttons when expanded", () => {
    renderWithProviders(
      <Sidebar collapsed={false} onToggle={() => {}} />,
    );

    // Section headers should be buttons with aria-expanded
    const sectionButtons = screen.getAllByRole("button", { expanded: true });
    // Home, Build, Connect, Monitor, Access & data are open; System starts closed
    // (sidebar-toggle + sidebar-help are also buttons, but not expanded)
    expect(sectionButtons.length).toBeGreaterThanOrEqual(5);
  });

  it("does not render section toggle buttons when sidebar collapsed", () => {
    renderWithProviders(
      <Sidebar collapsed={true} onToggle={() => {}} />,
    );

    // No section labels/buttons are shown in collapsed mode
    const sectionButtons = screen.queryAllByRole("button", { expanded: true });
    // Should be 0 — only the collapse toggle and help button are present
    expect(sectionButtons.length).toBe(0);
  });

  /** The header button of the section `id`. */
  const header = (id: string) => screen.getByTestId(`sidebar-section-${id}-toggle`);
  const render = () => renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />);
  const stored = () => JSON.parse(localStorage.getItem("eddi-sidebar-sections")!);

  it("starts with System collapsed and every other section open", () => {
    render();

    expect(screen.getByTestId("nav-dashboard")).toBeInTheDocument();
    expect(screen.getByText("Building blocks")).toBeInTheDocument();
    expect(screen.getByTestId("nav-secrets")).toBeInTheDocument();
    expect(header("system")).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("nav-logs")).not.toBeInTheDocument();
  });

  it("hides section items when the header is clicked", () => {
    render();

    fireEvent.click(header("access"));

    expect(screen.queryByTestId("nav-secrets")).not.toBeInTheDocument();
    expect(screen.getByTestId("nav-dashboard")).toBeInTheDocument();
  });

  it("remembers that the user expanded System", () => {
    const { unmount } = render();
    fireEvent.click(header("system"));
    expect(stored()).toEqual({ v: 2, collapsed: [] });
    unmount();

    render();
    expect(screen.getByTestId("nav-logs")).toBeInTheDocument();
  });

  it("persists collapsed state in localStorage by section id", () => {
    render();

    fireEvent.click(header("access"));

    expect(stored().v).toBe(2);
    expect(stored().collapsed).toEqual(expect.arrayContaining(["access", "system"]));
  });

  it.each([
    ["the old admin id", ["admin"]],
    ["a position", [3]],
    ["a section label key", ["nav.sectionAdmin"]],
  ])("maps collapse state saved as %s onto Access & data and System", (_name, legacy) => {
    localStorage.setItem("eddi-sidebar-sections", JSON.stringify(legacy));

    render();

    expect(screen.queryByTestId("nav-secrets")).not.toBeInTheDocument();
    expect(header("system")).toHaveAttribute("aria-expanded", "false");
    expect(screen.getByTestId("nav-dashboard")).toBeInTheDocument();
  });

  it("collapses System once for a user whose old state said nothing about it", () => {
    localStorage.setItem("eddi-sidebar-sections", JSON.stringify(["core"]));

    render();

    expect(header("home")).toHaveAttribute("aria-expanded", "false");
    expect(header("system")).toHaveAttribute("aria-expanded", "false");
  });

  it("keeps the current page's entry visible inside a collapsed section", () => {
    renderWithProviders(<Sidebar collapsed={false} onToggle={() => {}} />, {
      initialRoute: "/manage/logs",
    });

    expect(header("system")).toHaveAttribute("aria-expanded", "false");
    expect(screen.getByTestId("nav-logs")).toHaveAttribute("aria-current", "page");
    expect(screen.queryByText("Audit trail")).not.toBeInTheDocument();
    expect(localStorage.getItem("eddi-sidebar-sections")).toBeNull();
  });

  it("shows all items in icon mode even when sections are collapsed", () => {
    renderWithProviders(<Sidebar collapsed={true} onToggle={() => {}} />);

    expect(screen.getByTestId("nav-logs")).toBeInTheDocument();
    expect(screen.getByTestId("nav-secrets")).toBeInTheDocument();
    expect(screen.getByTestId("nav-dashboard")).toBeInTheDocument();
  });

  it("has one User data & privacy entry instead of the separate user pages", () => {
    render();

    expect(screen.getByText("User data & privacy")).toBeInTheDocument();
    expect(screen.queryByText("Memories")).not.toBeInTheDocument();
    expect(screen.queryByText("User Conversations")).not.toBeInTheDocument();
  });

  describe("bringing an opened section into view", () => {
    // jsdom has no scrollIntoView, so it is added for these cases only.
    const scrollIntoView = vi.fn();
    const matchMedia = window.matchMedia;
    beforeEach(() => {
      scrollIntoView.mockClear();
      Element.prototype.scrollIntoView = scrollIntoView;
    });
    afterEach(() => {
      delete (Element.prototype as Partial<Element>).scrollIntoView;
      window.matchMedia = matchMedia;
    });

    it("scrolls the section the click opened, and nothing on load or close", () => {
      render();
      expect(scrollIntoView).not.toHaveBeenCalled();

      fireEvent.click(header("system"));
      expect(scrollIntoView).toHaveBeenCalledTimes(1);
      expect(scrollIntoView).toHaveBeenCalledWith({ block: "nearest", behavior: "smooth" });
      expect(scrollIntoView.mock.contexts[0]).toBe(header("system").parentElement);

      fireEvent.click(header("system"));
      expect(scrollIntoView).toHaveBeenCalledTimes(1);
    });

    it("does not animate for someone who asked for reduced motion", () => {
      window.matchMedia = (query: string) =>
        ({ ...matchMedia(query), matches: query === "(prefers-reduced-motion: reduce)" }) as MediaQueryList;
      render();

      fireEvent.click(header("system"));

      expect(scrollIntoView).toHaveBeenCalledWith({ block: "nearest", behavior: "auto" });
    });
  });
});
