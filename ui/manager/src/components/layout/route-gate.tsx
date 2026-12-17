import type { ReactNode } from "react";
import { useLocation } from "react-router-dom";
import { AppNavigate } from "@eddi/app-kit/components/shared/app-link";
import { useAuth, useMayUse } from "@eddi/app-kit/hooks/use-auth";
import { capabilityForScreen, homePathForRoles, rolesForScreen } from "@eddi/app-kit/lib/roles";
import { NoAccess } from "@/components/shared/no-access";

/**
 * The route guard: renders the "not available for your role" page instead of a
 * screen the signed-in role cannot use. It reads the same permission map as the
 * sidebar and the in-page buttons (`@eddi/app-kit/lib/roles`), keyed by the
 * current path, so a new screen is gated by one line there — not here.
 *
 * `/manage` itself is the default entry point (post-logout redirect, the mode
 * switcher, "back to the dashboard") and is an authoring screen, so a role that
 * cannot open it is sent to its own home (`homePathForRoles`) rather than shown
 * a dead end.
 *
 * With auth off, or a token carrying no EDDI role, the map grants everything
 * and this renders its children untouched.
 */
export function RouteGate({ children }: { children: ReactNode }) {
  const { pathname } = useLocation();
  const { roles } = useAuth();
  const may = useMayUse();
  const needed = rolesForScreen(pathname);
  if (needed && !may(needed)) {
    const home = homePathForRoles(roles);
    if (isManagerRoot(pathname) && home !== "/manage") {
      return <AppNavigate to={home} />;
    }
    return <NoAccess needed={needed} capability={capabilityForScreen(pathname)} />;
  }
  return <>{children}</>;
}

function isManagerRoot(pathname: string): boolean {
  return pathname.toLowerCase().replace(/\/+$/, "") === "/manage";
}
