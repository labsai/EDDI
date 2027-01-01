import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import {
  AlertCircle,
  ChevronDown,
  Building2,
  Clock,
  Eye,
  FolderUp,
  Globe,
  HardDrive,
  ListTree,
  Loader2,
  Play,
  Plus,
  RotateCcw,
  Trash2,
  X,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Badge } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { EmptyState } from "@/components/shared/empty-state";
import {
  useIngestionRuns,
  usePreviewIngestionSource,
  usePurgeIngestionSource,
  useRefreshAfterRun,
  useRetryFailedDocuments,
  useRunIngestionSource,
  useResetSourceCursor,
  useSourceFiles,
  useSourceWork,
} from "@/hooks/use-ingestion-sources";
import { IngestionFilesPanel } from "@/components/editors/ingestion-files-panel";
import { RunHistory, RunProgress, WorkQueueStatus } from "@/components/editors/ingestion-run-history";
import { CronField, ScheduleStatus } from "@/components/editors/ingestion-schedule";
import { SourceContents } from "@/components/editors/ingestion-source-contents";
import { DriveFolderScope } from "@/components/editors/drive-folder-scope";
import { describeCron } from "@/lib/ingestion-schedule";
import { GOOGLE_DRIVE_FORMATS } from "@/lib/api/ingestion-sources";
import type { IngestionReport, IngestionSource, WebSource } from "@/lib/api/ingestion-sources";
import { MediaStatusLine } from "@/components/editors/ingestion-media-status";
import { SourceExtraSettings } from "@/components/editors/ingestion-source-extras";
import { mediaStatus, type KnowledgeBaseMedia } from "@/lib/media-status";

export interface IngestionSourcesPanelProps {
  sources: IngestionSource[];
  onChange: (sources: IngestionSource[]) => void;
  /** Absent until the knowledge base has been saved once. */
  kbId?: string;
  version: number;
  readOnly?: boolean;
  /**
   * Unsaved edits in the editor. Run and preview address the source by id and
   * version, so the server would crawl the saved configuration, not what is on
   * screen.
   */
  hasUnsavedChanges?: boolean;
  /** Only its owner reads this knowledge base, so a source may read the owner's own OneDrive. */
  ownerOnly?: boolean;
  /**
   * The knowledge base's multimodal block and embedding model, from which each
   * file source's media status is worked out.
   */
  knowledgeBase?: KnowledgeBaseMedia;
}

/** What a web and a sitemap source share. */
type CrawlPatch = Partial<
  Pick<WebSource, "sitemapUrls" | "excludePatterns" | "pathPrefix" | "respectRobots" | "includeSubdomains">
>;

/** The server's default `settings.timeBudgetMinutes` (`IngestionSource.Settings`). */
const DEFAULT_TIME_BUDGET_MINUTES = 10;

const DEFAULT_SOURCE: IngestionSource = {
  name: "",
  type: "web",
  enabled: true,
  web: {
    startUrl: "",
    sameSiteOnly: true,
    includeSubdomains: false,
    pathPrefix: "/",
    maxDepth: 3,
    maxPages: 200,
    excludePatterns: [],
    requestDelayMs: 500,
    respectRobots: true,
  },
};

/**
 * The knowledge base's ingestion sources.
 *
 * Editing a source is an edit of the RAG configuration — it saves with the rest
 * of the document. Only running, previewing, purging and reading history talk to
 * the backend directly, and only once the knowledge base has an id.
 */
/** Website and sitemap sources are one kind: both crawl, keyed by URL (`IngestionSource.sameTypeAs`). */
function typeFamily(type: string | undefined): string | undefined {
  return type === "sitemap" ? "web" : type;
}

export function IngestionSourcesPanel({
  sources,
  onChange,
  kbId,
  version,
  readOnly,
  hasUnsavedChanges,
  ownerOnly,
  knowledgeBase,
}: IngestionSourcesPanelProps) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState<string | null>(null);

  const update = (index: number, patch: Partial<IngestionSource>) => {
    onChange(sources.map((source, i) => (i === index ? { ...source, ...patch } : source)));
  };

  const updateWeb = (index: number, patch: Partial<NonNullable<IngestionSource["web"]>>) => {
    onChange(
      sources.map((source, i) =>
        i === index ? { ...source, web: { ...source.web, ...patch } } : source,
      ),
    );
  };

  const updateGoogleDrive = (
    index: number,
    patch: Partial<NonNullable<IngestionSource["googleDrive"]>>,
  ) => {
    onChange(
      sources.map((source, i) =>
        i === index ? { ...source, googleDrive: { ...source.googleDrive, ...patch } } : source,
      ),
    );
  };

  const updateUpload = (index: number, patch: Partial<NonNullable<IngestionSource["upload"]>>) => {
    onChange(
      sources.map((source, i) =>
        i === index ? { ...source, upload: { ...source.upload, ...patch } } : source,
      ),
    );
  };

  const updateSitemap = (index: number, patch: Partial<NonNullable<IngestionSource["sitemap"]>>) => {
    onChange(
      sources.map((source, i) =>
        i === index ? { ...source, sitemap: { ...source.sitemap, ...patch } } : source,
      ),
    );
  };

  const updateMicrosoft365Files = (
    index: number,
    patch: Partial<NonNullable<IngestionSource["microsoft365Files"]>>,
  ) => {
    onChange(
      sources.map((source, i) =>
        i === index ? { ...source, microsoft365Files: { ...source.microsoft365Files, ...patch } } : source,
      ),
    );
  };

  const addSource = () => {
    onChange([...sources, { ...DEFAULT_SOURCE, web: { ...DEFAULT_SOURCE.web } }]);
    setExpanded(String(sources.length));
  };

  const removeSource = (index: number) => {
    onChange(sources.filter((_, i) => i !== index));
  };

  if (sources.length === 0) {
    return (
      <div data-testid="ingestion-sources-empty">
        <EmptyState
          icon={Globe}
          title={t("ragEditor.sources.emptyTitle", "No ingestion sources")}
          description={t(
            "ragEditor.sources.emptyDescription",
            "Add a source to have this knowledge base crawl a site and keep itself up to date.",
          )}
          actionLabel={readOnly ? undefined : t("ragEditor.sources.add", "Add source")}
          onAction={readOnly ? undefined : addSource}
        />
      </div>
    );
  }

  return (
    <div className="space-y-3" data-testid="ingestion-sources-panel">
      {sources.map((source, index) => {
        const key = source.id ?? String(index);
        const isOpen = expanded === key;
        return (
          <SourceCard
            key={key}
            source={source}
            isOpen={isOpen}
            onToggle={() => setExpanded(isOpen ? null : key)}
            onChange={(patch) => update(index, patch)}
            onChangeWeb={(patch) => updateWeb(index, patch)}
            onChangeUpload={(patch) => updateUpload(index, patch)}
            onChangeSitemap={(patch) => updateSitemap(index, patch)}
            onChangeGoogleDrive={(patch) => updateGoogleDrive(index, patch)}
            onChangeMicrosoft365Files={(patch) => updateMicrosoft365Files(index, patch)}
            onRemove={() => removeSource(index)}
            kbId={kbId}
            version={version}
            readOnly={readOnly}
            hasUnsavedChanges={hasUnsavedChanges}
            ownerOnly={ownerOnly}
            knowledgeBase={knowledgeBase}
            testId={`ingestion-source-${index}`}
          />
        );
      })}

      {!readOnly && (
        <Button variant="outline" size="sm" onClick={addSource} data-testid="add-ingestion-source">
          <Plus />
          {t("ragEditor.sources.add", "Add source")}
        </Button>
      )}
    </div>
  );
}

function SourceCard({
  source,
  isOpen,
  onToggle,
  onChange,
  onChangeWeb,
  onChangeUpload,
  onChangeSitemap,
  onChangeGoogleDrive,
  onChangeMicrosoft365Files,
  onRemove,
  kbId,
  version,
  readOnly,
  hasUnsavedChanges,
  ownerOnly,
  knowledgeBase,
  testId,
}: {
  source: IngestionSource;
  isOpen: boolean;
  onToggle: () => void;
  onChange: (patch: Partial<IngestionSource>) => void;
  onChangeWeb: (patch: Partial<NonNullable<IngestionSource["web"]>>) => void;
  onChangeUpload: (patch: Partial<NonNullable<IngestionSource["upload"]>>) => void;
  onChangeSitemap: (patch: Partial<NonNullable<IngestionSource["sitemap"]>>) => void;
  onChangeGoogleDrive: (patch: Partial<NonNullable<IngestionSource["googleDrive"]>>) => void;
  onChangeMicrosoft365Files: (patch: Partial<NonNullable<IngestionSource["microsoft365Files"]>>) => void;
  onRemove: () => void;
  kbId?: string;
  version: number;
  readOnly?: boolean;
  hasUnsavedChanges?: boolean;
  ownerOnly?: boolean;
  knowledgeBase?: KnowledgeBaseMedia;
  testId: string;
}) {
  const { t } = useTranslation();
  const [confirmPurge, setConfirmPurge] = useState(false);
  const [confirmRemove, setConfirmRemove] = useState(false);
  const [confirmResetCursor, setConfirmResetCursor] = useState(false);
  /** The type a saved upload source is about to become, while the operator confirms. */
  const [pendingType, setPendingType] = useState<IngestionSource["type"] | null>(null);
  const [preview, setPreview] = useState<IngestionReport | null>(null);
  // A preview describes the configuration it ran against. Once that changes, it is
  // a claim about something that no longer exists.
  useEffect(() => {
    if (hasUnsavedChanges) {
      setPreview(null);
    }
  }, [hasUnsavedChanges]);

  const isUpload = source.type === "upload";
  const isSitemap = source.type === "sitemap";
  const isDrive = source.type === "googleDrive";
  // An absent type is a website: the server's default.
  const isSharePoint = source.type === "microsoft365Files";
  const isWeb = !isUpload && !isSitemap && !isDrive && !isSharePoint;
  // The scope and politeness fields a web and a sitemap source share, read from and
  // written to whichever block the type uses.
  const crawl = isSitemap ? source.sitemap : source.web;
  const onChangeCrawl = (patch: CrawlPatch) => (isSitemap ? onChangeSitemap(patch) : onChangeWeb(patch));

  // Runtime actions need a saved source: the id is what the endpoints address.
  const isSaved = Boolean(kbId && source.id);

  /**
   * A saved source whose type changes to another kind loses what it learned: on
   * save the backend deletes every vector it produced, and an upload source's
   * files with them (`RagSourceIngestionService.discardRemovedSources`,
   * `IngestionSource.sameTypeAs`). Removing the source already asked first;
   * switching its type did the same damage silently. Website and sitemap are one
   * kind, so that switch keeps the pages and asks nothing.
   */
  const requestType = (next: IngestionSource["type"]) => {
    if (next === currentType) return;
    if (source.id && typeFamily(next) !== typeFamily(currentType)) {
      setPendingType(next);
      return;
    }
    applyType(next);
  };

  /** What a type starts with when a source is switched to it. */
  const applyType = (next: IngestionSource["type"]) => {
    if (next === "sitemap" && !source.sitemap) {
      onChange({
        type: next,
        // A website source's sitemaps carry over: they are exactly what this type reads.
        // So do its scope and request settings — dropping its exclusions would ingest
        // the pages the operator excluded.
        sitemap: {
          sitemapUrls: source.web?.sitemapUrls ?? [],
          pathPrefix: source.web?.pathPrefix ?? "/",
          maxUrls: 2000,
          respectRobots: source.web?.respectRobots ?? true,
          ...(source.web?.excludePatterns ? { excludePatterns: source.web.excludePatterns } : {}),
          ...(source.web?.sameSiteOnly !== undefined ? { sameSiteOnly: source.web.sameSiteOnly } : {}),
          ...(source.web?.includeSubdomains !== undefined
            ? { includeSubdomains: source.web.includeSubdomains }
            : {}),
          ...(source.web?.requestDelayMs !== undefined ? { requestDelayMs: source.web.requestDelayMs } : {}),
          ...(source.web?.timeoutSeconds !== undefined ? { timeoutSeconds: source.web.timeoutSeconds } : {}),
          ...(source.web?.userAgent ? { userAgent: source.web.userAgent } : {}),
        },
      });
      return;
    }
    if (next === "web" && !source.web) {
      // A website needs its block to be saved; it starts as a new source's does, with
      // what a sitemap source shares carried over. The Start URL stays empty for the
      // operator to fill, which the field's own check names.
      const sitemap = source.sitemap;
      onChange({
        type: next,
        web: {
          ...DEFAULT_SOURCE.web,
          ...(sitemap?.sitemapUrls ? { sitemapUrls: sitemap.sitemapUrls } : {}),
          ...(sitemap?.pathPrefix ? { pathPrefix: sitemap.pathPrefix } : {}),
          ...(sitemap?.excludePatterns ? { excludePatterns: sitemap.excludePatterns } : {}),
          ...(sitemap?.sameSiteOnly !== undefined ? { sameSiteOnly: sitemap.sameSiteOnly } : {}),
          ...(sitemap?.includeSubdomains !== undefined ? { includeSubdomains: sitemap.includeSubdomains } : {}),
          ...(sitemap?.requestDelayMs !== undefined ? { requestDelayMs: sitemap.requestDelayMs } : {}),
          ...(sitemap?.timeoutSeconds !== undefined ? { timeoutSeconds: sitemap.timeoutSeconds } : {}),
          ...(sitemap?.userAgent ? { userAgent: sitemap.userAgent } : {}),
          ...(sitemap?.respectRobots !== undefined ? { respectRobots: sitemap.respectRobots } : {}),
          startUrl: "",
        },
      });
      return;
    }
    if (next === "microsoft365Files" && !source.microsoft365Files) {
      onChange({ type: next, microsoft365Files: { driveName: "Documents" } });
      return;
    }
    // A Drive source cannot be saved without its block, so it starts with one —
    // empty fields the server names when they are left that way.
    onChange(
      next === "googleDrive" && !source.googleDrive
        ? { type: next, googleDrive: { connection: "", sharedDriveId: "", includeSubfolders: true } }
        : { type: next },
    );
  };

  const ownDrive = source.microsoft365Files?.drive === "me";
  const library = source.microsoft365Files;
  const libraryScoped =
    Boolean(library?.folders?.length || library?.excludeFolders?.length) || library?.includeSubfolders === false;
  /** A folder scope and `startFromLatest` exclude each other: the server refuses both. */
  const changeLibraryScope = (patch: Partial<NonNullable<IngestionSource["microsoft365Files"]>>) =>
    onChangeMicrosoft365Files({ ...patch, startFromLatest: undefined });

  /** The source types, in the order the type choice shows them and the arrow keys move. */
  const typeOrder: NonNullable<IngestionSource["type"]>[] = [
    "web",
    "upload",
    "sitemap",
    "googleDrive",
    "microsoft365Files",
  ];
  const currentType = isUpload
    ? "upload"
    : isSitemap
      ? "sitemap"
      : isDrive
        ? "googleDrive"
        : isSharePoint
          ? "microsoft365Files"
          : "web";

  // Not `isSaved && isOpen`: a disabled query keeps its cached data, so collapsing
    // a card froze its "Running" badge for ever and a scheduled run never showed one.
    // Polling already stops itself once nothing is RUNNING.
    const runs = useIngestionRuns(kbId, source.id, version, isSaved);
  const runMutation = useRunIngestionSource(kbId, version);
  const previewMutation = usePreviewIngestionSource(kbId, version);
  const purgeMutation = usePurgeIngestionSource(kbId, version);
  const resetCursorMutation = useResetSourceCursor(kbId, version);

  const activeRun = runs.data?.find((run) => run.status === "RUNNING");
  // The work table: what the listing queued and the drain has not finished.
  const work = useSourceWork(kbId, isSaved ? source.id : undefined, version, Boolean(activeRun));
  const retryFailedMutation = useRetryFailedDocuments(kbId, version);
  // "The next run lists the whole library" stops being news once that run starts.
  const clearResetNotice = resetCursorMutation.reset;
  useEffect(() => {
    if (activeRun) clearResetNotice();
  }, [activeRun, clearResetNotice]);
  // The files an upload source holds are what its run will read, so their count is
  // the progress bar's total. The files panel's own query, observed only while a
  // run is in flight: observing it always would refetch the list every time the
  // card is opened.
  const sourceFiles = useSourceFiles(kbId, source.id, version, isSaved && isUpload && Boolean(activeRun));
  const lastRun = runs.data?.[0];
  useRefreshAfterRun(kbId, source.id, version, lastRun ? `${lastRun.runId}:${lastRun.status}` : undefined);
  // The newest finished run that covered the whole source: what it saw is the
  // best estimate of what this one will.
  // A run the provider's rate limit or a budget stopped saw only part of it, like a
  // cancelled one.
  const previousRun = runs.data?.find(
    (run) =>
      run.status === "COMPLETED" &&
      run.stopReason !== "CANCELLED" &&
      run.stopReason !== "THROTTLED" &&
      run.stopReason !== "BUDGET_EXHAUSTED",
  );

  return (
    <div className="rounded-lg border border-border bg-card/50 overflow-hidden" data-testid={testId}>
      <div className="flex items-center gap-2.5 px-4 py-2.5">
        <button
          type="button"
          onClick={onToggle}
          aria-expanded={isOpen}
          className="flex flex-1 items-center gap-2.5 text-start"
          data-testid={`${testId}-toggle`}
        >
          {isUpload ? (
            <FolderUp className="h-4 w-4 shrink-0 text-sky-500" />
          ) : isSitemap ? (
            <ListTree className="h-4 w-4 shrink-0 text-sky-500" />
          ) : isDrive ? (
            <HardDrive className="h-4 w-4 shrink-0 text-sky-500" />
          ) : isSharePoint ? (
            <Building2 className="h-4 w-4 shrink-0 text-sky-500" />
          ) : (
            <Globe className="h-4 w-4 shrink-0 text-sky-500" />
          )}
          <span className="flex-1 truncate text-sm font-medium text-foreground">
            {source.name || t("ragEditor.sources.unnamed", "Unnamed source")}
          </span>
          {source.enabled === false && (
            <Badge variant="secondary">{t("ragEditor.sources.disabled", "Disabled")}</Badge>
          )}
          {source.cron && (
            <Badge variant="outline" className="gap-1" title={source.cron} data-testid={`${testId}-cron-badge`}>
              <Clock className="h-3 w-3" />
              {describeCron(t, source.cron)}
            </Badge>
          )}
          {activeRun && (
            <Badge variant="warning" className="gap-1" data-testid={`${testId}-running`}>
              <Loader2 className="h-3 w-3 animate-spin" />
              {t("ragEditor.sources.running", "Running")}
            </Badge>
          )}
          <ChevronDown
            className={cn(
              "h-3.5 w-3.5 text-muted-foreground transition-transform",
              isOpen && "rotate-180",
            )}
          />
        </button>
        {!readOnly && (
          <Button
            variant="ghost"
            size="icon"
            onClick={() => (isUpload ? setConfirmRemove(true) : onRemove())}
            aria-label={t("ragEditor.sources.remove", "Remove source")}
            data-testid={`${testId}-remove`}
          >
            <X />
          </Button>
        )}
      </div>

      {isOpen && (
        <div className="space-y-4 border-t border-border px-4 py-3">
          <Field
            label={t("ragEditor.sources.type", "Source")}
            hint={
              isUpload
                ? t("ragEditor.sources.typeUploadHint", "Read files you upload here")
                : isSitemap
                  ? t("ragEditor.sources.typeSitemapHint", "Read exactly the pages a site's sitemaps list, following no link")
                  : isDrive
                    ? t("ragEditor.sources.typeGoogleDriveHint", "Read a Google Shared Drive with a service account")
                  : isSharePoint
                    ? t(
                        "ragEditor.sources.typeSharePointHint",
                        "Read a SharePoint document library through Microsoft Graph, then only what changes",
                      )
                    : t("ragEditor.sources.typeWebHint", "Crawl a website")
            }
          >
            <div
              className="flex gap-2"
              role="radiogroup"
              data-testid={`${testId}-type-group`}
              aria-label={t("ragEditor.sources.type", "Source")}
              onKeyDown={(event) => {
                // A radiogroup moves between its options with the arrow keys.
                // Without this the only way to change the type is a pointer.
                if (readOnly) return;
                const forward = event.key === "ArrowRight" || event.key === "ArrowDown";
                if (forward || event.key === "ArrowLeft" || event.key === "ArrowUp") {
                  event.preventDefault();
                  const step = event.key === "ArrowLeft" || event.key === "ArrowUp" ? -1 : 1;
                  const at = typeOrder.indexOf(currentType);
                  requestType(typeOrder[(at + step + typeOrder.length) % typeOrder.length]);
                }
              }}
            >
              <TypeChoice
                label={t("ragEditor.sources.typeWeb", "Website")}
                icon={Globe}
                selected={isWeb}
                disabled={readOnly}
                onSelect={() => requestType("web")}
                testId={`${testId}-type-web`}
              />
              <TypeChoice
                label={t("ragEditor.sources.typeUpload", "Files")}
                icon={FolderUp}
                selected={isUpload}
                disabled={readOnly}
                onSelect={() => requestType("upload")}
                testId={`${testId}-type-upload`}
              />
              <TypeChoice
                label={t("ragEditor.sources.typeSitemap", "Sitemap")}
                icon={ListTree}
                selected={isSitemap}
                disabled={readOnly}
                onSelect={() => requestType("sitemap")}
                testId={`${testId}-type-sitemap`}
              />
              <TypeChoice
                label={t("ragEditor.sources.typeGoogleDrive", "Google Drive")}
                icon={HardDrive}
                selected={isDrive}
                disabled={readOnly}
                onSelect={() => requestType("googleDrive")}
                testId={`${testId}-type-google-drive`}
              />
              <TypeChoice
                label={t("ragEditor.sources.typeSharePoint", "SharePoint")}
                icon={Building2}
                selected={isSharePoint}
                disabled={readOnly}
                onSelect={() => requestType("microsoft365Files")}
                testId={`${testId}-type-sharepoint`}
              />
            </div>
          </Field>

          <div className="grid gap-3 sm:grid-cols-2">
            <Field label={t("ragEditor.sources.name", "Name")}>
              <Input
                value={source.name ?? ""}
                onChange={(e) => onChange({ name: e.target.value })}
                disabled={readOnly}
                placeholder={t("ragEditor.sources.namePlaceholder", "public-docs")}
                data-testid={`${testId}-name`}
              />
            </Field>
            <CronField
              value={source.cron}
              onChange={(cron) => onChange({ cron })}
              disabled={readOnly}
              hint={
                isUpload
                  ? t(
                      "ragEditor.sources.cronHintUpload",
                      "Leave empty — uploaded files are read when you run the source",
                    )
                  : undefined
              }
              testId={testId}
            />
            {isWeb && (
              <>
                <Field label={t("ragEditor.sources.startUrl", "Start URL")}>
                  <Input
                    value={source.web?.startUrl ?? ""}
                    onChange={(e) => onChangeWeb({ startUrl: e.target.value })}
                    disabled={readOnly}
                    placeholder="https://example.com/docs/"
                    data-testid={`${testId}-start-url`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.pathPrefix", "Path prefix")}
                  hint={t("ragEditor.sources.pathPrefixHint", "Only crawl under this path")}
                >
                  <Input
                    value={source.web?.pathPrefix ?? "/"}
                    onChange={(e) => onChangeWeb({ pathPrefix: e.target.value })}
                    disabled={readOnly}
                    data-testid={`${testId}-path-prefix`}
                  />
                </Field>
                <Field label={t("ragEditor.sources.maxDepth", "Max depth")}>
                  <Input
                    type="number"
                    min={1}
                    max={20}
                    value={source.web?.maxDepth ?? 3}
                    onChange={(e) => onChangeWeb({ maxDepth: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-max-depth`}
                  />
                </Field>
                <Field label={t("ragEditor.sources.maxPages", "Max pages")}>
                  <Input
                    type="number"
                    min={1}
                    max={50000}
                    value={source.web?.maxPages ?? 200}
                    onChange={(e) => onChangeWeb({ maxPages: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-max-pages`}
                  />
                </Field>
              </>
            )}
            {isSitemap && (
              <>
                <Field
                  label={t("ragEditor.sources.pathPrefix", "Path prefix")}
                  hint={t("ragEditor.sources.pathPrefixSitemapHint", "Only read listed pages under this path")}
                >
                  <Input
                    value={source.sitemap?.pathPrefix ?? "/"}
                    onChange={(e) => onChangeSitemap({ pathPrefix: e.target.value })}
                    disabled={readOnly}
                    data-testid={`${testId}-sitemap-path-prefix`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxUrls", "Max pages")}
                  hint={t("ragEditor.sources.maxUrlsHint", "Pages one run reads, at most 5000")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={5000}
                    value={source.sitemap?.maxUrls ?? 2000}
                    onChange={(e) => onChangeSitemap({ maxUrls: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-max-urls`}
                  />
                </Field>
              </>
            )}
            {isSharePoint && (
              <>
                <Field
                  label={t("ragEditor.sources.sharePointConnection", "Connection")}
                  hint={
                    ownDrive
                      ? t(
                          "ragEditor.sources.ownDriveConnectionHint",
                          "A per-user connection with Files.Read that you have linked your account to",
                        )
                      : t(
                          "ragEditor.sources.sharePointConnectionHint",
                          "A SERVICE connection to Entra (client credentials) whose app has Sites.Selected or Lists.SelectedOperations.Selected",
                        )
                  }
                >
                  <Input
                    value={source.microsoft365Files?.connection ?? ""}
                    onChange={(e) => onChangeMicrosoft365Files({ connection: e.target.value })}
                    disabled={readOnly}
                    placeholder="graph-app"
                    data-testid={`${testId}-sharepoint-connection`}
                  />
                </Field>
                {!ownDrive && (
                <>
                <Field
                  label={t("ragEditor.sources.sharePointSite", "Site")}
                  hint={t(
                    "ragEditor.sources.sharePointSiteHint",
                    "host:/sites/Name, or leave empty and give the library's drive id",
                  )}
                >
                  <Input
                    value={source.microsoft365Files?.site ?? ""}
                    onChange={(e) =>
                      onChangeMicrosoft365Files({ site: e.target.value || undefined, driveId: undefined })
                    }
                    disabled={readOnly}
                    placeholder="contoso.sharepoint.com:/sites/HR"
                    data-testid={`${testId}-sharepoint-site`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.sharePointLibrary", "Library")}
                  hint={t("ragEditor.sources.sharePointLibraryHint", "The document library's name on the site")}
                >
                  <Input
                    value={source.microsoft365Files?.driveName ?? ""}
                    onChange={(e) => onChangeMicrosoft365Files({ driveName: e.target.value.trim() ? e.target.value : undefined })}
                    disabled={readOnly || Boolean(source.microsoft365Files?.driveId)}
                    placeholder="Documents"
                    data-testid={`${testId}-sharepoint-library`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.sharePointDriveId", "Drive id")}
                  hint={t(
                    "ragEditor.sources.sharePointDriveIdHint",
                    "Instead of site and library, when the grant is on the library only",
                  )}
                >
                  <Input
                    value={source.microsoft365Files?.driveId ?? ""}
                    onChange={(e) =>
                      // Site and drive id are exclusive: the server refuses both.
                      onChangeMicrosoft365Files(
                        e.target.value
                          ? { driveId: e.target.value, site: undefined, driveName: undefined }
                          : { driveId: undefined },
                      )
                    }
                    disabled={readOnly}
                    placeholder="b!…"
                    data-testid={`${testId}-sharepoint-drive-id`}
                  />
                </Field>
                </>
                )}
                <Field
                  label={t("ragEditor.sources.maxFiles", "Max files")}
                  hint={t("ragEditor.sources.sharePointMaxFilesHint", "Files one run downloads; unchanged files do not count")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={100000}
                    value={source.microsoft365Files?.maxFiles ?? 2000}
                    onChange={(e) => onChangeMicrosoft365Files({ maxFiles: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-sharepoint-max-files`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxFileMb", "Max file size (MB)")}
                  hint={t("ragEditor.sources.maxFileMbHint", "Per file")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={50}
                    value={megabytesOf(source.microsoft365Files?.maxFileBytes) ?? 25}
                    onChange={(e) => onChangeMicrosoft365Files({ maxFileBytes: bytesFromMegabytes(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-sharepoint-max-file-mb`}
                  />
                </Field>
              </>
            )}
            <Field
              label={t("ragEditor.sources.maxCostPerMonth", "Monthly cost ceiling (USD)")}
              hint={t(
                "ragEditor.sources.maxCostPerMonthHint",
                "A run stops before the embedding that would cross it; empty means no ceiling for this source. The ceiling applies only when the embedding model has a price (costPerMillionTokens or the price catalog)",
              )}
            >
              <Input
                type="number"
                min={0}
                step="0.01"
                value={source.settings?.maxCostPerMonthUsd ?? ""}
                onChange={(e) =>
                  onChange({ settings: { ...source.settings, maxCostPerMonthUsd: numberOrUndefined(e.target.value) } })
                }
                disabled={readOnly}
                placeholder={t("ragEditor.sources.noCeiling", "No ceiling")}
                data-testid={`${testId}-max-cost-per-month`}
              />
            </Field>
            {isUpload && (
              <>
                <Field
                  label={t("ragEditor.sources.maxFiles", "Max files")}
                  hint={t("ragEditor.sources.maxFilesHint", "How many files this source may hold")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={10000}
                    value={source.upload?.maxFiles ?? 500}
                    onChange={(e) => onChangeUpload({ maxFiles: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-max-files`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxFileMb", "Max file size (MB)")}
                  hint={t("ragEditor.sources.maxFileMbHint", "Per file")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={50}
                    value={megabytesOf(source.upload?.maxFileBytes) ?? 25}
                    onChange={(e) =>
                      onChangeUpload({ maxFileBytes: bytesFromMegabytes(e.target.value) })
                    }
                    disabled={readOnly}
                    data-testid={`${testId}-max-file-mb`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxTotalMb", "Max total size (MB)")}
                  hint={t("ragEditor.sources.maxTotalMbHint", "Across all of this source's files")}
                >
                  {/* Editable because the server's refusal tells the operator to
                      raise it: a limit named in an error and settable nowhere is
                      worse than no message at all. */}
                  <Input
                    type="number"
                    min={1}
                    max={20480}
                    value={megabytesOf(source.upload?.maxTotalBytes) ?? 500}
                    onChange={(e) =>
                      onChangeUpload({ maxTotalBytes: bytesFromMegabytes(e.target.value) })
                    }
                    disabled={readOnly}
                    data-testid={`${testId}-max-total-mb`}
                  />
                </Field>
              </>
            )}
            {isDrive && (
              <>
                <Field
                  label={t("ragEditor.sources.driveConnection", "Connection")}
                  hint={t(
                    "ragEditor.sources.driveConnectionHint",
                    "A SERVICE-bound connection holding the service account's key (OAUTH2_JWT_BEARER)",
                  )}
                >
                  <Input
                    value={source.googleDrive?.connection ?? ""}
                    onChange={(e) => onChangeGoogleDrive({ connection: e.target.value })}
                    disabled={readOnly}
                    placeholder="google-drive-sa"
                    data-testid={`${testId}-drive-connection`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.driveId", "Shared Drive ID")}
                  hint={t(
                    "ragEditor.sources.driveIdHint",
                    "From the drive's URL: drive.google.com/drive/folders/<id>",
                  )}
                >
                  <Input
                    value={source.googleDrive?.sharedDriveId ?? ""}
                    onChange={(e) => onChangeGoogleDrive({ sharedDriveId: e.target.value.trim() })}
                    disabled={readOnly}
                    placeholder="0AB…"
                    data-testid={`${testId}-drive-id`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxFiles", "Max files")}
                  hint={t("ragEditor.sources.driveMaxFilesHint", "Files one run reads at most")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={50000}
                    value={source.googleDrive?.maxFiles ?? 2000}
                    onChange={(e) => onChangeGoogleDrive({ maxFiles: numberOrUndefined(e.target.value) })}
                    disabled={readOnly}
                    data-testid={`${testId}-drive-max-files`}
                  />
                </Field>
                <Field
                  label={t("ragEditor.sources.maxFileMb", "Max file size (MB)")}
                  hint={t("ragEditor.sources.maxFileMbHint", "Per file")}
                >
                  <Input
                    type="number"
                    min={1}
                    max={50}
                    value={megabytesOf(source.googleDrive?.maxFileBytes) ?? 25}
                    onChange={(e) =>
                      onChangeGoogleDrive({ maxFileBytes: bytesFromMegabytes(e.target.value) })
                    }
                    disabled={readOnly}
                    data-testid={`${testId}-drive-max-file-mb`}
                  />
                </Field>
              </>
            )}
          </div>

          <div className="flex flex-wrap gap-4">
            <Toggle
              label={t("ragEditor.sources.enabled", "Enabled")}
              checked={source.enabled !== false}
              onChange={(checked) => onChange({ enabled: checked })}
              disabled={readOnly}
              testId={`${testId}-enabled`}
            />
            {isDrive && (
              <Toggle
                label={t("ragEditor.sources.driveIncludeSubfolders", "Include subfolders")}
                checked={source.googleDrive?.includeSubfolders !== false}
                onChange={(checked) => onChangeGoogleDrive({ includeSubfolders: checked })}
                disabled={readOnly}
                testId={`${testId}-drive-include-subfolders`}
              />
            )}
            {isSharePoint && (ownerOnly || ownDrive) && (
              <Toggle
                label={t("ragEditor.sources.ownDrive", "My OneDrive")}
                hint={t(
                  "ragEditor.sources.ownDriveHint",
                  "Read your own OneDrive instead of a SharePoint library",
                )}
                checked={ownDrive}
                onChange={(checked) =>
                  // The server refuses a library's fields next to the own drive.
                  onChangeMicrosoft365Files(
                    checked
                      ? { drive: "me", site: undefined, driveName: undefined, driveId: undefined }
                      : { drive: undefined, driveName: "Documents" },
                  )
                }
                disabled={readOnly}
                testId={`${testId}-own-drive`}
              />
            )}
            {isSharePoint && (
              <Toggle
                label={t("ragEditor.sources.driveIncludeSubfolders", "Include subfolders")}
                checked={source.microsoft365Files?.includeSubfolders !== false}
                onChange={(checked) => changeLibraryScope({ includeSubfolders: checked ? undefined : false })}
                disabled={readOnly}
                testId={`${testId}-sharepoint-include-subfolders`}
              />
            )}
            {isSharePoint && (
              <Toggle
                label={t("ragEditor.sources.startFromLatest", "Start from now")}
                hint={t(
                  "ragEditor.sources.startFromLatestHint",
                  "The first run ingests nothing already in the library, only what changes afterwards",
                )}
                checked={source.microsoft365Files?.startFromLatest === true}
                onChange={(checked) => onChangeMicrosoft365Files({ startFromLatest: checked })}
                disabled={readOnly || libraryScoped}
                testId={`${testId}-start-from-latest`}
              />
            )}
            {(isWeb || isSitemap) && (
              <>
                <Toggle
                  label={t("ragEditor.sources.respectRobots", "Respect robots.txt")}
                  hint={t(
                    "ragEditor.sources.respectRobotsHint",
                    "Turn off only for a site you own",
                  )}
                  checked={crawl?.respectRobots !== false}
                  onChange={(checked) => onChangeCrawl({ respectRobots: checked })}
                  disabled={readOnly}
                  testId={`${testId}-respect-robots`}
                />
                <Toggle
                  label={t("ragEditor.sources.includeSubdomains", "Include subdomains")}
                  checked={crawl?.includeSubdomains === true}
                  onChange={(checked) => onChangeCrawl({ includeSubdomains: checked })}
                  disabled={readOnly}
                  testId={`${testId}-include-subdomains`}
                />
              </>
            )}
          </div>

          {isSharePoint && (
            <DriveFolderScope
              drive={source.microsoft365Files}
              onChange={({ folders, excludeFolders }) =>
                changeLibraryScope({
                  ...(folders ? { folders } : {}),
                  ...(excludeFolders ? { excludeFolders } : {}),
                })
              }
              browsable={false}
              version={version}
              readOnly={readOnly}
              testId={testId}
            />
          )}

          {isDrive && (
            <>
              <DriveFolderScope
                drive={source.googleDrive}
                onChange={onChangeGoogleDrive}
                kbId={kbId}
                sourceId={source.id}
                version={version}
                readOnly={readOnly}
                hasUnsavedChanges={hasUnsavedChanges}
                testId={testId}
              />
              <Field
                label={t("ragEditor.sources.driveFormats", "Formats")}
                hint={t("ragEditor.sources.driveFormatsHint", "Comma separated. Empty reads all of: {{formats}}", {
                  formats: GOOGLE_DRIVE_FORMATS.join(", "),
                })}
              >
                <PatternListInput
                  patterns={source.googleDrive?.mimeTypes ?? []}
                  onCommit={(mimeTypes) => onChangeGoogleDrive({ mimeTypes })}
                  disabled={readOnly}
                  testId={`${testId}-drive-formats`}
                />
              </Field>
              <Field
                label={t("ragEditor.sources.excludePatterns", "Exclude patterns")}
                hint={t(
                  "ragEditor.sources.driveExcludeHint",
                  "File-name globs to skip, comma separated and case-insensitive — for example *DRAFT*",
                )}
              >
                <PatternListInput
                  patterns={source.googleDrive?.excludeNamePatterns ?? []}
                  onCommit={(excludeNamePatterns) => onChangeGoogleDrive({ excludeNamePatterns })}
                  disabled={readOnly}
                  testId={`${testId}-drive-exclude`}
                />
              </Field>
              <StatusLine
                tone="warning"
                text={t(
                  "ragEditor.sources.driveAudienceWarning",
                  "Every conversation of an agent that uses this knowledge base can retrieve what this source indexes, whatever each file's sharing says. Scope it to folders meant for that audience.",
                )}
                testId={`${testId}-drive-audience`}
              />
            </>
          )}

          {!isWeb && !isSitemap && (
            <MediaStatusLine
              media={source.settings?.media}
              knowledgeBase={knowledgeBase}
              testId={`${testId}-media`}
            />
          )}

          <SourceExtraSettings
            source={source}
            multimodal={knowledgeBase?.multimodal}
            onChange={(settings) => onChange({ settings })}
            readOnly={readOnly}
            testId={testId}
          />

          {(isWeb || isSitemap) && (
            <Field
              label={t("ragEditor.sources.excludePatterns", "Exclude patterns")}
              hint={t(
                "ragEditor.sources.excludePatternsHint",
                "Globs matched against the URL path, comma separated — * stays in one segment, ** crosses them",
              )}
            >
              <PatternListInput
                patterns={crawl?.excludePatterns ?? []}
                onCommit={(patterns) => onChangeCrawl({ excludePatterns: patterns })}
                disabled={readOnly}
                testId={`${testId}-exclude-patterns`}
              />
            </Field>
          )}

          {(isWeb || isSitemap) && (
            <Field
              label={t("ragEditor.sources.sitemapUrls", "Sitemaps")}
              hint={
                isSitemap
                  ? t(
                      "ragEditor.sources.sitemapUrlsSitemapHint",
                      "Required, comma separated. The site is the first sitemap's origin; robots.txt sitemaps and sitemap indexes are read too",
                    )
                  : t(
                      "ragEditor.sources.sitemapUrlsHint",
                      "Sitemap URLs to discover pages from, comma separated. Only needed when robots.txt does not list them; sitemap indexes are followed",
                    )
              }
            >
              <PatternListInput
                patterns={crawl?.sitemapUrls ?? []}
                onCommit={(urls) => onChangeCrawl({ sitemapUrls: urls })}
                disabled={readOnly}
                testId={`${testId}-sitemap-urls`}
              />
            </Field>
          )}

          {isUpload && (
            <IngestionFilesPanel
              acceptImages={mediaStatus(source.settings?.media, knowledgeBase).state === "active"}
              kbId={kbId}
              sourceId={source.id}
              version={version}
              readOnly={readOnly}
              hasUnsavedChanges={hasUnsavedChanges}
              onRunSource={
                // A disabled source refuses to run; the banner's button must
                // not offer what the source card's own button withholds.
                isSaved && source.enabled !== false
                  ? () => runMutation.mutate(source.id as string)
                  : undefined
              }
              isRunning={runMutation.isPending || Boolean(activeRun)}
              testId={testId}
            />
          )}

          {!isSaved ? (
            <p className="text-xs italic text-muted-foreground" data-testid={`${testId}-save-first`}>
              {t(
                "ragEditor.sources.saveFirst",
                "Save the knowledge base to run this source, preview it or see its history.",
              )}
            </p>
          ) : (
            <>
              <div className="flex flex-wrap gap-2">
                <Button
                  size="sm"
                  onClick={() => runMutation.mutate(source.id as string)}
                  disabled={
                    readOnly ||
                    runMutation.isPending ||
                    Boolean(activeRun) ||
                    Boolean(hasUnsavedChanges) ||
                    source.enabled === false
                  }
                  data-testid={`${testId}-run`}
                >
                  {runMutation.isPending ? <Loader2 className="animate-spin" /> : <Play />}
                  {t("ragEditor.sources.run", "Run now")}
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() =>
                    previewMutation.mutate(source.id as string, { onSuccess: setPreview })
                  }
                  disabled={readOnly || previewMutation.isPending || Boolean(hasUnsavedChanges)}
                  data-testid={`${testId}-preview`}
                >
                  {previewMutation.isPending ? <Loader2 className="animate-spin" /> : <Eye />}
                  {isUpload
                    ? t("ragEditor.sources.previewFiles", "Preview changes")
                    : t("ragEditor.sources.preview", "Preview")}
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => setConfirmPurge(true)}
                  disabled={readOnly || purgeMutation.isPending || Boolean(activeRun)}
                  data-testid={`${testId}-purge`}
                >
                  <Trash2 />
                  {t("ragEditor.sources.purge", "Purge state")}
                </Button>
                {isSharePoint && (
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      // A new attempt: the last one's error or notice no longer applies.
                      resetCursorMutation.reset();
                      setConfirmResetCursor(true);
                    }}
                    disabled={readOnly || resetCursorMutation.isPending || Boolean(activeRun) || Boolean(hasUnsavedChanges)}
                    data-testid={`${testId}-reset-cursor`}
                  >
                    <RotateCcw />
                    {t("ragEditor.sources.resetCursor", "List in full next run")}
                  </Button>
                )}
              </div>

              {source.enabled === false && (
                <StatusLine
                  tone="warning"
                  text={t(
                    "ragEditor.sources.disabledNoRun",
                    "This source is disabled. Enable and save it to run or schedule it.",
                  )}
                  testId={`${testId}-disabled-hint`}
                />
              )}

              {Boolean(activeRun) && (
                <StatusLine
                  tone="warning"
                  text={t(
                    "ragEditor.sources.purgeBlockedWhileRunning",
                    "A run is in flight. Purging now would let a second run start alongside it.",
                  )}
                  testId={`${testId}-running-hint`}
                />
              )}

              {hasUnsavedChanges && (
                <StatusLine
                  tone="warning"
                  text={t(
                    "ragEditor.sources.saveBeforeRun",
                    "Save the knowledge base first — a run crawls the saved configuration, not the edits on screen.",
                  )}
                  testId={`${testId}-save-before-run`}
                />
              )}

              {runMutation.isError && (
                <StatusLine
                  tone="error"
                  text={withServerReason(
                    t("ragEditor.sources.runFailed", "Could not start the run. A run may already be in flight."),
                    runMutation.error,
                  )}
                  testId={`${testId}-run-error`}
                />
              )}

              {resetCursorMutation.isError && !confirmResetCursor && (
                <StatusLine
                  tone="error"
                  text={withServerReason(
                    t("ragEditor.sources.resetCursorFailed", "Could not reset the change cursor."),
                    resetCursorMutation.error,
                  )}
                  testId={`${testId}-reset-cursor-error`}
                />
              )}

              {resetCursorMutation.isSuccess && (
                <StatusLine
                  tone="info"
                  text={t(
                    "ragEditor.sources.resetCursorDone",
                    "The next run lists the library again. A file deleted meanwhile is removed only once a run has listed the whole library in one go and the file has been missing for the configured number of runs.",
                  )}
                  testId={`${testId}-reset-cursor-done`}
                />
              )}

              {purgeMutation.isError && (
                <StatusLine
                  tone="error"
                  text={withServerReason(
                    t("ragEditor.sources.purgeFailed", "Could not purge the ingestion state."),
                    purgeMutation.error,
                  )}
                  testId={`${testId}-purge-error`}
                />
              )}

              {previewMutation.isError && (
                <StatusLine
                  tone="error"
                  text={withServerReason(
                    t("ragEditor.sources.previewFailed", "Could not preview this source."),
                    previewMutation.error,
                  )}
                  testId={`${testId}-preview-error`}
                />
              )}

              {preview && preview.outcome !== "PREVIEW" && (
                <StatusLine
                  tone="error"
                  text={
                    preview.message ??
                    t("ragEditor.sources.previewNotCompleted", "The preview did not complete.")
                  }
                  testId={`${testId}-preview-failed`}
                />
              )}

              {preview && preview.outcome === "PREVIEW" && (
                <PreviewResult report={preview} onDismiss={() => setPreview(null)} testId={testId} />
              )}

              {activeRun && (
                <RunProgress
                  run={activeRun}
                  expectedTotal={isUpload ? sourceFiles.data?.length : previousRun?.documentsSeen}
                  expectedTotalIsEstimate={!isUpload}
                  timeBudgetMinutes={source.settings?.timeBudgetMinutes ?? DEFAULT_TIME_BUDGET_MINUTES}
                  testId={testId}
                />
              )}

              {lastRun?.error && lastRun.status !== "RUNNING" && (
                <StatusLine tone="error" text={lastRun.error} testId={`${testId}-last-error`} />
              )}

              <ScheduleStatus
                kbId={kbId as string}
                sourceId={source.id as string}
                version={version}
                hasCron={Boolean(source.cron?.trim()) && !hasUnsavedChanges}
                enabled={source.enabled !== false}
                isRunning={Boolean(activeRun)}
                testId={testId}
              />

              <WorkQueueStatus
                work={work.data}
                canRetry={!readOnly}
                onRetryFailed={() => retryFailedMutation.mutate(source.id as string)}
                retrying={retryFailedMutation.isPending}
                retryError={retryFailedMutation.isError}
                testId={testId}
              />

              <RunHistory runs={runs.data ?? []} isLoading={runs.isLoading} testId={testId} />

              <SourceContents
                kbId={kbId as string}
                sourceId={source.id as string}
                version={version}
                testId={testId}
              />
            </>
          )}
        </div>
      )}

      <AlertDialog
        open={confirmRemove}
        onOpenChange={setConfirmRemove}
        title={t("ragEditor.sources.removeTitle", "Remove this source?")}
        description={t(
          "ragEditor.sources.removeDescription",
          "When you save, its uploaded files and everything the knowledge base learned from them are deleted. This cannot be undone.",
        )}
        confirmLabel={t("ragEditor.sources.remove", "Remove source")}
        cancelLabel={t("common.cancel", "Cancel")}
        variant="destructive"
        onConfirm={() => {
          setConfirmRemove(false);
          onRemove();
        }}
      />

      <AlertDialog
        open={pendingType != null}
        onOpenChange={(open) => !open && setPendingType(null)}
        title={
          pendingType === "web"
            ? t("ragEditor.sources.switchTypeTitle", "Turn this into a website source?")
            : pendingType === "googleDrive"
              ? t("ragEditor.sources.switchTypeDriveTitle", "Turn this into a Google Drive source?")
              : t("ragEditor.sources.switchTypeTitleOther", "Change this source's type?")
        }
        description={
          isUpload
            ? t(
                "ragEditor.sources.switchTypeDescription",
                "When you save, this source's uploaded files and everything the knowledge base learned from them are deleted. This cannot be undone.",
              )
            : t(
                "ragEditor.sources.switchTypeDescriptionContent",
                "When you save, everything the knowledge base learned from this source is deleted, and the new type starts from nothing. This cannot be undone.",
              )
        }
        confirmLabel={
          pendingType === "web"
            ? t("ragEditor.sources.switchTypeConfirm", "Switch to website")
            : pendingType === "googleDrive"
              ? t("ragEditor.sources.switchTypeDriveConfirm", "Switch to Google Drive")
              : t("ragEditor.sources.switchTypeConfirmOther", "Change type")
        }
        cancelLabel={t("common.cancel", "Cancel")}
        variant="destructive"
        onConfirm={() => {
          const next = pendingType;
          setPendingType(null);
          if (next) applyType(next);
        }}
      >
        {/* Which type the question is about, for tests: the title is translated copy. */}
        {pendingType != null && <span hidden data-testid={`${testId}-switch-type-${pendingType}`} />}
      </AlertDialog>

      <AlertDialog
        open={confirmResetCursor}
        onOpenChange={setConfirmResetCursor}
        title={t("ragEditor.sources.resetCursorTitle", "List the whole library on the next run?")}
        description={t(
          "ragEditor.sources.resetCursorDescription",
          "Runs normally read only what changed. Use this when the change feed may have missed something: the next run reads every file again and re-embeds only what changed. A deleted file is removed only once a run has listed the whole library in one go (a run stopped by its file limit has not) and the file has been missing for the configured number of runs.",
        )}
        confirmLabel={t("ragEditor.sources.resetCursorConfirm", "Reset")}
        cancelLabel={t("common.cancel", "Cancel")}
        variant="warning"
        isPending={resetCursorMutation.isPending}
        onConfirm={async () => {
          try {
            await resetCursorMutation.mutateAsync(source.id as string);
            setConfirmResetCursor(false);
          } catch {
            // Reported inside the dialog, which stays open: the page behind it is
            // inert and hidden from assistive technology while it is.
          }
        }}
      >
        {resetCursorMutation.isError && (
          <StatusLine
            tone="error"
            text={withServerReason(
              t("ragEditor.sources.resetCursorFailed", "Could not reset the change cursor."),
              resetCursorMutation.error,
            )}
            testId={`${testId}-reset-cursor-dialog-error`}
          />
        )}
      </AlertDialog>

      <AlertDialog
        open={confirmPurge}
        onOpenChange={setConfirmPurge}
        title={t("ragEditor.sources.purgeTitle", "Purge ingestion state?")}
        description={t(
          "ragEditor.sources.purgeDescription",
          "The next run will re-crawl and re-embed everything this source has ingested. Documents already stored are not removed by this.",
        )}
        confirmLabel={t("ragEditor.sources.purgeConfirm", "Purge")}
        cancelLabel={t("common.cancel", "Cancel")}
        variant="warning"
        isPending={purgeMutation.isPending}
        onConfirm={async () => {
          // Awaited: mutate() returns before the request does, so the dialog used to
          // close on a failure too and the only feedback was a run history that
          // quietly stayed as it was.
          try {
            await purgeMutation.mutateAsync(source.id as string);
            setConfirmPurge(false);
          } catch {
            // Reported by the status line below; the dialog stays open.
          }
        }}
      />
    </div>
  );
}

function PreviewResult({
  report,
  onDismiss,
  testId,
}: {
  report: IngestionReport;
  onDismiss: () => void;
  testId: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      className="rounded-lg border border-border bg-muted/30 p-3 text-xs"
      data-testid={`${testId}-preview-result`}
    >
      <div className="mb-2 flex items-center justify-between">
        <span className="font-semibold text-foreground">
          {t("ragEditor.sources.previewResult", "Preview — nothing was embedded")}
        </span>
        <Button variant="ghost" size="icon" onClick={onDismiss} aria-label={t("common.close", "Close")}>
          <X />
        </Button>
      </div>
      <dl className="grid grid-cols-2 gap-x-4 gap-y-1 text-muted-foreground sm:grid-cols-4">
        <Stat label={t("ragEditor.sources.statSeen", "Seen")} value={report.documentsSeen} />
        <Stat
          label={t("ragEditor.sources.statChanged", "Would ingest")}
          value={report.documentsIngested}
        />
        <Stat
          label={t("ragEditor.sources.statUnchanged", "Unchanged")}
          value={report.documentsUnchanged}
        />
        <Stat label={t("ragEditor.sources.statFailed", "Failed")} value={report.documentsFailed} />
      </dl>
      {report.message && (
        // The source's own description of what it listed — counts, sizes, types,
        // what it skipped. Written by the server, so not translated.
        <p className="mt-2 break-words text-muted-foreground" data-testid={`${testId}-preview-summary`}>
          {report.message}
        </p>
      )}
      {report.tombstoningSkipped && (
        <StatusLine
          tone="warning"
          text={t(
            "ragEditor.sources.partialCrawl",
            "The crawl stopped at a limit, so nothing would be treated as deleted.",
          )}
          testId={`${testId}-partial`}
        />
      )}
    </div>
  );
}

function Field({
  label,
  hint,
  children,
}: {
  label: string;
  hint?: string;
  children: React.ReactNode;
}) {
  return (
    <label className="block space-y-1">
      <span className="text-xs font-medium text-foreground/80">{label}</span>
      {children}
      {hint && <span className="block text-[11px] text-muted-foreground">{hint}</span>}
    </label>
  );
}

function Toggle({
  label,
  hint,
  checked,
  onChange,
  disabled,
  testId,
}: {
  label: string;
  hint?: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
  disabled?: boolean;
  testId: string;
}) {
  return (
    <label className="flex items-start gap-2 text-xs">
      <input
        type="checkbox"
        checked={checked}
        onChange={(e) => onChange(e.target.checked)}
        disabled={disabled}
        className="mt-0.5 h-4 w-4 rounded border-input accent-primary"
        data-testid={testId}
      />
      <span>
        <span className="font-medium text-foreground/80">{label}</span>
        {hint && <span className="block text-[11px] text-muted-foreground">{hint}</span>}
      </span>
    </label>
  );
}

function Stat({ label, value }: { label: string; value: number }) {
  return (
    <div>
      <dt className="text-[11px] uppercase tracking-wide">{label}</dt>
      <dd className="font-semibold text-foreground">{value}</dd>
    </div>
  );
}

/** Empty means "use the server's default", not zero. */
function numberOrUndefined(value: string): number | undefined {
  const trimmed = value.trim();
  return trimmed === "" ? undefined : Number(trimmed);
}

/**
 * A comma-separated list that can actually be typed.
 *
 * <p>Deriving the field's value from the parsed array re-rendered `["a"]` as `"a"`
 * on the keystroke that added the comma, so a second pattern could only be pasted.
 * The raw text is local state; the parsed list is committed on blur.
 */
function PatternListInput({
  patterns,
  onCommit,
  disabled,
  testId,
}: {
  patterns: string[];
  onCommit: (patterns: string[]) => void;
  disabled?: boolean;
  testId: string;
}) {
  const [draft, setDraft] = useState<string | null>(null);
  const text = draft ?? patterns.join(", ");

  const commit = (value: string) => {
    setDraft(null);
    onCommit(
      value
        .split(",")
        .map((pattern) => pattern.trim())
        .filter(Boolean),
    );
  };

  return (
    <Input
      value={text}
      onChange={(e) => setDraft(e.target.value)}
      onBlur={(e) => commit(e.target.value)}
      onKeyDown={(e) => {
        if (e.key === "Enter") {
          commit((e.target as HTMLInputElement).value);
        }
      }}
      disabled={disabled}
      placeholder="*.pdf, **/changelog/**"
      data-testid={testId}
    />
  );
}

function StatusLine({
  tone,
  text,
  testId,
}: {
  tone: "error" | "warning" | "info";
  text: string;
  testId: string;
}) {
  return (
    <p
      className={cn(
        "mt-2 flex items-start gap-1.5 text-[11px]",
        tone === "error"
          ? "text-destructive"
          : tone === "info"
            ? "text-muted-foreground"
            : "text-warn-700 dark:text-warn-400",
      )}
      role={tone === "error" ? "alert" : tone === "info" ? "status" : undefined}
      data-testid={testId}
    >
      <AlertCircle className="mt-0.5 h-3 w-3 shrink-0" />
      {text}
    </p>
  );
}

/** One of the two kinds of source, as a pressable card rather than a select. */
function TypeChoice({
  label,
  icon: Icon,
  selected,
  disabled,
  onSelect,
  testId,
}: {
  label: string;
  icon: typeof Globe;
  selected: boolean;
  disabled?: boolean;
  onSelect: () => void;
  testId: string;
}) {
  return (
    <button
      type="button"
      role="radio"
      aria-checked={selected}
      onClick={onSelect}
      disabled={disabled}
      className={cn(
        "flex flex-1 items-center justify-center gap-2 rounded-lg border px-3 py-2 text-sm transition-colors",
        selected
          ? "border-primary bg-primary/10 font-medium text-foreground"
          : "border-border bg-card/50 text-muted-foreground hover:bg-secondary",
        disabled && "cursor-not-allowed opacity-60",
      )}
      data-testid={testId}
    >
      <Icon className="h-4 w-4" aria-hidden="true" />
      {label}
    </button>
  );
}

/** Bytes shown as whole megabytes, which is how the limit is typed. */
function megabytesOf(bytes: number | undefined): number | undefined {
  return bytes === undefined ? undefined : Math.max(1, Math.round(bytes / (1024 * 1024)));
}

function bytesFromMegabytes(value: string): number | undefined {
  const megabytes = numberOrUndefined(value);
  return megabytes === undefined ? undefined : megabytes * 1024 * 1024;
}

/**
 * A failure line that also says what the server answered. The generic sentence
 * alone hid the real cause — "this source is disabled", a 429 from a busy
 * preview, a database fault — behind "a run may already be in flight".
 */
function withServerReason(summary: string, error: unknown): string {
  const reason = error instanceof Error ? error.message.trim() : "";
  return reason && reason !== summary ? `${summary} ${reason}` : summary;
}
