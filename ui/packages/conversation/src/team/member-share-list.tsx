import { useTranslation } from "react-i18next";
import { Paperclip } from "lucide-react";
import type { GroupConversation } from "@eddi/core/groups";

/**
 * Files members shared with the discussion (`shareWithGroup`): who shared, which
 * pages, and who has it so far — a member receives a file on its next turn. The
 * API sends a storage reference and no file name, so the files are numbered.
 */
export function MemberShareList({
  conversation,
}: {
  conversation: Pick<GroupConversation, "memberShares" | "memberConversationIds" | "memberDisplayNames">;
}) {
  const { t } = useTranslation();
  const shares = conversation.memberShares ?? [];
  if (shares.length === 0) return null;

  // A conversation a member no longer uses is kept under `<agent>:<its id>`.
  const agentOf = new Map(
    Object.entries(conversation.memberConversationIds ?? {}).map(([agent, conv]) => [
      conv,
      agent.endsWith(`:${conv}`) ? agent.slice(0, -conv.length - 1) : agent,
    ]),
  );
  // The engine's own conversations (`__dissent__<agent>`, `__convergence_judge`)
  // sit in the same map and get the file too, but are not members.
  const isMember = (conversationId: string) => !agentOf.get(conversationId)?.startsWith("__");
  const nameOf = (conversationId: string | null | undefined): string => {
    const agent = conversationId ? agentOf.get(conversationId) : undefined;
    return agent ? (conversation.memberDisplayNames?.[agent] ?? agent) : t("groups.filesShared.unknownMember", "a member");
  };

  return (
    <section className="rounded-xl border border-border bg-secondary/20 p-4" data-testid="member-shares">
      <h3 className="mb-2 flex items-center gap-1.5 text-sm font-semibold text-foreground">
        <Paperclip className="h-4 w-4 text-primary" aria-hidden="true" />
        {t("groups.filesShared.title", "Files members shared")}
      </h3>
      <ul className="space-y-1.5">
        {shares.map((share, i) => {
          const receivers = [
            ...new Set((share.deliveredTo ?? []).filter((c) => c !== share.sharedByConversationId && isMember(c)).map(nameOf)),
          ];
          return (
            <li
              key={i}
              className="rounded-lg border border-border bg-background/60 p-2 text-xs"
              title={share.selector?.storageRef ?? undefined}
              data-testid={`member-share-${i}`}
            >
              <p className="flex flex-wrap items-center gap-x-1.5 text-foreground">
                <span className="font-medium">{t("groups.filesShared.file", "File {{n}}", { n: i + 1 })}</span>
                {share.selector?.pages && (
                  <span>{t("groups.filesShared.pages", "pages {{pages}}", { pages: share.selector.pages })}</span>
                )}
                <span className="text-muted-foreground">
                  {t("groups.filesShared.by", "shared by {{name}}", { name: nameOf(share.sharedByConversationId) })}
                </span>
              </p>
              <p className="mt-0.5 text-[10px] text-muted-foreground">
                {receivers.length > 0
                  ? t("groups.filesShared.received", "Received by {{names}}", { names: receivers.join(", ") })
                  : t("groups.filesShared.waiting", "No other member has received it yet")}
              </p>
            </li>
          );
        })}
      </ul>
    </section>
  );
}
