import { describe, it, expect, beforeEach } from "vitest";
import { screen, fireEvent, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { Route, Routes } from "react-router-dom";
import { WorkforceDashboard } from "@/pages/workforce/workforce-dashboard";
import { WorkforceLayout } from "@/components/workforce/workforce-layout";

/**
 * The Workforce shell picks one of three chromes by viewport, and previously had
 * 0% coverage. It decides whether the sidebar is visible at all — the tablet
 * drawer is why "no way back from Insights" was worse than it first looked.
 */

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

/** jsdom reports 1024 by default; set the width the layout reads on mount. */
function setViewport(width: number) {
  Object.defineProperty(window, "innerWidth", {
    configurable: true,
    writable: true,
    value: width,
  });
}

function render(path = "/workforce") {
  return renderPage(path, <WorkforceLayout />, "/workforce");
}

beforeEach(() => {
  server.resetHandlers();
  localStorage.clear();
  server.use(
    http.get("*/groupstore/groups/descriptors", () => HttpResponse.json([])),
  );
  setViewport(1280);
});

describe("WorkforceLayout", () => {
  it("renders the sidebar inline on desktop", async () => {
    setViewport(1280);
    render();

    expect(await screen.findByTestId("workforce-home-link")).toBeInTheDocument();
    // No drawer, so no modal dialog wrapper.
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  it("uses bottom tabs and hides the sidebar on mobile", async () => {
    setViewport(400);
    render();

    await waitFor(() =>
      expect(screen.getByRole("navigation", { name: /bottom navigation/i })).toBeInTheDocument(),
    );
    // The sidebar's New chat is absent; navigation is the tab bar.
    expect(screen.queryByTestId("workforce-new-chat")).toBeNull();
  });

  it("keeps the sidebar behind a drawer on tablet until the menu is opened", async () => {
    setViewport(800);
    render();

    await waitFor(() =>
      expect(screen.getByRole("button", { name: /menu/i })).toBeInTheDocument(),
    );
    // This is the case that stranded users: the sidebar exists but is not on
    // screen, so a page without its own back link leaves no way out.
    expect(screen.queryByTestId("workforce-new-chat")).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: /menu/i }));

    const drawer = await screen.findByRole("dialog");
    expect(drawer).toHaveAttribute("aria-modal", "true");
    expect(await screen.findByTestId("workforce-new-chat")).toBeInTheDocument();
  });

  it("closes the drawer on New chat and leaves focus for the composer", async () => {
    setViewport(800);
    render();
    const menu = await screen.findByRole("button", { name: /menu/i });
    menu.focus();
    fireEvent.click(menu);
    const newChat = await screen.findByTestId("workforce-new-chat");
    // The drawer takes focus once open; only then does closing it prove anything.
    await waitFor(() => expect(menu).not.toHaveFocus());
    fireEvent.click(newChat);
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    await new Promise((resolve) => requestAnimationFrame(() => resolve(null)));
    expect(menu).not.toHaveFocus();
  });

  it("New chat from the drawer lands on Home with the composer focused", async () => {
    setViewport(800);
    renderPage(
      "/workforce/analytics",
      <Routes>
        <Route element={<WorkforceLayout />}>
          <Route index element={<WorkforceDashboard />} />
          <Route path="analytics" element={<p>insights</p>} />
        </Route>
      </Routes>,
      "/workforce/*",
    );
    const menu = await screen.findByRole("button", { name: /menu/i });
    menu.focus();
    fireEvent.click(menu);
    const newChat = await screen.findByTestId("workforce-new-chat");
    await waitFor(() => expect(menu).not.toHaveFocus());
    fireEvent.click(newChat);
    const composer = await screen.findByTestId("home-composer", {}, { timeout: 5000 });
    await waitFor(() => expect(composer.querySelector("textarea")).toHaveFocus(), { timeout: 5000 });
  });

  it("closes the tablet drawer on Escape", async () => {
    setViewport(800);
    render();

    fireEvent.click(await screen.findByRole("button", { name: /menu/i }));
    expect(await screen.findByRole("dialog")).toBeInTheDocument();

    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  });

  it("closes the tablet drawer when the backdrop is clicked", async () => {
    setViewport(800);
    render();

    fireEvent.click(await screen.findByRole("button", { name: /menu/i }));
    await screen.findByRole("dialog");

    // Target the backdrop specifically: `[aria-hidden="true"]` alone also
    // matches every decorative icon in the chrome, so a loose selector clicks
    // the wrong element and the drawer never closes.
    const backdrop = document.querySelector('div.fixed.inset-0[aria-hidden="true"]');
    expect(backdrop).not.toBeNull();
    fireEvent.click(backdrop!);

    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  });

  it("switches chrome when the window is resized across a breakpoint", async () => {
    setViewport(1280);
    render();
    expect(await screen.findByTestId("workforce-home-link")).toBeInTheDocument();

    setViewport(400);
    fireEvent(window, new Event("resize"));

    await waitFor(() =>
      expect(screen.getByRole("navigation", { name: /bottom navigation/i })).toBeInTheDocument(),
    );
  });

  it("offers a skip-to-content link on every viewport", async () => {
    for (const width of [400, 800, 1280]) {
      setViewport(width);
      const { unmount } = render();
      expect(await screen.findByText(/skip to content/i)).toBeInTheDocument();
      unmount();
    }
  });

  it("persists the desktop collapse state across mounts", async () => {
    setViewport(1280);
    const { unmount } = render();

    fireEvent.click(await screen.findByRole("button", { name: /toggle sidebar/i }));
    await waitFor(() =>
      expect(localStorage.getItem("workforce-sidebar-collapsed")).toBe("true"),
    );
    unmount();

    render();
    // Collapsed rail: the link survives, its label does not.
    await waitFor(() =>
      expect(document.querySelector('a[href="/workforce/new"]')).toBeInTheDocument(),
    );
    expect(screen.queryByText("New chat")).toBeNull();
    expect(screen.getByRole("link", { name: "New chat" })).toBeInTheDocument();
  });
});
