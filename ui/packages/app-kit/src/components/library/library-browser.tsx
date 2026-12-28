import { useCallback, useEffect, useId, useMemo, useRef, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Bot, Download, FileText, Image as ImageIcon, Lock, RefreshCw, RotateCcw, Search, Trash2, Users } from "lucide-react";
import { Badge, Button } from "@eddi/ui";
import { cn } from "../../lib/utils";
import { AlertDialog } from "../ui/alert-dialog";
import { Input } from "../ui/input";
import { Skeleton } from "../ui/skeleton";
import { useDebounce } from "../../hooks/use-debounce";
import { formatBytes, isImageMime } from "../../lib/api/attachments";
import { downloadLibraryDocument, libraryErrorCode, type LibraryDocument, type LibraryQuery } from "../../lib/api/document-library";
import type { SpaceInfo } from "../../lib/api/workspaces";
import { libraryErrorText, readingText, visibilityText } from "../../lib/document-library-text";
import {
  useLibraryDocuments,
  useRemovedDocuments,
  useRemoveLibraryDocument,
  useRestoreLibraryDocument,
} from "../../hooks/use-document-library";
import { LibraryDocumentDialog } from "./library-document-dialog";
import { MetaLine } from "./meta-line";
import { MoveDocumentDialog } from "./move-document-dialog";

export interface LibraryBrowserProps {
  /** The team whose library this is, or null for the person's own documents. */
  team: Pick<SpaceInfo, "id" | "label"> | null;
  /** The person's own teams: where a team document can move to. */
  teams: readonly Pick<SpaceInfo, "id" | "label">[];
  /** An administrator may change any team document and move it to any team. */
  isAdmin: boolean;
  /** Agent id to name, for "only you, through this agent". */
  agentNames?: ReadonlyMap<string, string>;
  /** Shown under "no documents yet": how to add one, where that is possible. */
  emptyAction?: ReactNode;
}

type ScopeFilter = "all" | "self" | "global";

const NO_NAMES: ReadonlyMap<string, string> = new Map();

/**
 * One document library, the person's own or a team's: search, who can see each
 * document, download, remove, restore and (team documents) move. Used by
 * Workforce's Documents page and the Manager's team libraries page. Give it a
 * `key` per library so the search and the open dialogs do not carry over.
 */
export function LibraryBrowser({ team, teams, isAdmin, agentNames = NO_NAMES, emptyAction }: LibraryBrowserProps) {
  const { t, i18n } = useTranslation();
  const searchId = useId();
  const scopeId = useId();
  const searchRef = useRef<HTMLInputElement>(null);
  const [search, setSearch] = useState("");
  const [scope, setScope] = useState<ScopeFilter>("all");
  const [showRemoved, setShowRemoved] = useState(false);
  const [open, setOpen] = useState<LibraryDocument | null>(null);
  const [removing, setRemoving] = useState<LibraryDocument | null>(null);
  const [moving, setMoving] = useState<LibraryDocument | null>(null);
  const [downloading, setDownloading] = useState<ReadonlySet<string>>(new Set());
  /** The document a dialog is open on, read when a request finishes later. */
  const inDialog = useRef<string | null>(null);
  useEffect(() => {
    inDialog.current = (open ?? moving ?? removing)?.ref ?? null;
  }, [open, moving, removing]);

  const teamId = team?.id ?? null;
  const debounced = useDebounce(search, 300);
  const query = useMemo<LibraryQuery>(
    () => ({ team: teamId, query: debounced, scope: teamId || scope === "all" ? null : scope }),
    [teamId, debounced, scope],
  );
  const active = useLibraryDocuments(query, !showRemoved);
  const removed = useRemovedDocuments(query, showRemoved);
  const remove = useRemoveLibraryDocument();
  const restore = useRestoreLibraryDocument();

  const list = showRemoved ? removed : active;
  const documents = useMemo(
    () => (showRemoved ? (removed.data?.items ?? []) : (active.data?.pages ?? []).flatMap((p) => p.items)),
    [showRemoved, removed.data, active.data],
  );
  const total = showRemoved ? documents.length : (active.data?.pages[0]?.total ?? 0);
  const truncated = showRemoved ? removed.data?.truncated === true : active.data?.pages.some((p) => p.truncated) === true;
  const filtered = debounced.trim() !== "" || (!teamId && scope !== "all");
  const dateFormat = useMemo(() => new Intl.DateTimeFormat(i18n.language, { dateStyle: "medium" }), [i18n.language]);

  /** The row the focus was on goes away with the document. */
  const focusSearch = useCallback(() => requestAnimationFrame(() => searchRef.current?.focus()), []);

  const download = async (doc: LibraryDocument) => {
    setDownloading((pending) => new Set(pending).add(doc.ref));
    try {
      await downloadLibraryDocument(doc);
    } catch (err) {
      toast.error(libraryErrorText(t, err, "download", doc.team));
    } finally {
      setDownloading((pending) => {
        const next = new Set(pending);
        next.delete(doc.ref);
        return next;
      });
    }
  };

  const confirmRemove = () => {
    if (!removing) return;
    const doc = removing;
    remove.mutate(doc, {
      onSuccess: () => {
        toast.success(t("documentLibrary.removed", { title: doc.title }));
        focusSearch();
      },
      onError: (err) => toast.error(libraryErrorText(t, err, "change", doc.team)),
      onSettled: () => setRemoving(null),
    });
  };

  const restoreDoc = (doc: LibraryDocument) => {
    restore.mutate(doc, {
      onSuccess: () => {
        toast.success(t("documentLibrary.restored", { title: doc.title }));
        // Another document's dialog, opened meanwhile, keeps itself and the focus.
        if (inDialog.current !== null && inDialog.current !== doc.ref) return;
        setOpen(null);
        focusSearch();
      },
      onError: (err) => toast.error(libraryErrorText(t, err, "change", doc.team)),
    });
  };

  const agentNameOf = (doc: LibraryDocument) => (doc.agentId ? (agentNames.get(doc.agentId) ?? null) : null);

  return (
    <section className="space-y-4" data-testid="library-browser">
      <div className="flex flex-wrap items-end gap-3">
        <div className="relative min-w-[12rem] flex-1">
          <label htmlFor={searchId} className="sr-only">
            {t("documentLibrary.search")}
          </label>
          <Search className="pointer-events-none absolute start-3 top-3 h-4 w-4 text-muted-foreground" aria-hidden="true" />
          <Input
            id={searchId}
            ref={searchRef}
            type="search"
            className="ps-9"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder={t("documentLibrary.search")}
            data-testid="library-search"
          />
        </div>
        {!teamId && (
          <div>
            <label htmlFor={scopeId} className="sr-only">
              {t("documentLibrary.scopeFilter")}
            </label>
            <select
              id={scopeId}
              value={scope}
              onChange={(e) => setScope(e.target.value as ScopeFilter)}
              className="h-10 rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
              data-testid="library-scope"
            >
              <option value="all">{t("documentLibrary.scopeAll")}</option>
              <option value="self">{t("documentLibrary.scopeSelf")}</option>
              <option value="global">{t("documentLibrary.scopeGlobal")}</option>
            </select>
          </div>
        )}
        <div className="flex rounded-lg border border-border p-0.5" role="group" aria-label={t("documentLibrary.view")}>
          {[false, true].map((value) => (
            <button
              key={String(value)}
              type="button"
              aria-pressed={showRemoved === value}
              onClick={() => setShowRemoved(value)}
              className={cn(
                "h-8 rounded-md px-3 text-sm transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                showRemoved === value ? "bg-secondary font-medium text-foreground" : "text-muted-foreground hover:text-foreground",
              )}
              data-testid={value ? "library-view-removed" : "library-view-active"}
            >
              {value ? t("documentLibrary.viewRemoved") : t("documentLibrary.viewActive")}
            </button>
          ))}
        </div>
      </div>

      {showRemoved && <p className="text-sm text-muted-foreground">{t("documentLibrary.removedHint")}</p>}
      {truncated && (
        <p className="rounded-lg border border-warning/40 bg-warning/10 p-3 text-sm text-foreground" role="note" data-testid="library-truncated">
          {t("documentLibrary.truncated")}
        </p>
      )}

      {list.isLoading ? (
        <div className="space-y-2" aria-busy="true" data-testid="library-loading">
          <Skeleton className="h-16 w-full" />
          <Skeleton className="h-16 w-full" />
          <Skeleton className="h-16 w-full" />
        </div>
      ) : list.isError && documents.length === 0 ? (
        <div className="rounded-lg border border-border bg-muted/40 p-4 text-sm" role="alert" data-testid="library-error">
          <p className="text-foreground">{libraryErrorText(t, list.error, "list", teamId)}</p>
          {/* "Not available to you" is an answer, not a failure: asking again gets it again. */}
          {libraryErrorCode(list.error) !== "NOT_FOUND" && (
            <Button variant="outline" size="sm" className="mt-3" onClick={() => void list.refetch()} disabled={list.isFetching} data-testid="library-retry">
              <RefreshCw aria-hidden="true" />
              {t("documentLibrary.retry")}
            </Button>
          )}
        </div>
      ) : documents.length === 0 ? (
        <div className="rounded-xl border-2 border-dashed border-border px-6 py-10 text-center" data-testid="library-empty">
          <FileText className="mx-auto h-10 w-10 text-muted-foreground/50" aria-hidden="true" />
          <p className="mt-3 text-sm text-muted-foreground">
            {filtered
              ? t("documentLibrary.noMatches")
              : showRemoved
                ? t("documentLibrary.emptyRemoved")
                : teamId
                  ? t("documentLibrary.emptyTeam")
                  : t("documentLibrary.emptyMine")}
          </p>
          {!filtered && !showRemoved && emptyAction && <div className="mt-4">{emptyAction}</div>}
        </div>
      ) : (
        <>
          <p className="text-xs text-muted-foreground" role="status">
            {t("documentLibrary.count", { n: total })}
          </p>
          <ul className="divide-y divide-border rounded-xl border border-border bg-card" data-testid="library-list">
            {documents.map((doc) => {
              const reading = doc.processingState === "ready" || doc.processingState === "none" ? null : readingText(t, doc.processingState);
              const date = doc.removedAt ? doc.expiresAt : doc.savedAt;
              return (
                <li key={doc.ref} className="flex items-center gap-3 px-3 py-3" data-testid={`library-row-${doc.ref}`}>
                  <span className="hidden h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-muted text-muted-foreground sm:flex">
                    {isImageMime(doc.mimeType) ? <ImageIcon className="h-4 w-4" aria-hidden="true" /> : <FileText className="h-4 w-4" aria-hidden="true" />}
                  </span>
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
                      <button
                        type="button"
                        onClick={() => setOpen(doc)}
                        className="min-w-0 max-w-full truncate rounded text-start text-sm font-medium text-foreground hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        dir="auto"
                        title={doc.title}
                        data-testid="library-open"
                      >
                        {doc.title}
                      </button>
                      {reading && <Badge variant={doc.processingState === "failed" ? "destructive" : "secondary"}>{reading}</Badge>}
                    </div>
                    <p className="mt-0.5 flex items-center gap-1 text-xs text-foreground/80" data-testid="library-visibility">
                      <VisibilityIcon doc={doc} />
                      <span className="min-w-0 break-words">{visibilityText(t, doc, agentNameOf(doc))}</span>
                    </p>
                    <p className="mt-0.5 text-xs text-muted-foreground">
                      <MetaLine
                        parts={[
                          formatBytes(doc.sizeBytes),
                          doc.contributedBy ? t("documentLibrary.addedByShort", { name: doc.contributedBy }) : null,
                          date
                            ? doc.removedAt
                              ? t("documentLibrary.deletedOn", { date: dateFormat.format(new Date(date)) })
                              : dateFormat.format(new Date(date))
                            : null,
                        ]}
                      />
                    </p>
                  </div>
                  {doc.removedAt ? (
                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => restoreDoc(doc)}
                      disabled={restore.isPending}
                      aria-label={t("documentLibrary.restoreNamed", { title: doc.title })}
                      data-testid="library-restore"
                    >
                      <RotateCcw aria-hidden="true" />
                      {t("documentLibrary.restore")}
                    </Button>
                  ) : (
                    <div className="flex shrink-0 items-center">
                      <Button
                        variant="ghost"
                        size="icon"
                        onClick={() => void download(doc)}
                        disabled={downloading.has(doc.ref)}
                        aria-label={t("documentLibrary.downloadNamed", { title: doc.title })}
                        title={t("documentLibrary.download")}
                        data-testid="library-download"
                      >
                        <Download aria-hidden="true" />
                      </Button>
                      <Button
                        variant="ghost"
                        size="icon"
                        onClick={() => setRemoving(doc)}
                        aria-label={t("documentLibrary.removeNamed", { title: doc.title })}
                        title={t("documentLibrary.remove")}
                        data-testid="library-remove"
                      >
                        <Trash2 aria-hidden="true" />
                      </Button>
                    </div>
                  )}
                </li>
              );
            })}
          </ul>
          {!showRemoved && active.hasNextPage && (
            <Button variant="outline" onClick={() => void active.fetchNextPage()} disabled={active.isFetchingNextPage} data-testid="library-more">
              {t("documentLibrary.loadMore")}
            </Button>
          )}
        </>
      )}

      {open && (
        <LibraryDocumentDialog
          doc={open}
          agentName={agentNameOf(open)}
          isAdmin={isAdmin}
          hasTeams={teams.length > 0}
          busy={downloading.has(open.ref) || restore.isPending}
          onClose={() => setOpen(null)}
          onDownload={() => void download(open)}
          onRemove={() => {
            setRemoving(open);
            setOpen(null);
          }}
          onRestore={() => restoreDoc(open)}
          onMove={() => {
            setMoving(open);
            setOpen(null);
          }}
        />
      )}
      {moving && (
        <MoveDocumentDialog
          doc={moving}
          teams={teams}
          isAdmin={isAdmin}
          onClose={() => {
            setMoving(null);
            // The button that opened it went with the details dialog.
            focusSearch();
          }}
          onMoved={() => {
            setMoving(null);
            focusSearch();
          }}
        />
      )}
      <AlertDialog
        open={removing !== null}
        onOpenChange={(next) => !next && setRemoving(null)}
        title={t("documentLibrary.removeTitle")}
        description={
          removing?.scope === "team"
            ? `${t("documentLibrary.removeTeamText", { title: removing.title })}${isAdmin ? "" : ` ${t("documentLibrary.contributorOnly")}`}`
            : t("documentLibrary.removeMineText", { title: removing?.title ?? "" })
        }
        confirmLabel={t("documentLibrary.remove")}
        onConfirm={confirmRemove}
        isPending={remove.isPending}
      />
    </section>
  );
}

function VisibilityIcon({ doc }: { doc: LibraryDocument }) {
  const Icon = doc.scope === "team" ? Users : doc.scope === "self" ? Bot : Lock;
  return <Icon className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />;
}
