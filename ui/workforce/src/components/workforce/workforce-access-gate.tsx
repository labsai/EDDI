import { AppNavigate } from "@eddi/app-kit/components/shared/app-link";
import { useAuth, useCan } from "@eddi/app-kit/hooks/use-auth";
import { homePathForRoles } from "@eddi/app-kit/lib/roles";

/**
 * Keeps out of Workforce a person whose roles cannot use it (`workforce.use`:
 * every Workforce screen reads `/catalog/*`, which admits admin, editor and
 * user). A dedicated `eddi-viewer` or `eddi-approver` who followed a link here
 * met "Couldn't load your workspace", which no retry could fix; they go to the
 * Manager screen their role is for instead, as the welcome chooser sends them.
 * With auth off, or a token that names no EDDI role, everyone is let in and the
 * backend decides (`rolesAreKnown`).
 */
export function WorkforceAccessGate({ children }: { children: React.ReactNode }) {
  const mayUse = useCan("workforce.use");
  const { roles } = useAuth();
  if (!mayUse) return <AppNavigate to={homePathForRoles(roles)} />;
  return <>{children}</>;
}
