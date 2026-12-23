import { useId, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { ChevronLeft, ChevronRight, MessageSquare } from "lucide-react";
import { Button } from "@eddi/ui";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { ConversationFiles } from "@eddi/app-kit/components/library/conversation-files";
import { MetaLine } from "@eddi/app-kit/components/library/meta-line";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { parseConversationUri } from "@eddi/app-kit/lib/api/conversations";
import { SIDEBAR_CHAT_LIMIT, useMyChatPages } from "@/hooks/use-workforce-sessions";

interface AddDocumentDialogProps {
  /** The team library the person is looking at, offered first. */
  initialTeam: string | null;
  agentNames: ReadonlyMap<string, string>;
  onClose: () => void;
}

/**
 * Adds a document the only way the API allows: a file already uploaded to one of
 * the person's own chats. First the chat, then the file.
 */
export function AddDocumentDialog({ initialTeam, agentNames, onClose }: AddDocumentDialogProps) {
  const { t, i18n } = useTranslation();
  const filterId = useId();
  const chats = useMyChatPages();
  const [filter, setFilter] = useState("");
  const [chosen, setChosen] = useState<string | null>(null);
  const dateFormat = useMemo(() => new Intl.DateTimeFormat(i18n.language, { dateStyle: "medium" }), [i18n.language]);

  const rows = useMemo(
    () =>
      // A chat that moved between two reads can be on both pages.
      [...new Map((chats.data?.pages.flat() ?? []).map((c) => [c.resource, c])).values()].map((c) => {
        const agent = agentNames.get(c.agentId) || c.agentName || null;
        const date = dateFormat.format(new Date(c.lastModifiedOn));
        return { id: parseConversationUri(c.resource), title: c.title?.trim() || agent || date, agent, date };
      }),
    [chats.data, agentNames, dateFormat],
  );
  const needle = filter.trim().toLowerCase();
  const shown = needle ? rows.filter((r) => `${r.title} ${r.agent ?? ""}`.toLowerCase().includes(needle)) : rows;
  const chat = rows.find((r) => r.id === chosen) ?? null;
  // Not `hasNextPage`: at the deepest page the server serves, the list still ends early.
  const pages = chats.data?.pages ?? [];
  const partial = (pages[pages.length - 1]?.length ?? 0) >= SIDEBAR_CHAT_LIMIT;

  return (
    <AccessibleDialog open onClose={onClose} title={t("documentLibrary.add")} maxWidth="max-w-lg" testId="add-document-dialog">
      <div className="space-y-4 p-5">
        <p className="text-sm text-muted-foreground">{t("documentLibrary.addIntro")}</p>
        {chat ? (
          <>
            <Button variant="ghost" size="sm" onClick={() => setChosen(null)}>
              <ChevronLeft className="rtl:rotate-180" aria-hidden="true" />
              {t("documentLibrary.otherChat")}
            </Button>
            <h3 className="truncate text-sm font-medium text-foreground" dir="auto">
              {t("documentLibrary.filesOf", { title: chat.title })}
            </h3>
            <ConversationFiles conversationId={chat.id} agentName={chat.agent} initialTeam={initialTeam} onSaved={onClose} />
          </>
        ) : chats.isLoading ? (
          <Skeleton className="h-40 w-full" />
        ) : chats.isError && !chats.data ? (
          <p className="text-sm text-destructive" role="alert">
            {getErrorMessage(chats.error)}
          </p>
        ) : rows.length === 0 ? (
          <p className="text-sm text-muted-foreground" data-testid="add-document-no-chats">
            {t("documentLibrary.noChats")}
          </p>
        ) : (
          <>
            <div className="space-y-1">
              <label htmlFor={filterId} className="text-sm font-medium text-foreground">
                {t("documentLibrary.chooseChat")}
              </label>
              <Input id={filterId} type="search" value={filter} onChange={(e) => setFilter(e.target.value)} placeholder={t("documentLibrary.filterChats")} />
            </div>
            <ul className="max-h-72 divide-y divide-border overflow-y-auto rounded-lg border border-border">
              {shown.map((row) => (
                <li key={row.id}>
                  <button
                    type="button"
                    onClick={() => setChosen(row.id)}
                    className="flex w-full items-center gap-3 px-3 py-2 text-start hover:bg-muted/50 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                    data-testid="add-document-chat"
                  >
                    <MessageSquare className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <span className="min-w-0 flex-1">
                      <span className="block truncate text-sm text-foreground" dir="auto">
                        {row.title}
                      </span>
                      <span className="block truncate text-xs text-muted-foreground"><MetaLine parts={[row.agent, row.date]} /></span>
                    </span>
                    <ChevronRight className="h-4 w-4 shrink-0 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
                  </button>
                </li>
              ))}
              {shown.length === 0 && <li className="px-3 py-3 text-sm text-muted-foreground">{t("documentLibrary.noChatMatches")}</li>}
            </ul>
            {partial && (
              <div className="space-y-2">
                <p className="text-xs text-muted-foreground" role="note" data-testid="add-document-partial">
                  {t("documentLibrary.chatsPartial", { n: rows.length })}
                </p>
                {chats.isFetchNextPageError && (
                  <p className="text-sm text-destructive" role="alert">
                    {getErrorMessage(chats.error)}
                  </p>
                )}
                {chats.hasNextPage && (
                  <Button
                    variant="outline"
                    size="sm"
                    onClick={() => void chats.fetchNextPage()}
                    disabled={chats.isFetchingNextPage}
                    data-testid="add-document-older"
                  >
                    {t("documentLibrary.olderChats")}
                  </Button>
                )}
              </div>
            )}
          </>
        )}
        <Link to="/workforce" className="text-sm text-primary underline-offset-4 hover:underline">
          {t("documentLibrary.startChat")}
        </Link>
      </div>
    </AccessibleDialog>
  );
}
