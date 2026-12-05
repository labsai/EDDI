import { lazy, Suspense } from "react";
import { useEndMemberConversationsStore } from "../../hooks/use-end-member-conversations";

const EndMemberConversationsPromptHost = lazy(() =>
  import("./end-member-conversations-prompt").then((m) => ({ default: m.EndMemberConversationsPromptHost })),
);

/**
 * Where the "end these members' active conversations?" question is shown, once
 * per app (`AppProviders`). The dialog and the groups API it calls are loaded
 * only while a question is pending, so neither weighs on either app's first
 * load (`ui/bundle-budget.json`).
 */
export function EndMemberConversationsPromptSlot() {
  const asking = useEndMemberConversationsStore((s) => s.pending !== null);
  if (!asking) return null;
  return (
    <Suspense fallback={null}>
      <EndMemberConversationsPromptHost />
    </Suspense>
  );
}
