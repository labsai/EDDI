import { Suspense } from "react";
import { createBrowserRouter } from "react-router-dom";
import type { QueryClient } from "@tanstack/react-query";
import { ThemeProvider } from "@eddi/ui";
import { AppProviders } from "@eddi/app-kit/components/layout/app-providers";
import { PageLoader } from "@eddi/app-kit/components/layout/page-loader";
import { ErrorBoundary } from "@eddi/app-kit/components/ui/error-boundary";
import { lazyPage } from "@eddi/app-kit/lib/lazy-page";
import { App } from "@/app";

const OwnerReportPage = lazyPage(() => import("@/pages/owner-report"), "OwnerReportPage");

/**
 * The browser router for the app.
 *
 * It is a DATA router (`createBrowserRouter`, rendered with `RouterProvider`)
 * because only that kind supports `useBlocker`, which `useUnsavedChangesGuard`
 * needs to stop in-app navigation from silently discarding edits. `<App />` still
 * declares the real table with `<Routes>`, so every route, lazy page and
 * layout is unchanged — the catch-all route matches everything, renders the
 * providers (shared with Workforce, @eddi/app-kit), and hands the path over to
 * `<App />`.
 *
 * One route sits beside it, OUTSIDE those providers: the Agent Health owner
 * report (`/manage/health-report#<token>`), read by a business owner who has no
 * account. `AppProviders` holds the Keycloak `AuthProvider`, whose
 * `login-required` init would send that reader to a sign-in page they cannot
 * pass, with the page's address as the redirect. So this route gets the theme
 * and nothing that signs in, calls an authenticated endpoint or opens a stream.
 * `/manage/health-report/*` is matched too, so a mangled link lands here and not
 * in the sign-in either. The server sends `Referrer-Policy: no-referrer` with
 * this page (`RestManagerResource`).
 */
export function createAppRouter(queryClient: QueryClient) {
  return createBrowserRouter([
    {
      path: "/manage/health-report/*",
      element: (
        <ThemeProvider defaultTheme="system" storageKey="eddi-theme">
          <ErrorBoundary>
            <Suspense fallback={<PageLoader />}>
              <OwnerReportPage />
            </Suspense>
          </ErrorBoundary>
        </ThemeProvider>
      ),
    },
    {
      path: "*",
      element: (
        <AppProviders queryClient={queryClient}>
          <App />
        </AppProviders>
      ),
    },
  ]);
}
