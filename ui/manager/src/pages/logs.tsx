import { useState, useCallback, useRef, useEffect, useMemo } from "react";
import { useDebounce } from "@eddi/app-kit/hooks/use-debounce";
import { useOnboarding } from "@/hooks/use-onboarding";
import { useTranslation } from "react-i18next";
import { useSearchParams } from "react-router-dom";
import { toast } from "sonner";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import {
  ScrollText,
  Pause,
  Play,
  Trash2,
  ChevronDown,
  ChevronRight,
  ArrowDown,
  History,
  Radio,
  Loader2,
  Search,
  Copy,
  Download,
  MessageSquare,
  Clock,
  X,
  Check,
  RefreshCw,
} from "lucide-react";
import { StreamBadge } from "@/components/ui/stream-badge";
import { useLogStream, useHistoryLogs, useInstanceId } from "@/hooks/use-logs";
import { historyEntryKey, keyedOldestFirst, logEntryKey } from "@eddi/app-kit/lib/log-entries";
import type { LogEntry, DatabaseLogEntry } from "@eddi/app-kit/lib/api/logs";
import type { HistoryFilters } from "@eddi/app-kit/lib/api/logs";
import { useDeployedAgents } from "@eddi/app-kit/hooks/use-chat";
import { getConversationDescriptors, parseConversationUri } from "@eddi/app-kit/lib/api/conversations";
import { useQuery } from "@tanstack/react-query";
import { useAgentNames } from "@/hooks/use-agent-names";
import { toIsoWithOffset, formatDateTimeWithZone } from "@/lib/date-format";

// ==================== Level badge config ====================

const LEVEL_CONFIG: Record<string, { label: string; className: string }> = {
  SEVERE: {
    label: "ERROR",
    className: "bg-red-500/15 text-red-400 border-red-500/30",
  },
  ERROR: {
    label: "ERROR",
    className: "bg-red-500/15 text-red-400 border-red-500/30",
  },
  FATAL: {
    label: "FATAL",
    className: "bg-red-600/20 text-red-300 border-red-600/40",
  },
  WARNING: {
    label: "WARN",
    className: "bg-warn-500/15 text-warn-400 border-warn-500/30",
  },
  WARN: {
    label: "WARN",
    className: "bg-warn-500/15 text-warn-400 border-warn-500/30",
  },
  INFO: {
    label: "INFO",
    className: "bg-blue-500/15 text-blue-400 border-blue-500/30",
  },
  CONFIG: {
    label: "CFG",
    className: "bg-sky-500/15 text-sky-400 border-sky-500/30",
  },
  FINE: {
    label: "DEBUG",
    className: "bg-gray-500/15 text-gray-400 border-gray-500/30",
  },
  DEBUG: {
    label: "DEBUG",
    className: "bg-gray-500/15 text-gray-400 border-gray-500/30",
  },
  FINER: {
    label: "TRACE",
    className: "bg-gray-500/10 text-gray-500 border-gray-500/20",
  },
  FINEST: {
    label: "TRACE",
    className: "bg-gray-500/10 text-gray-500 border-gray-500/20",
  },
  TRACE: {
    label: "TRACE",
    className: "bg-gray-500/10 text-gray-500 border-gray-500/20",
  },
};

function LevelBadge({ level }: { level: string }) {
  const config = LEVEL_CONFIG[level?.toUpperCase()] ?? {
    label: level ?? "?",
    className: "bg-gray-500/15 text-gray-400 border-gray-500/30",
  };
  return (
    <span
      className={`inline-flex min-w-14 items-center justify-center rounded border px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${config.className}`}
    >
      {config.label}
    </span>
  );
}

/**
 * Row timestamp. The live tail is minutes old, so time-of-day is enough there;
 * history spans days, where a bare HH:MM:SS made rows from different days
 * indistinguishable, so it also shows the date (year only when not this one).
 * The full ISO-8601 time with offset is always in the row's title.
 */
function formatTimestamp(ts: number | string | undefined, withDate = false): string {
  if (!ts) return "—";
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return "—";
  try {
    return new Intl.DateTimeFormat(undefined, {
      ...(withDate
        ? {
            month: "short",
            day: "numeric",
            ...(d.getFullYear() !== new Date().getFullYear() ? { year: "numeric" } : {}),
          }
        : {}),
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      fractionalSecondDigits: 3,
    } as Intl.DateTimeFormatOptions).format(d);
  } catch {
    return withDate ? d.toLocaleString() : d.toLocaleTimeString();
  }
}

/** Plain-text line used by export and per-row copy: unambiguous date + zone. */
function logLine(entry: { timestamp?: number | string; level?: string; message?: string; exception?: string }): string {
  const line = `[${toIsoWithOffset(entry.timestamp)}] [${entry.level}] ${entry.message}`;
  return entry.exception ? `${line}\n${entry.exception}` : line;
}

// ==================== Tab type ====================

type Tab = "live" | "history";

// ==================== Component ====================

export function LogsPage() {
  const { t } = useTranslation();
  
  const maybeAutoStart = useOnboarding((s) => s.maybeAutoStart);
  useEffect(() => { const t = setTimeout(() => maybeAutoStart("logs"), 500); return () => clearTimeout(t); }, [maybeAutoStart]);

  const [searchParams, setSearchParams] = useSearchParams();
  const activeTab: Tab = searchParams.get("tab") === "history" ? "history" : "live";
  const setActiveTab = (tab: Tab) =>
    setSearchParams(
      (prev) => {
        // Only the tab key: the History filters must survive a trip to Live.
        const next = new URLSearchParams(prev);
        if (tab === "history") next.set("tab", "history");
        else next.delete("tab");
        return next;
      },
      { replace: true },
    );

  return (
    <div className="flex h-full flex-col" data-testid="logs-page">
      {/* Header */}
      <div className="mb-4 flex flex-col gap-4 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="text-2xl font-bold text-foreground">
            <ScrollText className="me-2 inline h-6 w-6" />
            {t("logs.title", "Logs")}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {t(
              "logs.description",
              "Monitor real-time log stream or search historical logs."
            )}
          </p>
        </div>
      </div>

      {/* Tab bar */}
      <div className="mb-4 flex gap-1 rounded-lg border border-border bg-muted/30 p-1" data-tour="logs-tabs">
        <button
          className={`inline-flex flex-1 items-center justify-center gap-2 rounded-md px-3 py-2 text-sm font-medium transition-all ${
            activeTab === "live"
              ? "bg-card text-foreground shadow-sm"
              : "text-muted-foreground hover:text-foreground"
          }`}
          onClick={() => setActiveTab("live")}
          data-testid="tab-live"
        >
          <Radio className="h-4 w-4" />
          {t("logs.tabLive", "Live")}
        </button>
        <button
          className={`inline-flex flex-1 items-center justify-center gap-2 rounded-md px-3 py-2 text-sm font-medium transition-all ${
            activeTab === "history"
              ? "bg-card text-foreground shadow-sm"
              : "text-muted-foreground hover:text-foreground"
          }`}
          onClick={() => setActiveTab("history")}
          data-testid="tab-history"
        >
          <History className="h-4 w-4" />
          {t("logs.tabHistory", "History")}
        </button>
      </div>

      {/* Tab content */}
      {activeTab === "live" ? <LiveTab /> : <HistoryTab />}
    </div>
  );
}

// ==================== Live Tab ====================

function LiveTab() {
  const { t } = useTranslation();
  const [agentFilter, setAgentFilter] = useState("");
  const [levelFilter, setLevelFilter] = useState("");
  const scrollRef = useRef<HTMLDivElement>(null);
  const [autoScroll, setAutoScroll] = useState(true);

  const filters = useMemo(
    () => ({
      agentId: agentFilter || undefined,
      level: levelFilter || undefined,
    }),
    [agentFilter, levelFilter]
  );

  const {
    entries,
    sseConnected,
    exhausted,
    reconnect,
    seeded,
    paused,
    setPaused,
    clearEntries,
  } = useLogStream(filters);
  const { nameOf } = useAgentNames();
  const { data: instanceInfo } = useInstanceId();
  const [textSearch, setTextSearch] = useState("");

  // Filter entries by text search
  const filteredEntries = useMemo(() => {
    if (!textSearch.trim()) return entries;
    const q = textSearch.toLowerCase();
    return entries.filter(
      (e) =>
        (e.message ?? "").toLowerCase().includes(q) ||
        (e.loggerName ?? "").toLowerCase().includes(q) ||
        (e.exception ?? "").toLowerCase().includes(q)
    );
  }, [entries, textSearch]);

  // Level stats
  const levelStats = useMemo(() => {
    const stats = { error: 0, warn: 0, info: 0, debug: 0 };
    for (const e of entries) {
      const lvl = (e.level ?? "").toUpperCase();
      if (lvl === "ERROR" || lvl === "SEVERE" || lvl === "FATAL") stats.error++;
      else if (lvl === "WARNING" || lvl === "WARN") stats.warn++;
      else if (lvl === "INFO") stats.info++;
      else stats.debug++;
    }
    return stats;
  }, [entries]);

  // Export logs
  const handleExportLogs = useCallback(() => {
    if (filteredEntries.length === 0) return;
    const text = filteredEntries
      .map(logLine)
      .join("\n");
    const blob = new Blob([text], { type: "text/plain" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `logs-${new Date().toISOString().slice(0, 19).replace(/:/g, "-")}.txt`;
    a.click();
    URL.revokeObjectURL(url);
  }, [filteredEntries]);

  // Auto-scroll to bottom (newest last — standard log tail UX).
  //
  // Keyed on the newest visible line, not on how many lines there are: the view
  // is capped, so once it is full a new line pushes the oldest out and the count
  // never changes again — the effect stopped firing and the tail stopped
  // following. `entries` is newest first.
  const newestKey = filteredEntries.length > 0 ? logEntryKey(filteredEntries[0]!) : "";
  useEffect(() => {
    if (autoScroll && scrollRef.current && !paused) {
      scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
    }
  }, [newestKey, autoScroll, paused]);

  return (
    <div className="relative flex min-h-0 flex-1 flex-col">
      {/* Toolbar */}
      <div className="mb-3 flex flex-wrap items-center gap-2" data-tour="logs-filters">
        {/* SSE stream status */}
        <StreamBadge connected={sseConnected} exhausted={exhausted} />
        {exhausted && (
          <button
            onClick={reconnect}
            className="inline-flex items-center gap-1.5 rounded-lg border border-input bg-background px-3 py-1.5 text-xs font-medium text-foreground transition-colors hover:bg-muted"
            data-testid="reconnect-button"
          >
            <RefreshCw className="h-3.5 w-3.5" />
            {t("logs.reconnect", "Reconnect")}
          </button>
        )}

        {/* Instance badge */}
        {instanceInfo && (
          <span className="rounded-full border border-border bg-muted/50 px-2.5 py-1 text-xs text-muted-foreground">
            {instanceInfo.instanceId}
          </span>
        )}

        <div className="flex-1" />

        {/* Agent filter */}
        <AgentFilterSelect
          value={agentFilter}
          onChange={setAgentFilter}
          testId="filter-agent"
        />

        {/* Level filter */}
        <div className="relative">
          <select
            value={levelFilter}
            onChange={(e) => setLevelFilter(e.target.value)}
            className="appearance-none rounded-lg border border-input bg-background pe-7 ps-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-primary"
            data-testid="filter-level"
          >
            <option value="">{t("logs.allLevels", "All Levels")}</option>
            <option value="ERROR">ERROR</option>
            <option value="WARNING">WARN</option>
            <option value="INFO">INFO</option>
            <option value="FINE">DEBUG</option>
          </select>
          <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
        </div>

        {/* Pause / Resume */}
        <button
          onClick={() => setPaused(!paused)}
          className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs font-medium transition-colors ${
            paused
              ? "border-warn-500/30 bg-warn-500/10 text-warn-400 hover:bg-warn-500/20"
              : "border-input bg-background text-foreground hover:bg-muted"
          }`}
          data-testid="pause-button"
        >
          {paused ? (
            <Play className="h-3.5 w-3.5" />
          ) : (
            <Pause className="h-3.5 w-3.5" />
          )}
          {paused ? t("logs.resume", "Resume") : t("logs.pause", "Pause")}
        </button>

        {/* Clear */}
        <button
          onClick={clearEntries}
          className="inline-flex items-center gap-1.5 rounded-lg border border-input bg-background px-3 py-1.5 text-xs font-medium text-foreground transition-colors hover:bg-muted"
          data-testid="clear-button"
        >
          <Trash2 className="h-3.5 w-3.5" />
          {t("logs.clear", "Clear")}
        </button>

        {/* Export */}
        <button
          onClick={handleExportLogs}
          disabled={filteredEntries.length === 0}
          className="inline-flex items-center gap-1.5 rounded-lg border border-input bg-background px-3 py-1.5 text-xs font-medium text-foreground transition-colors hover:bg-muted disabled:opacity-50"
          data-testid="export-logs-btn"
        >
          <Download className="h-3.5 w-3.5" />
          {t("logs.export", "Export")}
        </button>
      </div>

      {/* Level stats bar */}
      {entries.length > 0 && (
        <div className="mb-3 flex flex-wrap items-center gap-x-3 gap-y-1.5 rounded-lg border border-border bg-card px-3 py-2" data-testid="level-stats">
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-red-400">
            <span className="h-2 w-2 rounded-full bg-red-500" />
            {t("logs.errorCount", "{{count}} errors", { count: levelStats.error })}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-warn-400">
            <span className="h-2 w-2 rounded-full bg-warn-500" />
            {t("logs.warnCount", "{{count}} warns", { count: levelStats.warn })}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-blue-400">
            <span className="h-2 w-2 rounded-full bg-blue-500" />
            {levelStats.info} {t("logs.infos", "info")}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-gray-400">
            <span className="h-2 w-2 rounded-full bg-gray-500" />
            {levelStats.debug} {t("logs.debugs", "debug")}
          </span>
          <div className="flex-1" />
          {/* Text search */}
          <div className="relative">
            <Search className="pointer-events-none absolute inset-s-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
            <input
              type="text"
              value={textSearch}
              onChange={(e) => setTextSearch(e.target.value)}
              placeholder={t("logs.searchLogs", "Search loaded entries…")}
              className="h-7 w-48 max-w-full rounded-md border border-input bg-background ps-7 pe-2 text-xs placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-primary"
              data-testid="text-search"
              aria-label={t("logs.searchLogsLabel", "Search the loaded log entries")}
            />
          </div>
        </div>
      )}

      {/* Log entries */}
      <div
        ref={scrollRef}
        data-testid="live-log-scroll"
        className="flex-1 overflow-auto rounded-xl border border-border bg-card"
        onScroll={(e) => {
          // Disable auto-scroll if user scrolls away from bottom
          const el = e.currentTarget;
          setAutoScroll(el.scrollTop + el.clientHeight >= el.scrollHeight - 30);
        }}
      >
        {entries.length === 0 ? (
          <div className="flex h-full flex-col items-center justify-center gap-3 p-8" data-testid="live-empty">
            {exhausted ? (
              <>
                <Radio className="h-10 w-10 text-muted-foreground/40" />
                <p className="text-sm font-medium text-muted-foreground">
                  {t("logs.streamDisconnected", "Disconnected from the log stream.")}
                </p>
                <button
                  onClick={reconnect}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-input bg-background px-3 py-1.5 text-xs font-medium text-foreground transition-colors hover:bg-muted"
                  data-testid="reconnect-empty-button"
                >
                  <RefreshCw className="h-3.5 w-3.5" />
                  {t("logs.reconnect", "Reconnect")}
                </button>
              </>
            ) : !sseConnected ? (
              <>
                <Loader2 className="h-10 w-10 text-muted-foreground/40 animate-spin" />
                <p className="text-sm font-medium text-muted-foreground">
                  {t("logs.connectingStream", "Connecting to stream...")}
                </p>
              </>
            ) : !seeded ? (
              <>
                <Loader2 className="h-10 w-10 text-muted-foreground/40 animate-spin" />
                <p className="text-sm font-medium text-muted-foreground">
                  {t("logs.loadingRecentLogs", "Loading recent logs…")}
                </p>
              </>
            ) : (
              <>
                <Radio className="h-10 w-10 text-muted-foreground/40" />
                <p className="text-sm font-medium text-muted-foreground">
                  {t("logs.noRecentLogs", "No recent log activity.")}
                </p>
                <p className="text-xs text-muted-foreground/60">
                  {t("logs.noRecentLogsHint", "New logs will appear here as they stream in from the backend.")}
                </p>
              </>
            )}
          </div>
        ) : filteredEntries.length === 0 ? (
          <NoLoadedMatches testId="live-no-matches" />
        ) : (
          <div className="divide-y divide-border/50 font-mono text-xs">
            {/* Keyed by the line's identity, not its index: with index keys every
                new line shifted every key, so React remounted the whole list
                (and reset every expanded stack trace) once per log line. */}
            {keyedOldestFirst([...filteredEntries].reverse(), logEntryKey).map(({ item: entry, key }) => (
              <LogRow key={key} entry={entry} agentLabel={nameOf(entry.agentId)} />
            ))}
          </div>
        )}
      </div>

      {/* Scroll-to-bottom indicator */}
      {!autoScroll && entries.length > 0 && (
        <button
          onClick={() => {
            if (scrollRef.current) {
              scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
            }
            setAutoScroll(true);
          }}
          className="absolute inset-x-0 bottom-12 mx-auto w-fit animate-bounce rounded-full border border-primary/30 bg-primary/10 px-3 py-1.5 text-xs font-medium text-primary shadow-lg backdrop-blur transition-colors hover:bg-primary/20"
          data-testid="scroll-to-bottom"
        >
          <ArrowDown className="me-1.5 inline h-3 w-3" />
          {t("logs.newLogs", "New logs")}
        </button>
      )}

      {/* Entry count */}
      <div className="mt-2 text-end text-xs text-muted-foreground">
        {textSearch && filteredEntries.length !== entries.length
          ? t("logs.filteredCount", { shown: filteredEntries.length, total: entries.length, defaultValue: `${filteredEntries.length} of ${entries.length} entries` })
          : t("logs.entryCount", { count: entries.length, defaultValue: `${entries.length} entries` })}
      </div>
    </div>
  );
}

// ==================== History Tab ====================

function HistoryTab() {
  const { t } = useTranslation();
  // Filters live in the URL so a filtered view survives reload and can be
  // shared. Keys are `agent`, `conversation`, `instance`, `level`.
  const [searchParams, setSearchParams] = useSearchParams();
  const filters = useMemo<HistoryFilters>(
    () => ({
      limit: 100,
      agentId: searchParams.get("agent") || undefined,
      conversationId: searchParams.get("conversation") || undefined,
      instanceId: searchParams.get("instance") || undefined,
    }),
    [searchParams],
  );
  const levelFilter = searchParams.get("level") ?? "";
  const patchParams = useCallback(
    (patch: Record<string, string | undefined>) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          for (const [k, v] of Object.entries(patch)) {
            if (v) next.set(k, v);
            else next.delete(k);
          }
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );
  const setLevelFilter = (v: string) => patchParams({ level: v || undefined });
  const { nameOf } = useAgentNames();
  const [textSearch, setTextSearch] = useState("");

  const {
    data: logs,
    isLoading,
    isError,
    error,
    refetch,
    hasMore,
    loadMore,
    isLoadingMore,
  } = useHistoryLogs(filters);

  const updateFilter = useCallback(
    (key: "conversationId" | "instanceId", value: string) => {
      patchParams({ [key === "conversationId" ? "conversation" : "instance"]: value || undefined });
    },
    [patchParams]
  );

  // The instance box is typed into; the URL (and so the query) follows once
  // typing pauses, not on every keystroke.
  const [instanceDraft, setInstanceDraft] = useState(filters.instanceId ?? "");
  const debouncedInstance = useDebounce(instanceDraft.trim(), 300);
  useEffect(() => {
    if (debouncedInstance !== (filters.instanceId ?? "")) {
      updateFilter("instanceId", debouncedInstance);
    }
    // Only a settled draft writes to the URL.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [debouncedInstance]);
  // ...and the URL can change on its own (back/forward): show that value.
  // Our own write always equals the settled draft, so this never fires for it,
  // and it never overwrites text that has not settled into the URL yet.
  useEffect(() => {
    const fromUrl = filters.instanceId ?? "";
    if (fromUrl !== debouncedInstance) setInstanceDraft(fromUrl);
    // Only a URL change is an outside change.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filters.instanceId]);

  // Reset conversation when agent changes
  const handleAgentChange = useCallback(
    (v: string) => {
      patchParams({ agent: v || undefined, conversation: undefined });
    },
    [patchParams]
  );

  // Client-side level + text filtering
  const filteredLogs = useMemo(() => {
    if (!logs) return [];
    let result = logs;
    if (levelFilter) {
      result = result.filter((e) => {
        const lvl = (e.level ?? "").toUpperCase();
        if (levelFilter === "ERROR") return lvl === "ERROR" || lvl === "SEVERE" || lvl === "FATAL";
        if (levelFilter === "WARNING") return lvl === "WARNING" || lvl === "WARN";
        if (levelFilter === "INFO") return lvl === "INFO";
        if (levelFilter === "FINE") return lvl !== "ERROR" && lvl !== "SEVERE" && lvl !== "FATAL" && lvl !== "WARNING" && lvl !== "WARN" && lvl !== "INFO";
        return true;
      });
    }
    if (textSearch.trim()) {
      const q = textSearch.toLowerCase();
      result = result.filter(
        (e) =>
          (e.message ?? "").toLowerCase().includes(q) ||
          (e.loggerName ?? "").toLowerCase().includes(q) ||
          (e.exception ?? "").toLowerCase().includes(q)
      );
    }
    return result;
  }, [logs, levelFilter, textSearch]);

  // Level stats
  const levelStats = useMemo(() => {
    const stats = { error: 0, warn: 0, info: 0, debug: 0 };
    if (!logs) return stats;
    for (const e of logs) {
      const lvl = (e.level ?? "").toUpperCase();
      if (lvl === "ERROR" || lvl === "SEVERE" || lvl === "FATAL") stats.error++;
      else if (lvl === "WARNING" || lvl === "WARN") stats.warn++;
      else if (lvl === "INFO") stats.info++;
      else stats.debug++;
    }
    return stats;
  }, [logs]);

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {/* Filters */}
      <div className="mb-3 flex flex-wrap items-center gap-2">
        <AgentFilterSelect
          value={filters.agentId ?? ""}
          onChange={handleAgentChange}
          testId="history-filter-agent"
        />
        <ConversationPicker
          value={filters.conversationId ?? ""}
          onChange={(v) => updateFilter("conversationId", v)}
          agentId={filters.agentId}
          testId="history-filter-conversation"
        />
        <input
          type="text"
          placeholder={t("logs.filterInstance", "Instance ID...")}
          value={instanceDraft}
          onChange={(e) => setInstanceDraft(e.target.value)}
          className="w-36 rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-primary"
          data-testid="history-filter-instance"
        />

        {/* Level filter */}
        <div className="relative">
          <select
            value={levelFilter}
            onChange={(e) => setLevelFilter(e.target.value)}
            className="appearance-none rounded-lg border border-input bg-background pe-7 ps-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-primary"
            data-testid="history-filter-level"
          >
            <option value="">{t("logs.allLevels", "All Levels")}</option>
            <option value="ERROR">ERROR</option>
            <option value="WARNING">WARN</option>
            <option value="INFO">INFO</option>
            <option value="FINE">DEBUG</option>
          </select>
          <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
        </div>

        <div className="flex-1" />

        <button
          onClick={() => refetch()}
          disabled={isLoading}
          className="inline-flex items-center gap-1.5 rounded-lg bg-primary px-4 py-1.5 text-xs font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50"
          data-testid="history-search"
        >
          {isLoading ? (
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
          ) : (
            <History className="h-3.5 w-3.5" />
          )}
          {t("logs.search", "Search")}
        </button>
      </div>

      {/* Level stats + text search */}
      {logs && logs.length > 0 && (
        <div className="mb-3 flex flex-wrap items-center gap-x-3 gap-y-1.5 rounded-lg border border-border bg-card px-3 py-2" data-testid="history-level-stats">
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-red-400">
            <span className="h-2 w-2 rounded-full bg-red-500" />
            {t("logs.errorCount", "{{count}} errors", { count: levelStats.error })}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-warn-400">
            <span className="h-2 w-2 rounded-full bg-warn-500" />
            {t("logs.warnCount", "{{count}} warns", { count: levelStats.warn })}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-blue-400">
            <span className="h-2 w-2 rounded-full bg-blue-500" />
            {levelStats.info} {t("logs.infos", "info")}
          </span>
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-gray-400">
            <span className="h-2 w-2 rounded-full bg-gray-500" />
            {levelStats.debug} {t("logs.debugs", "debug")}
          </span>
          <div className="flex-1" />
          <div className="relative">
            <Search className="pointer-events-none absolute inset-s-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
            <input
              type="text"
              value={textSearch}
              onChange={(e) => setTextSearch(e.target.value)}
              placeholder={t("logs.searchLogs", "Search loaded entries…")}
              className="h-7 w-48 max-w-full rounded-md border border-input bg-background ps-7 pe-2 text-xs placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-primary"
              data-testid="history-text-search"
              aria-label={t("logs.searchLogsLabel", "Search the loaded log entries")}
            />
          </div>
        </div>
      )}

      {/* Results */}
      <div className="flex-1 overflow-auto rounded-xl border border-border bg-card">
        {/* A window-focus refetch that fails must not discard rows already on
            screen — the stats bar above still counts them. */}
        {isError && logs && (
          <div className="p-3">
            <RefetchErrorNotice onRetry={() => refetch()} />
          </div>
        )}

        {isLoading ? (
          <div className="flex h-full items-center justify-center p-8">
            <Loader2 className="h-6 w-6 animate-spin text-muted-foreground" />
          </div>
        ) : isError && !logs ? (
          <div className="p-8">
            {/* A failed fetch used to fall through to the empty state below, which
                told the user there is no data when the request never landed. */}
            <ErrorState
              error={error}
              message={t("common.error")}
              onRetry={() => refetch()}
              retryLabel={t("common.retry")}
            />
          </div>
        ) : !logs || logs.length === 0 ? (
          <div
            className="flex h-full flex-col items-center justify-center gap-3 p-8"
            data-testid="history-empty"
          >
            <History className="h-10 w-10 text-muted-foreground/40" />
            <p className="text-sm font-medium text-muted-foreground">
              {t("logs.noHistoryLogs", "No historical logs found.")}
            </p>
            <p className="text-xs text-muted-foreground/60">
              {t("logs.noHistoryHint", "Try adjusting the filters or search for a different agent or conversation.")}
            </p>
          </div>
        ) : (
          <div className="divide-y divide-border/50 font-mono text-xs">
            {filteredLogs.length === 0 && <NoLoadedMatches testId="history-no-matches" />}
            {keyedOldestFirst([...filteredLogs].reverse(), historyEntryKey).reverse().map(({ item: entry, key }) => (
              <LogRow key={key} entry={entry} showDate agentLabel={nameOf(entry.agentId)} />
            ))}
            {hasMore && (
              <div className="flex justify-center p-3">
                <button
                  onClick={loadMore}
                  disabled={isLoadingMore}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-border px-4 py-1.5 font-sans text-xs font-medium text-foreground transition-colors hover:bg-muted disabled:opacity-50"
                  data-testid="history-load-more"
                >
                  {isLoadingMore && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                  {t("logs.loadOlder", "Load older entries")}
                </button>
              </div>
            )}
          </div>
        )}
      </div>

      {/* Count */}
      <div className="mt-2 text-end text-xs text-muted-foreground">
        {logs &&
          (filteredLogs.length !== logs.length
            ? t("logs.filteredCountLoaded", "{{shown}} of {{total}} loaded entries", { shown: filteredLogs.length, total: logs.length })
            : t("logs.entryCount", "{{count}} entries", { count: logs.length }))}
        {logs && hasMore && (levelFilter || textSearch.trim()) && (
          <p className="mt-0.5" data-testid="history-filter-scope-note">
            {t(
              "logs.filterLoadedOnly",
              "The level filter and the counts cover only the entries loaded so far; older entries may still match. Load older entries to search further back.",
            )}
          </p>
        )}
      </div>
    </div>
  );
}

// ==================== Stacktrace Helpers ====================

/** Detect if a message contains a Java stacktrace */
function hasStacktrace(message: string): boolean {
  return /\n\s+at /.test(message) || /\nCaused by:/.test(message);
}

/** Split a message into the main line and stacktrace frames */
function splitStacktrace(message: string): { main: string; frames: string } {
  // Find the first "\n  at " or "\nCaused by:" to split
  const match = message.match(/(\n\s+at |\nCaused by:)/);
  if (!match || match.index === undefined) return { main: message, frames: "" };
  return {
    main: message.substring(0, match.index),
    frames: message.substring(match.index),
  };
}

/** Count stacktrace frames */
function countFrames(frames: string): number {
  return (frames.match(/(\n\s+at |\nCaused by:)/g) || []).length;
}

// ==================== Empty search result ====================

/** Shown when a text search matches nothing. The search runs over the entries
 * already loaded in the browser, not the whole log, and says so. */
function NoLoadedMatches({ testId }: { testId: string }) {
  const { t } = useTranslation();
  return (
    <div
      className="flex h-full flex-col items-center justify-center gap-2 p-8 text-center"
      data-testid={testId}
    >
      <Search className="h-8 w-8 text-muted-foreground/40" />
      <p className="text-sm font-medium text-muted-foreground">
        {t("logs.noMatches", "No loaded entries match your search.")}
      </p>
      <p className="text-xs text-muted-foreground/60">
        {t(
          "logs.noMatchesHint",
          "Search only covers the entries already loaded here. Load older entries or adjust the filters to look further back.",
        )}
      </p>
    </div>
  );
}

// ==================== Log Row Component ====================

function LogRow({
  entry,
  showDate = false,
  agentLabel,
}: {
  entry: LogEntry | DatabaseLogEntry;
  showDate?: boolean;
  agentLabel?: string;
}) {
  const [expanded, setExpanded] = useState(false);
  const { t } = useTranslation();
  // The server's own exception field wins; a stacktrace embedded in the
  // message (older entries, other loggers) is still split out as before.
  const exception = entry.exception;
  const isStacktrace = exception ? true : entry.message ? hasStacktrace(entry.message) : false;
  const { main, frames } = exception
    ? { main: entry.message, frames: exception }
    : isStacktrace
      ? splitStacktrace(entry.message ?? "")
      : { main: entry.message, frames: "" };
  const frameCount = isStacktrace ? countFrames(`\n${frames}`) : 0;

  const handleCopy = useCallback(() => {
    const failed = () => toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
    if (!navigator.clipboard?.writeText) {
      failed();
      return;
    }
    navigator.clipboard.writeText(logLine(entry)).then(
      () => toast.success(t("logs.copied", "Log entry copied")),
      failed,
    );
  }, [entry, t]);

  return (
    <div className="group px-3 py-2 hover:bg-muted/30 transition-colors">
      {/* flex-wrap: the meta chips (timestamp, level, ids) alone are wider
          than a phone screen; wrapping drops the message to its own line
          instead of pushing the page into horizontal overflow. */}
      <div className="flex flex-wrap items-start gap-x-3 gap-y-1">
        <span
          className="shrink-0 text-muted-foreground"
          title={toIsoWithOffset(entry.timestamp)}
        >
          {formatTimestamp(entry.timestamp, showDate)}
        </span>
        <LevelBadge level={entry.level ?? "INFO"} />
        {entry.agentId && (
          <span
            className="shrink-0 rounded bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary"
            title={entry.agentId}
          >
            {agentLabel || entry.agentId}
          </span>
        )}
        {entry.conversationId && (
          <span className="shrink-0 rounded bg-muted px-1.5 py-0.5 text-[10px] text-muted-foreground">
            {entry.conversationId}
          </span>
        )}
        <span data-log-content="" className="min-w-[12rem] flex-1 break-all text-foreground">
          {main}
        </span>
        {/* Copy button: shown on hover, and always on keyboard focus and touch
            (no hover there), so it is reachable without a mouse. */}
        <button
          onClick={handleCopy}
          className="reveal-on-touch shrink-0 opacity-0 group-hover:opacity-100 focus-visible:opacity-100 rounded p-1 text-muted-foreground hover:text-foreground hover:bg-muted transition-all"
          title={t("logs.copyEntry", "Copy log entry")}
          aria-label={t("logs.copyEntry", "Copy log entry")}
          data-testid="copy-log-btn"
        >
          <Copy className="h-3 w-3" />
        </button>
      </div>
      {/* Collapsible stacktrace */}
      {isStacktrace && (
        <div className="ms-18 mt-1">
          <button
            onClick={() => setExpanded(!expanded)}
            className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-medium text-red-400/80 transition-colors hover:bg-red-500/10 hover:text-red-400"
            data-testid="stacktrace-toggle"
          >
            {expanded ? (
              <ChevronDown className="h-3 w-3" />
            ) : (
              <ChevronRight className="h-3 w-3 rtl:rotate-180" />
            )}
            {expanded
              ? t("logs.hideStacktrace", "Hide stacktrace")
              : t("logs.showStacktrace", {
                  count: frameCount,
                  defaultValue: `Show stacktrace (${frameCount} frames)`,
                })}
          </button>
          {expanded && (
            <pre data-log-content="" className="mt-1 overflow-x-auto whitespace-pre rounded-lg border border-red-500/20 bg-red-500/5 p-2 text-[10px] leading-relaxed text-red-300/80">
              {frames.trim()}
            </pre>
          )}
        </div>
      )}
    </div>
  );
}

// ==================== Filter Select Components ====================

/** Dropdown for selecting an agent — populated from deployed agents. */
function AgentFilterSelect({
  value,
  onChange,
  testId,
}: {
  value: string;
  onChange: (v: string) => void;
  testId: string;
}) {
  const { t } = useTranslation();
  const { data: agents } = useDeployedAgents();

  return (
    <div className="relative">
      <select
        value={value}
        onChange={(e) => onChange(e.target.value)}
        className="appearance-none rounded-lg border border-input bg-background pe-7 ps-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-primary"
        data-testid={testId}
      >
        <option value="">{t("logs.allAgents", "All Agents")}</option>
        {agents?.map((agent) => (
          <option key={agent.id} value={agent.id}>
            {agent.name || agent.id}
          </option>
        ))}
      </select>
      <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3 w-3 -translate-y-1/2 text-muted-foreground" />
    </div>
  );
}

// ==================== Conversation State Badge ====================

const CONV_STATE_STYLE: Record<string, { i18nKey: string; fallback: string; className: string }> = {
  READY: { i18nKey: "logs.stateReady", fallback: "Ready", className: "bg-emerald-500/15 text-emerald-400 border-emerald-500/30" },
  IN_PROGRESS: { i18nKey: "logs.stateActive", fallback: "Active", className: "bg-blue-500/15 text-blue-400 border-blue-500/30" },
  ERROR: { i18nKey: "logs.stateError", fallback: "Error", className: "bg-red-500/15 text-red-400 border-red-500/30" },
  ENDED: { i18nKey: "logs.stateEnded", fallback: "Ended", className: "bg-gray-500/15 text-gray-400 border-gray-500/30" },
};

function ConvStateBadge({ state }: { state: string }) {
  const { t } = useTranslation();
  const config = CONV_STATE_STYLE[state] ?? {
    i18nKey: "",
    fallback: state,
    className: "bg-gray-500/15 text-gray-400 border-gray-500/30",
  };
  return (
    <span className={`inline-flex items-center rounded border px-1.5 py-0.5 text-[10px] font-medium leading-none ${config.className}`}>
      {config.i18nKey ? t(config.i18nKey, config.fallback) : config.fallback}
    </span>
  );
}

// ==================== Relative Time ====================

function formatRelativeTime(ts: number | string | undefined): string {
  if (!ts) return "—";
  const d = typeof ts === "string" ? new Date(ts) : new Date(ts);
  const now = Date.now();
  const diffMs = now - d.getTime();
  const diffMin = Math.floor(diffMs / 60_000);
  if (diffMin < 1) return "just now";
  if (diffMin < 60) return `${diffMin}m ago`;
  const diffHr = Math.floor(diffMin / 60);
  if (diffHr < 24) return `${diffHr}h ago`;
  const diffDay = Math.floor(diffHr / 24);
  if (diffDay < 30) return `${diffDay}d ago`;
  return d.toLocaleDateString();
}

function formatAbsoluteTime(ts: number | string | undefined): string {
  if (!ts) return "";
  return formatDateTimeWithZone(ts);
}

// ==================== Rich Conversation Picker ====================

/** Popover combobox for selecting a conversation with rich info display. */
function ConversationPicker({
  value,
  onChange,
  agentId,
  testId,
}: {
  value: string;
  onChange: (v: string) => void;
  agentId?: string;
  testId: string;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState("");
  const containerRef = useRef<HTMLDivElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);

  // Fetch conversations, filtered by agentId
  const { data: conversations, isLoading: convLoading } = useQuery({
    queryKey: ["logs", "conversations-filter", agentId ?? "all"],
    queryFn: () => getConversationDescriptors(100, 0, "", agentId ?? ""),
    staleTime: 60_000,
  });

  // Reset search when agentId changes
  useEffect(() => {
    setSearch("");
  }, [agentId]);

  // Filter conversations by search term (ID, agent name, userId)
  const filtered = useMemo(() => {
    if (!conversations) return [];
    if (!search.trim()) return conversations;
    const q = search.toLowerCase();
    return conversations.filter((conv) => {
      const convId = parseConversationUri(conv.resource);
      return (
        convId.toLowerCase().includes(q) ||
        (conv.name || "").toLowerCase().includes(q) ||
        (conv.agentId || "").toLowerCase().includes(q) ||
        (conv.userId || "").toLowerCase().includes(q) ||
        (conv.conversationState || "").toLowerCase().includes(q)
      );
    });
  }, [conversations, search]);

  // Detect if search looks like a direct conversation ID (24-char hex = MongoDB ObjectId)
  const isDirectId = /^[a-f0-9]{24}$/i.test(search.trim());
  const directIdNotInList =
    isDirectId &&
    !conversations?.some(
      (c) => parseConversationUri(c.resource) === search.trim()
    );

  // Find selected conversation for trigger display
  const selectedConv = conversations?.find(
    (c) => parseConversationUri(c.resource) === value
  );

  // Click outside to close
  useEffect(() => {
    if (!open) return;
    const handler = (e: MouseEvent) => {
      if (
        containerRef.current &&
        !containerRef.current.contains(e.target as Node)
      ) {
        setOpen(false);
      }
    };
    document.addEventListener("mousedown", handler);
    return () => document.removeEventListener("mousedown", handler);
  }, [open]);

  // Focus search when opening
  useEffect(() => {
    if (open) {
      // Small delay so the popover renders before focus
      requestAnimationFrame(() => searchRef.current?.focus());
    }
  }, [open]);

  // Keyboard: Escape to close
  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (e.key === "Escape") {
        setOpen(false);
      }
    },
    []
  );

  const select = useCallback(
    (id: string) => {
      onChange(id);
      setOpen(false);
      setSearch("");
    },
    [onChange]
  );

  return (
    <div ref={containerRef} className="relative" onKeyDown={handleKeyDown} data-testid={testId}>
      {/* Trigger button */}
      <button
        onClick={() => setOpen(!open)}
        className="inline-flex items-center gap-2 rounded-lg border border-input bg-background pe-2 ps-3 py-1.5 text-xs text-foreground transition-colors hover:bg-muted focus:outline-none focus:ring-1 focus:ring-primary"
        data-testid={`${testId}-trigger`}
      >
        <MessageSquare className="h-3 w-3 shrink-0 text-muted-foreground" />
        {selectedConv ? (
          <span className="flex items-center gap-1.5 truncate max-w-[200px]">
            <ConvStateBadge state={selectedConv.conversationState} />
            <span className="truncate">
              {selectedConv.name || selectedConv.agentId || parseConversationUri(selectedConv.resource).substring(0, 10)}
            </span>
            <span className="text-muted-foreground">
              {formatRelativeTime(selectedConv.lastModifiedOn)}
            </span>
          </span>
        ) : (
          <span className="text-muted-foreground">
            {t("logs.allConversations", "All Conversations")}
          </span>
        )}
        {value ? (
          <X
            className="h-3 w-3 shrink-0 text-muted-foreground hover:text-foreground"
            onClick={(e) => {
              e.stopPropagation();
              select("");
            }}
          />
        ) : (
          <ChevronDown className="h-3 w-3 shrink-0 text-muted-foreground" />
        )}
      </button>

      {/* Popover dropdown */}
      {open && (
        <div className="absolute inset-s-0 top-full z-50 mt-1 w-96 max-w-[calc(100vw-2rem)] rounded-xl border border-border bg-card shadow-xl shadow-black/20">
          {/* Search */}
          <div className="flex items-center gap-2 border-b border-border px-3 py-2">
            <Search className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
            <input
              ref={searchRef}
              type="text"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder={t("logs.searchConversations", "Search by ID, agent, user…")}
              className="w-full bg-transparent text-xs text-foreground placeholder:text-muted-foreground focus:outline-none"
              data-testid={`${testId}-search`}
            />
            {search && (
              <button
                onClick={() => setSearch("")}
                className="text-muted-foreground hover:text-foreground"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>

          {/* Options */}
          <div className="max-h-72 overflow-y-auto overscroll-contain" data-testid={`${testId}-list`}>
            {/* "All conversations" option */}
            <button
              onClick={() => select("")}
              className={`flex w-full items-center gap-2 px-3 py-2 text-start text-xs transition-colors hover:bg-muted/50 ${
                !value ? "bg-primary/5 text-primary" : "text-foreground"
              }`}
            >
              {!value && <Check className="h-3 w-3 shrink-0 text-primary" />}
              <MessageSquare className={`h-3.5 w-3.5 shrink-0 ${!value ? "text-primary" : "text-muted-foreground"}`} />
              {t("logs.allConversations", "All Conversations")}
            </button>

            {/* Loading */}
            {convLoading && (
              <div className="flex items-center justify-center py-6">
                <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" />
              </div>
            )}

            {/* Conversation items */}
            {!convLoading &&
              filtered.map((conv) => {
                const convId = parseConversationUri(conv.resource);
                const isSelected = convId === value;
                return (
                  <button
                    key={convId}
                    onClick={() => select(convId)}
                    className={`flex w-full flex-col gap-1 px-3 py-2.5 text-start transition-colors hover:bg-muted/50 ${
                      isSelected ? "bg-primary/5" : ""
                    }`}
                    title={formatAbsoluteTime(conv.createdOn)}
                  >
                    {/* Row 1: State + Agent + Time */}
                    <div className="flex items-center gap-2">
                      {isSelected && <Check className="h-3 w-3 shrink-0 text-primary" />}
                      <ConvStateBadge state={conv.conversationState} />
                      <span className="truncate text-xs font-medium text-foreground">
                        {conv.name || conv.agentId || "Unnamed"}
                      </span>
                      <span className="ms-auto shrink-0 text-[10px] text-muted-foreground">
                        <Clock className="me-0.5 inline h-2.5 w-2.5" />
                        {formatRelativeTime(conv.lastModifiedOn)}
                      </span>
                    </div>
                    {/* Row 2: ID + Steps + User */}
                    <div className="flex items-center gap-2 text-[10px] text-muted-foreground">
                      <span className="font-mono">{convId.substring(0, 12)}…</span>
                      {conv.conversationStepSize != null && (
                        <span>
                          · {t("logs.stepsCount", { count: conv.conversationStepSize, defaultValue: `${conv.conversationStepSize} steps` })}
                        </span>
                      )}
                      {conv.userId && (
                        <span className="truncate">· {conv.userId}</span>
                      )}
                    </div>
                  </button>
                );
              })}

            {/* Direct ID paste option */}
            {directIdNotInList && (
              <button
                onClick={() => select(search.trim())}
                className="flex w-full items-center gap-2 border-t border-border px-3 py-2.5 text-start text-xs text-primary transition-colors hover:bg-primary/5"
              >
                <Search className="h-3.5 w-3.5 shrink-0" />
                {t("logs.useConversationId", { id: search.trim(), defaultValue: `Use ID: ${search.trim()}` })}
              </button>
            )}

            {/* No results */}
            {!convLoading && filtered.length === 0 && !directIdNotInList && (
              <div className="px-3 py-6 text-center text-xs text-muted-foreground">
                <MessageSquare className="mx-auto mb-2 h-6 w-6 text-muted-foreground/30" />
                {t("logs.noConversationsFound", "No conversations found")}
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
