import { useMemo, useRef, useState, type KeyboardEvent } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { ChevronDown, Hand, MessageSquare, Pencil, Pin, PinOff, Trash2, Users } from "lucide-react";
import { Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { cn } from "@eddi/app-kit/lib/utils";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { MAX_CONVERSATION_TITLE_LENGTH } from "@eddi/app-kit/lib/api/conversations";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import {
  groupSessions,
  sessionLabel,
  type SessionGroup,
  type WorkforceSession,
} from "@/lib/workforce-sessions";
import {
  useDeleteChat,
  useDeleteTeamSession,
  usePatchChat,
  useWorkforceSessions,
} from "@/hooks/use-workforce-sessions";
import { useChatStore } from "@eddi/app-kit/hooks/use-chat";
import { ConversationSearch } from "@/components/workforce/conversation-search";
import { useWorkforceApprovals } from "@/hooks/use-workforce-approvals";
import { SidebarSectionHeading } from "@/components/workforce/sidebar-section-heading";
import { useStoredFlag } from "@/hooks/use-stored-flag";

/** Unpinned conversations listed before "Show all", so agents and teams stay in reach. */
const SIDEBAR_SESSION_LIMIT = 8;

/**
 * The sidebar's list of the signed-in person's chats and team sessions
 * (T1.1): pinned on top, then Today, Yesterday, Previous 7 days, Previous 30
 * days and one group per older month. A chat can be renamed inline, pinned and
 * deleted; a team session can be deleted (the backend keeps no title or pin
 * for one — its question is its title).
 */
export function SessionList() {
  const { t, i18n } = useTranslation();
  const { sessions, isLoading, isError, refetch } = useWorkforceSessions();
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [deleting, setDeleting] = useState<WorkforceSession | null>(null);
  const patchChat = usePatchChat();
  const deleteChat = useDeleteChat();
  const deleteTeam = useDeleteTeamSession();
  // The person's own paused chats and team sessions carry a marker (T2.3).
  const { mine: pausedItems } = useWorkforceApprovals();
  const pausedIds = new Set(pausedItems.map((item) => item.conversationId));
  const location = useLocation();
  const navigate = useNavigate();
  // By id, not by href: a handoff link to a team session also names a version.
  const isOpenSession = (s: WorkforceSession) => {
    const target = new URL(s.href, window.location.origin);
    const param = s.kind === "team" ? "conversation" : "conversationId";
    return location.pathname === target.pathname && new URLSearchParams(location.search).get(param) === s.id;
  };
  const [showAll, setShowAll] = useState(false);
  const allGroups = useMemo(() => groupSessions(sessions, Date.now()), [sessions]);
  // Pinned, waiting and open conversations are listed however old they are.
  let recent = 0;
  let hidden = 0;
  const shortGroups = allGroups
    .map((group) => ({
      ...group,
      sessions: group.sessions.filter((s) => {
        const listed = s.pinned || recent++ < SIDEBAR_SESSION_LIMIT || pausedIds.has(s.id) || isOpenSession(s);
        if (!listed) hidden++;
        return listed;
      }),
    }))
    .filter((group) => group.sessions.length > 0);
  const groups = showAll ? allGroups : shortGroups;
  // A long history can be folded away so agents and teams stay close.
  const [open, toggleOpen] = useStoredFlag("workforce-sidebar-open-conversations", true);

  const formatDate = (ms: number) =>
    new Intl.DateTimeFormat(i18n.language, { month: "short", day: "numeric" }).format(new Date(ms));

  const groupTitle = (group: SessionGroup): string => {
    switch (group.bucket) {
      case "pinned":
        return t("Workforce.sessions.pinned", "Pinned");
      case "today":
        return t("Workforce.sessions.today", "Today");
      case "yesterday":
        return t("Workforce.sessions.yesterday", "Yesterday");
      case "previous7":
        return t("Workforce.sessions.previous7", "Previous 7 days");
      case "previous30":
        return t("Workforce.sessions.previous30", "Previous 30 days");
      default:
        return new Intl.DateTimeFormat(i18n.language, { month: "long", year: "numeric" }).format(
          group.month ?? new Date(),
        );
    }
  };

  const rename = (session: WorkforceSession, title: string) => {
    setRenamingId(null);
    const next = title.replace(/\s+/g, " ").trim();
    if (!next || next === session.title) return;
    patchChat.mutate(
      { conversationId: session.id, patch: { title: next } },
      {
        onError: (err) =>
          toast.error(t("Workforce.sessions.renameFailed", "Couldn't rename: {{error}}", { error: getErrorMessage(err) })),
      },
    );
  };

  const togglePin = (session: WorkforceSession) => {
    patchChat.mutate(
      { conversationId: session.id, patch: { pinned: !session.pinned } },
      {
        onError: (err) =>
          toast.error(t("Workforce.sessions.pinFailed", "Couldn't change the pin: {{error}}", { error: getErrorMessage(err) })),
      },
    );
  };

  const confirmDelete = () => {
    const session = deleting;
    setDeleting(null);
    if (!session) return;
    const onError = (err: unknown) =>
      toast.error(t("Workforce.sessions.deleteFailed", "Couldn't delete: {{error}}", { error: getErrorMessage(err) }));
    // The deleted conversation must not stay on screen: leave its page for Home
    // and drop it from the chat store (which would otherwise keep showing it, and
    // send the next message into a conversation that no longer exists).
    const leaveIfOpen = () => {
      const openInChat =
        session.kind === "chat" &&
        location.pathname.startsWith("/workforce/chat") &&
        useChatStore.getState().conversationId === session.id;
      if (!openInChat && !isOpenSession(session)) return;
      navigate("/workforce", { replace: true });
      if (session.kind === "chat" && useChatStore.getState().conversationId === session.id) {
        useChatStore.getState().clearMessages();
      }
    };
    if (session.kind === "chat") deleteChat.mutate({ conversationId: session.id }, { onError, onSuccess: leaveIfOpen });
    else deleteTeam.mutate({ groupId: session.ownerId, conversationId: session.id }, { onError, onSuccess: leaveIfOpen });
  };

  return (
    <section aria-label={t("Workforce.sessions.title", "Your conversations")} data-testid="workforce-sessions">
      <SidebarSectionHeading
        label={t("Workforce.sessions.title", "Your conversations")}
        open={open}
        onToggle={toggleOpen}
        testId="workforce-sessions-toggle"
      />
      {open && (
      <>
      {/* T1.3: while the box holds text, its results replace the list. */}
      <ConversationSearch>
      {isLoading ? (
        <p className="ps-2 pe-2 py-2 text-xs text-muted-foreground" data-testid="workforce-sessions-loading">
          {t("Workforce.sessions.loading", "Loading…")}
        </p>
      ) : isError ? (
        <button
          type="button"
          onClick={refetch}
          className="ps-2 pe-2 py-2 text-start text-xs text-destructive hover:underline"
          data-testid="workforce-sessions-error"
        >
          {t("Workforce.sessions.loadError", "Couldn't load your conversations. Retry")}
        </button>
      ) : groups.length === 0 ? (
        <p className="ps-2 pe-2 py-2 text-xs text-muted-foreground" data-testid="workforce-sessions-empty">
          {t("Workforce.sessions.empty", "No conversations yet. Start one from Home.")}
        </p>
      ) : (
        groups.map((group) => (
          <div key={group.key} data-testid={`session-group-${group.key}`} className="pb-1">
            <p className="ps-2 pe-2 pt-2 pb-0.5 text-[11px] font-medium text-muted-foreground">{groupTitle(group)}</p>
            <ul className="flex flex-col gap-0.5">
              {group.sessions.map((session) => (
                <SessionRow
                  key={`${session.kind}-${session.id}`}
                  session={session}
                  label={sessionLabel(session, formatDate)}
                  active={isOpenSession(session)}
                  paused={pausedIds.has(session.id)}
                  renaming={renamingId === session.id}
                  onStartRename={() => setRenamingId(session.id)}
                  onRename={(title) => rename(session, title)}
                  onCancelRename={() => setRenamingId(null)}
                  onTogglePin={() => togglePin(session)}
                  onDelete={() => setDeleting(session)}
                />
              ))}
            </ul>
          </div>
        ))
      )}
      {hidden > 0 && (
        <Button
          variant="ghost"
          size="sm"
          className="mt-0.5 w-full justify-start text-muted-foreground"
          aria-expanded={showAll}
          data-testid="workforce-sessions-show-all"
          onClick={() => setShowAll((v) => !v)}
        >
          <ChevronDown className={cn("h-4 w-4 transition-transform", showAll && "rotate-180")} aria-hidden="true" />
          {showAll ? t("workforce.showLess", "Show fewer") : t("workforce.showAll", "Show all {{total}}", { total: sessions.length })}
        </Button>
      )}
      </ConversationSearch>
      </>
      )}

      <AlertDialog
        open={deleting !== null}
        onOpenChange={(open) => !open && setDeleting(null)}
        title={t("Workforce.sessions.deleteTitle", "Delete this conversation?")}
        description={t(
          "Workforce.sessions.deleteDescription",
          "“{{title}}” disappears from your list. This cannot be undone here.",
          { title: deleting ? sessionLabel(deleting, formatDate) : "" },
        )}
        confirmLabel={t("Workforce.sessions.delete", "Delete")}
        onConfirm={confirmDelete}
        variant="destructive"
      />
    </section>
  );
}

interface SessionRowProps {
  session: WorkforceSession;
  label: string;
  active: boolean;
  /** Waiting for an approval or a human member's turn. */
  paused?: boolean;
  renaming: boolean;
  onStartRename: () => void;
  onRename: (title: string) => void;
  onCancelRename: () => void;
  onTogglePin: () => void;
  onDelete: () => void;
}

function SessionRow({
  session,
  label,
  active,
  paused = false,
  renaming,
  onStartRename,
  onRename,
  onCancelRename,
  onTogglePin,
  onDelete,
}: SessionRowProps) {
  const { t } = useTranslation();
  // Enter commits and unmounts the field, and the blur that follows must not
  // commit a second time.
  const committed = useRef(false);
  const commit = (value: string) => {
    if (committed.current) return;
    committed.current = true;
    onRename(value);
  };
  const cancel = () => {
    committed.current = true;
    onCancelRename();
  };
  const Icon = session.kind === "team" ? Users : MessageSquare;
  const testId = `session-${session.kind}-${session.id}`;

  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (isImeComposing(e)) return;
    if (e.key === "Enter") {
      e.preventDefault();
      commit(e.currentTarget.value);
    } else if (e.key === "Escape") {
      e.preventDefault();
      cancel();
    }
  };

  if (renaming) {
    return (
      <li className="ps-1 pe-1">
        <input
          autoFocus
          defaultValue={session.title ?? ""}
          maxLength={MAX_CONVERSATION_TITLE_LENGTH}
          onKeyDown={onKeyDown}
          onFocus={() => {
            committed.current = false;
          }}
          onBlur={(e) => commit(e.currentTarget.value)}
          aria-label={t("Workforce.sessions.renameLabel", "Conversation title")}
          className="w-full rounded-md border border-input bg-background ps-2 pe-2 py-1 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          data-testid={`${testId}-rename-input`}
        />
      </li>
    );
  }

  return (
    <li className="group/session relative">
      <Link
        to={session.href}
        className={cn(
          "flex w-full items-center gap-2 rounded-lg ps-2 pe-2 py-1.5 text-sm transition-colors",
          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
          active ? "bg-primary/10 text-primary" : "text-foreground/80 hover:bg-muted",
        )}
        title={label}
        {...(active ? { "aria-current": "page" as const } : {})}
        data-testid={testId}
      >
        <Icon className="h-3.5 w-3.5 shrink-0 text-muted-foreground" aria-hidden />
        <span className="min-w-0 flex-1 truncate" dir="auto" data-testid={`${testId}-label`}>
          {label}
        </span>
        {paused && (
          <span className="flex shrink-0 items-center text-warn-500" data-testid={`${testId}-paused`}>
            <Hand className="h-3.5 w-3.5" aria-hidden />
            <span className="sr-only">{t("Workforce.approvals.pausedMarker", "Waiting for approval")}</span>
          </span>
        )}
      </Link>
      {/* Row actions: visible on hover and on keyboard focus, so a keyboard
          user reaches them by tabbing past the row. */}
      <div
        className={cn(
          "absolute inset-y-0 end-1 flex items-center gap-0.5 rounded-md bg-card/95 ps-1",
          "opacity-0 group-hover/session:opacity-100 focus-within:opacity-100",
        )}
      >
        {session.kind === "chat" && (
          <>
            <RowAction
              label={t("Workforce.sessions.rename", "Rename")}
              onClick={onStartRename}
              testId={`${testId}-rename`}
            >
              <Pencil className="h-3.5 w-3.5" />
            </RowAction>
            <RowAction
              label={session.pinned ? t("Workforce.sessions.unpin", "Unpin") : t("Workforce.sessions.pin", "Pin")}
              onClick={onTogglePin}
              testId={`${testId}-pin`}
              pressed={session.pinned}
            >
              {session.pinned ? <PinOff className="h-3.5 w-3.5" /> : <Pin className="h-3.5 w-3.5" />}
            </RowAction>
          </>
        )}
        <RowAction label={t("Workforce.sessions.delete", "Delete")} onClick={onDelete} testId={`${testId}-delete`}>
          <Trash2 className="h-3.5 w-3.5" />
        </RowAction>
      </div>
    </li>
  );
}

function RowAction({
  label,
  onClick,
  testId,
  pressed,
  children,
}: {
  label: string;
  onClick: () => void;
  testId: string;
  pressed?: boolean;
  children: React.ReactNode;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      aria-label={label}
      title={label}
      {...(pressed !== undefined ? { "aria-pressed": pressed } : {})}
      className="flex h-6 w-6 items-center justify-center rounded text-muted-foreground hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      data-testid={testId}
    >
      {children}
    </button>
  );
}
