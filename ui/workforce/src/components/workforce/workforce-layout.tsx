import "@/styles/advisory.css";

import { useEffect, useState, useCallback, useRef } from "react";
import { useTranslation } from "react-i18next";
import { cn } from "@eddi/app-kit/lib/utils";
import { WorkforceSidebar } from "@/components/workforce/workforce-sidebar";
import { WorkforceTopbar } from "@/components/workforce/workforce-topbar";
import { SuspendedOutlet } from "@eddi/app-kit/components/layout/suspended-outlet";
import { WorkforceBottomTabs } from "@/components/workforce/workforce-bottom-tabs";
import { WorkforceShortcuts } from "@/components/workforce/workforce-shortcuts";
import { ShortcutsDialog } from "@/components/workforce/shortcuts-dialog";
import { useVisualViewportHeight } from "@/hooks/use-visual-viewport-height";
import { QuickSwitcher } from "@/components/workforce/quick-switcher";
import { UserEventBridge } from "@eddi/app-kit/components/layout/user-event-bridge";
import { WorkforceNotices } from "@/components/workforce/workforce-notices";

// ─── Constants ───────────────────────────────────────────────────

const MOBILE_MAX = 640;
const TABLET_MAX = 1024;
const STORAGE_KEY = "workforce-sidebar-collapsed";

type Viewport = "mobile" | "tablet" | "desktop";

function getViewport(width: number): Viewport {
  if (width < MOBILE_MAX) return "mobile";
  if (width < TABLET_MAX) return "tablet";
  return "desktop";
}

// ─── Component ───────────────────────────────────────────────────

export function WorkforceLayout() {
  const { t } = useTranslation();
  // Keeps the layout to the visible viewport, so an on-screen keyboard never
  // covers the composer (T1.11): `--wf-viewport-height` below.
  useVisualViewportHeight();

  // Viewport detection
  // Initialised from the real width, as AppLayout does: starting at
  // "desktop" rendered the desktop sidebar for one frame on every phone load.
  const [viewport, setViewport] = useState<Viewport>(() => getViewport(window.innerWidth));

  useEffect(() => {
    const onResize = () => setViewport(getViewport(window.innerWidth));
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);

  // Sidebar collapsed state (desktop)
  const [collapsed, setCollapsed] = useState(() => {
    try {
      return localStorage.getItem(STORAGE_KEY) === "true";
    } catch {
      return false;
    }
  });

  const toggleCollapsed = useCallback(() => {
    setCollapsed((prev) => {
      const next = !prev;
      try {
        localStorage.setItem(STORAGE_KEY, String(next));
      } catch {
        /* no-op */
      }
      return next;
    });
  }, []);

  // Tablet drawer state
  const [drawerOpen, setDrawerOpen] = useState(false);
  const drawerRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLElement | null>(null);

  const openDrawer = useCallback(() => {
    triggerRef.current = document.activeElement as HTMLElement;
    setDrawerOpen(true);
  }, []);
  const closeDrawer = useCallback(() => {
    setDrawerOpen(false);
    requestAnimationFrame(() => {
      triggerRef.current?.focus();
    });
  }, []);

  // Focus trap handler for drawer
  const handleDrawerKeyDown = useCallback((e: React.KeyboardEvent) => {
    if (e.key !== 'Tab') return;
    const focusable = drawerRef.current?.querySelectorAll<HTMLElement>(
      'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])'
    );
    if (!focusable?.length) return;
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (!first || !last) return;
    if (e.shiftKey && document.activeElement === first) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && document.activeElement === last) {
      e.preventDefault();
      first.focus();
    }
  }, []);

  // Close drawer on Escape key
  useEffect(() => {
    if (!drawerOpen) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") closeDrawer();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [drawerOpen, closeDrawer]);

  // Auto-focus first element in drawer
  useEffect(() => {
    if (!drawerOpen) return;
    requestAnimationFrame(() => {
      const first = drawerRef.current?.querySelector<HTMLElement>(
        'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])'
      );
      first?.focus();
    });
  }, [drawerOpen]);

  // ─── Mobile ──────────────────────────────────────────────────
  if (viewport === "mobile") {
    return (
      <div data-testid="workforce-layout" className="Workforce relative flex h-[var(--wf-viewport-height,100dvh)] flex-col overflow-hidden ps-[env(safe-area-inset-left)] pe-[env(safe-area-inset-right)]">
        <WorkforceShortcuts />
        <ShortcutsDialog />
        <QuickSwitcher />
        <UserEventBridge />
        <WorkforceNotices />
        <a
          href="#workforce-main"
          className="sr-only focus:not-sr-only focus:absolute focus:top-2 focus:start-2 focus:z-50 focus:bg-primary focus:text-primary-foreground focus:ps-4 focus:pe-4 focus:py-2 focus:rounded-lg"
        >
          {t("Workforce.skipToContent", "Skip to content")}
        </a>
        <WorkforceTopbar />
        <main
          id="workforce-main"
          className="flex flex-1 flex-col min-h-0 overflow-hidden pb-[calc(5rem+env(safe-area-inset-bottom))]"
          style={{ backgroundColor: "var(--br-bg)" }}
        >
          <SuspendedOutlet />
        </main>
        <WorkforceBottomTabs />
      </div>
    );
  }

  // ─── Tablet ──────────────────────────────────────────────────
  if (viewport === "tablet") {
    return (
      <div data-testid="workforce-layout" className="Workforce relative flex h-[var(--wf-viewport-height,100dvh)] flex-col overflow-hidden ps-[env(safe-area-inset-left)] pe-[env(safe-area-inset-right)]">
        <WorkforceShortcuts />
        <ShortcutsDialog />
        <QuickSwitcher />
        <UserEventBridge />
        <WorkforceNotices />
        <a
          href="#workforce-main"
          className="sr-only focus:not-sr-only focus:absolute focus:top-2 focus:start-2 focus:z-50 focus:bg-primary focus:text-primary-foreground focus:ps-4 focus:pe-4 focus:py-2 focus:rounded-lg"
        >
          {t("Workforce.skipToContent", "Skip to content")}
        </a>
        <WorkforceTopbar onMenuClick={openDrawer} />

        <main
          id="workforce-main"
          className="flex flex-1 flex-col min-h-0 overflow-hidden"
          style={{ backgroundColor: "var(--br-bg)" }}
        >
          <SuspendedOutlet />
        </main>

        {/* Drawer overlay */}
        {drawerOpen && (
          <>
            {/* Backdrop */}
            <div
              className="fixed inset-0 z-40 bg-black/50"
              onClick={closeDrawer}
              aria-hidden="true"
            />

            {/* Sidebar drawer */}
            <div
              ref={drawerRef}
              role="dialog"
              aria-modal="true"
              aria-label={t("Workforce.sidebarDrawer", "Sidebar navigation")}
              onKeyDown={handleDrawerKeyDown}
              className={cn(
                "fixed inset-y-0 start-0 z-50 w-72",
              )}
              style={{
                animation: `${document.documentElement.dir === 'rtl' ? 'br-drawer-in-rtl' : 'br-drawer-in'} 300ms ease-out`,
              }}
            >
              <WorkforceSidebar
                collapsed={false}
                onToggle={closeDrawer}
                onClose={closeDrawer}
                // No focus restore to the menu button: the composer takes it.
                onNewChat={() => setDrawerOpen(false)}
              />
            </div>
          </>
        )}
      </div>
    );
  }

  // ─── Desktop ─────────────────────────────────────────────────
  return (
    <div data-testid="workforce-layout" className="Workforce relative flex h-[var(--wf-viewport-height,100dvh)] overflow-hidden ps-[env(safe-area-inset-left)] pe-[env(safe-area-inset-right)]">
      <WorkforceShortcuts />
      <ShortcutsDialog />
      <QuickSwitcher />
      <UserEventBridge />
      <WorkforceNotices />
      <a
        href="#workforce-main"
        className="sr-only focus:not-sr-only focus:absolute focus:top-2 focus:start-2 focus:z-50 focus:bg-primary focus:text-primary-foreground focus:ps-4 focus:pe-4 focus:py-2 focus:rounded-lg"
      >
        {t("Workforce.skipToContent", "Skip to content")}
      </a>
      <WorkforceSidebar collapsed={collapsed} onToggle={toggleCollapsed} />

      <div className="flex flex-1 flex-col overflow-hidden">
        <WorkforceTopbar />
        <main
          id="workforce-main"
          className="flex flex-1 flex-col min-h-0 overflow-hidden"
          style={{ backgroundColor: "var(--br-bg)" }}
        >
          <SuspendedOutlet />
        </main>
      </div>
    </div>
  );
}
