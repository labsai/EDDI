import type { ReactNode } from "react";
import { QueryClientProvider, type QueryClient } from "@tanstack/react-query";
import { ThemeProvider } from "@eddi/ui";
import { AppToaster } from "./app-toaster";
import { AuthProvider, type AuthApp } from "../auth/auth-provider";
import { GrantRequiredDialogHost } from "../secrets/grant-required-host";
import { PersonalAccountApprovalHost } from "../agents/personal-account-approval-host";
import { EndMemberConversationsPromptSlot } from "../groups/end-member-conversations-slot";

/**
 * The provider stack both signed-in apps render their routes inside: the
 * Keycloak session, the query cache, the theme, the toaster, the one
 * vault-grant dialog every deploy flow asks through, and the one question a
 * group-and-members delete asks before ending members' active conversations
 * (it must outlive the group page that asked, see
 * `useEndMemberConversationsStore`).
 *
 * The theme key is the same in both apps (`eddi-theme`), so a theme chosen in
 * the Manager is the theme Workforce opens with: moving between the two is a
 * full page navigation on one origin, and localStorage is what carries it over.
 */
export function AppProviders({
  queryClient,
  app,
  children,
}: {
  queryClient: QueryClient;
  /** The app this stack runs in (sign-out lands in it); default the Manager. */
  app?: AuthApp;
  children: ReactNode;
}) {
  return (
    <AuthProvider app={app}>
      <QueryClientProvider client={queryClient}>
        <ThemeProvider defaultTheme="system" storageKey="eddi-theme">
          {children}
          <AppToaster />
          <GrantRequiredDialogHost />
          <PersonalAccountApprovalHost />
          <EndMemberConversationsPromptSlot />
        </ThemeProvider>
      </QueryClientProvider>
    </AuthProvider>
  );
}
