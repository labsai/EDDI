import { lazy, Suspense } from "react";
import { useTranslation } from "react-i18next";
import { useEndMemberConversationsStore } from "../../hooks/use-end-member-conversations";
import { ErrorBoundary } from "../ui/error-boundary";

// Plain `lazy`, not `lazyPage`: its stale-chunk recovery reloads the tab at once,
// and the pending question lives only in memory, so the reload would drop it
// without a word while the group may already be deleted. A failed load shows
// `PromptUnavailable` instead, which says so and offers the reload.
const EndMemberConversationsPromptHost = lazy(() =>
  import("./end-member-conversations-prompt").then((m) => ({ default: m.EndMemberConversationsPromptHost })),
);

/**
 * Where the "end these members' active conversations?" question is shown, once
 * per app (`AppProviders`). The dialog and the groups API it calls are loaded
 * only while a question is pending, so neither weighs on either app's first
 * load (`ui/bundle-budget.json`). The slot sits beside the app, outside its
 * error boundaries, so a chunk that fails to load (a tab open across a
 * deployment) is contained here.
 */
export function EndMemberConversationsPromptSlot() {
  const asking = useEndMemberConversationsStore((s) => s.pending !== null);
  if (!asking) return null;
  return (
    <ErrorBoundary fallback={() => <PromptUnavailable />}>
      <Suspense fallback={null}>
        <EndMemberConversationsPromptHost />
      </Suspense>
    </ErrorBoundary>
  );
}

/** The question could not be shown: nothing more is deleted, and the user is told how to go on. */
function PromptUnavailable() {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      data-testid="end-member-conversations-unavailable"
      className="fixed inset-x-0 bottom-4 z-50 mx-auto w-[min(32rem,calc(100%-2rem))] rounded-lg border border-destructive/30 bg-background p-4 shadow-lg"
    >
      <p className="text-sm text-foreground">
        {t(
          "groups.endConversationsUnavailable",
          "The question about members with active conversations could not be loaded, probably because EDDI was updated. Those members were not deleted. Reload the page and delete them again.",
        )}
      </p>
      <div className="mt-3 flex justify-end gap-2">
        <button
          type="button"
          data-testid="end-member-conversations-dismiss"
          onClick={() => useEndMemberConversationsStore.getState().setPending(null)}
          className="rounded-lg border border-border px-3 py-1.5 text-xs font-medium text-foreground hover:bg-muted"
        >
          {t("common.dismiss", "Dismiss")}
        </button>
        <button
          type="button"
          data-testid="end-member-conversations-reload"
          onClick={() => window.location.reload()}
          className="rounded-lg bg-primary px-3 py-1.5 text-xs font-medium text-primary-foreground hover:bg-primary/90"
        >
          {t("groups.reloadPage", "Reload page")}
        </button>
      </div>
    </div>
  );
}
