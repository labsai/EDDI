import { formatUsd } from "@eddi/app-kit/lib/utils";
import { displayUserInput } from "@eddi/app-kit/lib/api/conversations";
import { createContext, useContext, useState, useMemo, useCallback, useEffect, useRef, type ReactNode } from "react";
import { useSearchParams } from "react-router-dom";
import { useHasRole } from "@eddi/app-kit/hooks/use-auth";
import { AdminActionsView } from "@/components/audit/admin-actions-view";
import { AuditCheckpointCard } from "@/components/audit/audit-checkpoint-card";
import { useOnboarding } from "@/hooks/use-onboarding";
import { useTranslation } from "react-i18next";
import { formatDateTimeWithZone, toIsoWithOffset } from "@/lib/date-format";
import { useAllAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import {
  ShieldCheck,
  Search,
  Clock,
  DollarSign,
  ChevronDown,
  ChevronRight,
  Loader2,
  Shield,
  RefreshCw,
  Download,
  Bot,
  MessageSquare,
  BarChart3,
  ChevronsUpDown,
  Fingerprint,
  ShieldAlert,
  ShieldX,
  Hand,
} from "lucide-react";
import { extensionTypeForTask, getExtensionIcon } from "@eddi/app-kit/lib/api/extensions";
import { UNKNOWN_RESOURCE_TYPE_ICON } from "@eddi/app-kit/lib/resource-type-icons";
import { useAuditTrail, useAuditTrailByAgent } from "@/hooks/use-audit";
import { useAuditVerification } from "@/hooks/use-audit-verification";
import {
  auditVerdict,
  uncoveredCount,
  unknownKeyCount,
  agentSignatureInvalidCount,
  signatureRemovedCount,
  type AuditEntryStatus,
  type AuditVerificationReport,
} from "@/lib/api/audit-verify";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import type { AuditEntry } from "@eddi/app-kit/lib/api/audit";
import { mergeById } from "@eddi/app-kit/lib/audit-pages";
import { useDeployedAgents } from "@eddi/app-kit/hooks/use-chat";

// ─── Constants ───────────────────────────────────────────────────────────────

/**
 * Badge colours per step kind, keyed by extension type. The icon is NOT here:
 * it comes from the shared resource-type table, so a step looks the same in the
 * audit trail as in the pipeline. (This table used to carry its own icons — and
 * was keyed on "behavior"/"httpcalls"/"propertysetter", which the backend never
 * sends, so those rows all rendered as the default.)
 */
const TASK_BADGE_COLORS: Record<string, { bg: string; text: string }> = {
  "eddi://ai.labs.llm":      { bg: "bg-purple-500/15",  text: "text-purple-400" },
  "eddi://ai.labs.rules":    { bg: "bg-blue-500/15",    text: "text-blue-400" },
  "eddi://ai.labs.output":   { bg: "bg-emerald-500/15", text: "text-emerald-400" },
  "eddi://ai.labs.parser":   { bg: "bg-ochre-500/15",   text: "text-ochre-400" },
  "eddi://ai.labs.apicalls": { bg: "bg-orange-500/15",  text: "text-orange-400" },
  "eddi://ai.labs.property": { bg: "bg-teal-500/15",    text: "text-teal-400" },
  "eddi://ai.labs.mcpcalls": { bg: "bg-rose-500/15",    text: "text-rose-400" },
  "eddi://ai.labs.rag":      { bg: "bg-indigo-500/15",  text: "text-indigo-400" },
};

/** Human-in-the-loop decisions are not a pipeline step; they get the HITL hand. */
const HITL_STYLE = { bg: "bg-warn-500/15", text: "text-warn-500", icon: Hand };

const DEFAULT_STYLE = { bg: "bg-gray-500/15", text: "text-gray-400", icon: UNKNOWN_RESOURCE_TYPE_ICON };

const PAGE_SIZE = 100;

type SearchMode = "agent" | "conversation";

/**
 * Entries the last verification did not prove, by entry id. Read by the task
 * cards so a failed entry is marked where it is shown; a context rather than a
 * prop because the cards sit two component levels below the page.
 */
const AuditProblemsContext = createContext<ReadonlyMap<string, AuditEntryStatus>>(new Map());

// ─── Helpers ─────────────────────────────────────────────────────────────────

function getTaskStyle(taskType: string) {
  if (taskType === "hitl") return HITL_STYLE;
  const extensionType = extensionTypeForTask(taskType);
  const colors = TASK_BADGE_COLORS[extensionType];
  return colors ? { ...colors, icon: getExtensionIcon(extensionType) } : DEFAULT_STYLE;
}

function formatDuration(ms: number): string {
  if (ms < 1000) return `${ms}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
}

function formatCost(cost: number): string {
  if (cost === 0) return "";
  return formatUsd(cost);
}

function groupByStep(entries: AuditEntry[]): Map<number, AuditEntry[]> {
  const groups = new Map<number, AuditEntry[]>();
  for (const entry of entries) {
    const key = entry.stepIndex;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key)!.push(entry);
  }
  return groups;
}

/** Group entries by conversationId (for agent-mode results) */
function groupByConversation(entries: AuditEntry[]): Map<string, AuditEntry[]> {
  const groups = new Map<string, AuditEntry[]>();
  for (const entry of entries) {
    const key = entry.conversationId;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key)!.push(entry);
  }
  return groups;
}

/**
 * Full date, seconds and UTC offset. Audit rows used to show a bare time of day,
 * and conversation headers month/day/hour:minute: no year, no seconds, no zone,
 * on a compliance screen where "when exactly" is the point. The ISO-8601 form
 * is in each timestamp's title.
 */
function formatTimestamp(ts: string): string {
  return formatDateTimeWithZone(ts);
}

function formatFullTimestamp(ts: string): string {
  return formatDateTimeWithZone(ts);
}

// ─── Sub-components ──────────────────────────────────────────────────────────

function JsonBlock({ data, label }: { data: Record<string, unknown> | unknown[] | null; label: string }) {
  const [open, setOpen] = useState(false);
  if (!data || (Array.isArray(data) ? data.length === 0 : Object.keys(data).length === 0)) return null;

  return (
    <div className="mt-2">
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="flex items-center gap-1.5 text-xs font-medium text-foreground/60 hover:text-foreground/80 transition-colors"
        data-testid={`expand-${label}`}
      >
        {open ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5 rtl:rotate-180" />}
        {label}
      </button>
      {open && (
        <pre className="mt-1.5 max-h-64 overflow-auto rounded-lg bg-card/50 p-3 text-xs text-foreground/80 border border-border/50">
          {JSON.stringify(data, null, 2)}
        </pre>
      )}
    </div>
  );
}

/** Render an `hitl.approval` audit entry's decision (verdict / decider /
 *  automated flag / note) as first-class fields — the EU AI Act human-oversight
 *  trail — rather than leaving it buried in the raw output JSON. */
function HitlDecisionSummary({
  output,
  t,
}: {
  output: Record<string, unknown> | null;
  t: ReturnType<typeof useTranslation>["t"];
}) {
  if (!output) return null;
  const verdict = typeof output.verdict === "string" ? output.verdict : undefined;
  const decidedBy = typeof output.decidedBy === "string" ? output.decidedBy : undefined;
  const automated = output.automated === true;
  const note = typeof output.note === "string" ? output.note : undefined;
  if (!verdict && !decidedBy && !note) return null;
  const approved = verdict === "APPROVED";
  const rejected = verdict === "REJECTED";
  return (
    <div className="mt-2 flex flex-wrap items-center gap-1.5" data-testid="hitl-decision-summary">
      {verdict && (
        <span
          className={`inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-semibold ${
            approved
              ? "bg-emerald-500/15 text-emerald-500"
              : rejected
                ? "bg-destructive/15 text-destructive"
                : "bg-foreground/10 text-foreground/70"
          }`}
          data-testid="hitl-verdict"
        >
          {verdict}
        </span>
      )}
      {decidedBy && (
        <span
          className="inline-flex items-center rounded-full bg-foreground/5 px-2 py-0.5 text-[11px] text-foreground/70"
          data-testid="hitl-decided-by"
        >
          {t("audit.decidedBy", "by")} {decidedBy}
        </span>
      )}
      {automated && (
        <span
          className="inline-flex items-center rounded-full bg-sky-500/10 px-2 py-0.5 text-[11px] font-medium text-sky-500"
          data-testid="hitl-automated"
        >
          {t("audit.automated", "automated")}
        </span>
      )}
      {note && <span className="text-[11px] italic text-foreground/60">“{note}”</span>}
    </div>
  );
}

function TaskCard({ entry, t }: { entry: AuditEntry; t: ReturnType<typeof useTranslation>["t"] }) {
  const problem = useContext(AuditProblemsContext).get(entry.id);
  const style = getTaskStyle(entry.taskType);
  const Icon = style.icon;
  const costStr = formatCost(entry.cost);

  return (
    <div
      className="rounded-xl border border-border/50 bg-card p-4 transition-all hover:border-border hover:shadow-sm"
      data-testid={`audit-entry-${entry.id}`}
    >
      {/* Header row */}
      <div className="flex flex-wrap items-center gap-2">
        {/* Task type badge */}
        <span
          className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-semibold ${style.bg} ${style.text}`}
          data-testid="task-type-badge"
        >
          <Icon className="h-3.5 w-3.5" />
          {entry.taskType}
        </span>

        {/* Task ID (dimmed) */}
        <span className="text-xs text-foreground/40 font-mono">{entry.taskId}</span>

        {/* Spacer */}
        <div className="flex-1" />

        {/* Duration pill */}
        <span
          className="inline-flex items-center gap-1 rounded-full bg-foreground/5 px-2 py-0.5 text-xs text-foreground/60"
          data-testid="duration-pill"
        >
          <Clock className="h-3 w-3" />
          {formatDuration(entry.durationMs)}
        </span>

        {/* Cost pill */}
        {costStr && (
          <span
            className="inline-flex items-center gap-1 rounded-full bg-ochre-500/10 px-2 py-0.5 text-xs font-medium text-ochre-500"
            data-testid="cost-pill"
          >
            <DollarSign className="h-3 w-3" />
            {costStr}
          </span>
        )}

        {/* Verification outcome for an entry the backend could not prove. */}
        {(problem === "INVALID" || problem === "AGENT_SIGNATURE_INVALID" || problem === "SIGNATURE_REMOVED") && (
          <span
            className="inline-flex items-center gap-1 rounded-full bg-destructive/10 px-2 py-0.5 text-[11px] font-medium text-destructive"
            data-testid="entry-verify-invalid"
            data-problem={problem}
          >
            <ShieldX className="h-3 w-3" />
            {problem === "AGENT_SIGNATURE_INVALID"
              ? t("audit.verify.entryAgentSignatureInvalid", "Agent signature does not match")
              : problem === "SIGNATURE_REMOVED"
                ? t("audit.verify.entrySignatureRemoved", "Signature missing")
                : t("audit.verify.entryInvalid", "Signature does not match")}
          </span>
        )}
        {problem === "AGENT_KEY_LEGACY" && (
          <span
            className="inline-flex items-center gap-1 rounded-full bg-foreground/5 px-2 py-0.5 text-[11px] font-medium text-foreground/60"
            data-testid="entry-verify-legacy-key"
          >
            <Shield className="h-3 w-3" />
            {t("audit.verify.entryLegacyKey", "Legacy agent key")}
          </span>
        )}
        {problem !== undefined && problem !== "INVALID" && problem !== "SIGNATURE_REMOVED" && problem !== "AGENT_SIGNATURE_INVALID" && problem !== "AGENT_KEY_LEGACY" && (
          <span
            className="inline-flex items-center gap-1 rounded-full bg-warn-500/10 px-2 py-0.5 text-[11px] font-medium text-warn-600 dark:text-warn-400"
            data-testid="entry-verify-unproven"
          >
            <ShieldAlert className="h-3 w-3" />
            {t("audit.verify.entryUnproven", "Not verified")}
          </span>
        )}

        {/* HMAC present. Neutral on purpose: carrying a signature is not the
            same as the signature being valid — that is the banner's verdict. */}
        {entry.hmac && (
          <span
            className="inline-flex items-center gap-1 rounded-full bg-foreground/5 px-2 py-0.5 text-[11px] font-medium text-foreground/60 cursor-help"
            title={`HMAC: ${entry.hmac.slice(0, 16)}…${entry.hmac.slice(-8)}${entry.agentSignature ? `\nAgent Signature: ${entry.agentSignature.slice(0, 16)}…` : ""}`}
            data-testid="hmac-badge"
          >
            <Fingerprint className="h-3 w-3" />
            {t("audit.signed", "Signed")}
          </span>
        )}
      </div>

      {/* HITL human-oversight decision — surface verdict / decider / note as
          first-class fields rather than burying them in the output JSON. */}
      {entry.taskType === "hitl" && <HitlDecisionSummary output={entry.output} t={t} />}

      {/* Actions */}
      {entry.actions && entry.actions.length > 0 && (
        <div className="mt-2 flex flex-wrap gap-1.5">
          {entry.actions.map((action) => (
            <span
              key={action}
              className="rounded-md bg-foreground/5 px-2 py-0.5 text-[11px] font-medium text-foreground/60"
              data-testid="action-badge"
            >
              {action}
            </span>
          ))}
        </div>
      )}

      {/* Environment + timestamp */}
      <div className="mt-2 flex items-center gap-3 text-[11px] text-foreground/40">
        {entry.environment && (
          <span className="rounded bg-foreground/5 px-1.5 py-0.5" data-testid="env-badge">
            {entry.environment}
          </span>
        )}
        <span title={toIsoWithOffset(entry.timestamp)}>{formatTimestamp(entry.timestamp)}</span>
      </div>

      {/* Expandable detail sections */}
      <JsonBlock data={entry.input} label={t("audit.input", "Input")} />
      <JsonBlock data={entry.output} label={t("audit.output", "Output")} />
      <JsonBlock data={entry.llmDetail} label={t("audit.llmDetail", "LLM Detail")} />
      <JsonBlock data={entry.toolCalls as Record<string, unknown> | unknown[] | null} label={t("audit.toolCalls", "Tool Calls")} />
    </div>
  );
}

/** Collapsible step group with animation */
function StepGroup({
  stepIdx,
  stepEntries,
  t,
  defaultOpen = true,
}: {
  stepIdx: number;
  stepEntries: AuditEntry[];
  t: ReturnType<typeof useTranslation>["t"];
  defaultOpen?: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  const stepDuration = stepEntries.reduce((sum, e) => sum + e.durationMs, 0);
  const stepCost = stepEntries.reduce((sum, e) => sum + e.cost, 0);

  return (
    <div className="relative">
      {/* Step header — clickable to collapse */}
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="mb-3 flex w-full items-center gap-3 text-start group"
        data-testid={`step-header-${stepIdx}`}
      >
        <div className="flex h-8 w-8 items-center justify-center rounded-full bg-primary/10 text-sm font-bold text-primary shrink-0">
          {stepIdx}
        </div>
        <div className="flex-1 min-w-0">
          <span className="text-sm font-semibold text-foreground">
            {t("audit.step", "Step")} {stepIdx}
          </span>
          {/* Show user input if available */}
          {stepEntries[0]?.input?.["input:initial"] != null && (
            <p className="text-xs text-muted-foreground mt-0.5 truncate">
              &ldquo;{displayUserInput(String(stepEntries[0].input["input:initial"] as string))}&rdquo;
            </p>
          )}
        </div>
        <div className="flex items-center gap-3 shrink-0">
          {/* Duration for this step */}
          <span className="text-xs text-muted-foreground hidden sm:inline-flex items-center gap-1">
            <Clock className="h-3 w-3" />
            {formatDuration(stepDuration)}
          </span>
          {stepCost > 0 && (
            <span className="text-xs text-ochre-500 hidden sm:inline-flex items-center gap-1">
              <DollarSign className="h-3 w-3" />
              {formatCost(stepCost)}
            </span>
          )}
          <span className="text-xs text-muted-foreground">
            {stepEntries.length} {t("audit.tasks", "tasks")}
          </span>
          <ChevronsUpDown className="h-3.5 w-3.5 text-muted-foreground opacity-0 group-hover:opacity-100 transition-opacity" />
        </div>
      </button>

      {/* Task cards with timeline connector */}
      {open && (
        <div className="relative ms-4 border-s-2 border-border/50 ps-6 space-y-3 animate-in fade-in slide-in-from-top-1 duration-200">
          {stepEntries
            .sort((a, b) => a.taskIndex - b.taskIndex)
            .map((entry) => (
              <div key={entry.id} className="relative">
                {/* Timeline dot */}
                <div className="absolute -inset-s-[31px] top-4 h-2.5 w-2.5 rounded-full border-2 border-border bg-card" />
                <TaskCard entry={entry} t={t} />
              </div>
            ))}
        </div>
      )}
    </div>
  );
}

/** Conversation group wrapper for agent-mode results */
function ConversationGroup({
  conversationId,
  entries,
  t,
}: {
  conversationId: string;
  entries: AuditEntry[];
  t: ReturnType<typeof useTranslation>["t"];
}) {
  const [open, setOpen] = useState(true);
  const stepGroups = useMemo(() => groupByStep(entries), [entries]);
  const { totalDuration, totalCost, signedCount, firstTs } = useMemo(() => {
    let dur = 0, cost = 0, signed = 0;
    let earliest = "";
    for (const e of entries) {
      dur += e.durationMs;
      cost += e.cost;
      if (e.hmac) signed++;
      if (!earliest || e.timestamp < earliest) earliest = e.timestamp;
    }
    return { totalDuration: dur, totalCost: cost, signedCount: signed, firstTs: earliest || undefined };
  }, [entries]);

  return (
    <div className="rounded-xl border border-border bg-card/50 overflow-hidden" data-testid={`conversation-group-${conversationId}`}>
      {/* Conversation header */}
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="flex w-full items-center gap-3 p-4 text-start hover:bg-muted/30 transition-colors group"
      >
        <MessageSquare className="h-4 w-4 text-primary shrink-0" />
        <div className="flex-1 min-w-0">
          <span className="text-sm font-semibold text-foreground font-mono">
            {conversationId.length > 24 ? `${conversationId.slice(0, 12)}…${conversationId.slice(-8)}` : conversationId}
          </span>
          {firstTs && (
            <span className="ms-2 text-xs text-muted-foreground" title={toIsoWithOffset(firstTs)}>
              {formatFullTimestamp(firstTs)}
            </span>
          )}
        </div>
        <div className="flex items-center gap-3 shrink-0">
          <span className="text-xs text-muted-foreground">
            {entries.length} {t("audit.entries", "entries")}
          </span>
          <span className="text-xs text-muted-foreground hidden sm:inline-flex items-center gap-1">
            <Clock className="h-3 w-3" />
            {formatDuration(totalDuration)}
          </span>
          {totalCost > 0 && (
            <span className="text-xs text-ochre-500 hidden sm:inline-flex items-center gap-1">
              <DollarSign className="h-3 w-3" />
              {formatCost(totalCost)}
            </span>
          )}
          {/* Signing summary for this conversation */}
          {signedCount > 0 && (
            <span
              className={`hidden sm:inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-medium ${
                signedCount === entries.length
                  ? "bg-foreground/5 text-foreground/60"
                  : "bg-warn-500/10 text-warn-600 dark:text-warn-400"
              }`}
            >
              <Fingerprint className="h-3 w-3" />
              {signedCount === entries.length
                ? t("audit.allSigned", "All signed")
                : `${signedCount}/${entries.length}`}
            </span>
          )}
          <ChevronDown className={`h-4 w-4 text-muted-foreground transition-transform ${open ? "" : "-rotate-90"}`} />
        </div>
      </button>

      {/* Step groups inside */}
      {open && (
        <div className="border-t border-border/50 p-4 space-y-6">
          {[...stepGroups.entries()]
            .sort(([a], [b]) => a - b)
            .map(([stepIdx, stepEntries]) => (
              <StepGroup key={stepIdx} stepIdx={stepIdx} stepEntries={stepEntries} t={t} />
            ))}
        </div>
      )}
    </div>
  );
}

/** Loading skeleton */
function LoadingSkeleton() {
  return (
    <div className="space-y-4 animate-pulse" data-testid="loading-skeleton">
      {Array.from({ length: 3 }).map((_, i) => (
        <div key={i} className="rounded-xl border border-border bg-card p-4 space-y-3">
          <div className="flex items-center gap-3">
            <div className="h-8 w-8 rounded-full bg-foreground/5" />
            <div className="h-4 w-32 rounded bg-foreground/5" />
            <div className="flex-1" />
            <div className="h-4 w-16 rounded bg-foreground/5" />
          </div>
          <div className="ms-11 space-y-2">
            <div className="h-16 rounded-lg bg-foreground/5" />
            <div className="h-16 rounded-lg bg-foreground/5" />
          </div>
        </div>
      ))}
    </div>
  );
}

// ─── Main Page ───────────────────────────────────────────────────────────────

type AuditView = "trail" | "admin";

/**
 * The audit ledger, in two views: the pipeline trail (what agents did, per agent
 * or conversation) and the administrative actions (who changed what through the
 * REST API — EDDI 6.6+). `?view=admin` opens the second directly, so a link can
 * point at it.
 */
export function AuditPage() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  // GET /auditstore/admin-actions is eddi-admin only. The tab is not offered to
  // anyone else (useHasRole is true for everyone when auth is off); the view's own
  // 401/403 state stays as the fallback for a role the token does not show.
  const isAdmin = useHasRole("eddi-admin");
  const view: AuditView = isAdmin && params.get("view") === "admin" ? "admin" : "trail";
  const select = (next: AuditView) => {
    const updated = new URLSearchParams(params);
    if (next === "admin") updated.set("view", "admin");
    else updated.delete("view");
    setParams(updated, { replace: true });
  };

  const tabs = !isAdmin ? null : (
    <>
      <AuditCheckpointCard />
      <div role="tablist" aria-label={t("audit.views", "Audit views")} className="flex gap-1 border-b border-border">
        {(
          [
            ["trail", t("audit.tabTrail", "Pipeline trail")],
            ["admin", t("audit.tabAdminActions", "Administrative actions")],
          ] as const
        ).map(([key, label]) => (
          <button
            key={key}
            type="button"
            role="tab"
            id={`audit-tab-${key}`}
            aria-selected={view === key}
            aria-controls={`audit-panel-${key}`}
            tabIndex={view === key ? 0 : -1}
            onClick={() => select(key)}
            onKeyDown={(e) => {
              if (e.key === "ArrowRight" || e.key === "ArrowLeft") {
                e.preventDefault();
                const next = key === "trail" ? "admin" : "trail";
                select(next);
                document.getElementById(`audit-tab-${next}`)?.focus();
              }
            }}
            className={`-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
              view === key
                ? "border-primary text-foreground"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
            data-testid={`audit-tab-${key}`}
          >
            {label}
          </button>
        ))}
      </div>
    </>
  );

  if (view === "admin") {
    return (
      <div className="space-y-6" data-testid="audit-page">
        <AuditHeader />
        {tabs}
        <div role="tabpanel" id="audit-panel-admin" aria-labelledby="audit-tab-admin">
          <AdminActionsView />
        </div>
      </div>
    );
  }
  return <AuditTrailView tabs={tabs} />;
}

function AuditHeader({ actions }: { actions?: ReactNode }) {
  const { t } = useTranslation();
  return (
    <div>
      <div className="flex items-center gap-3">
        <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-primary/10">
          <ShieldCheck className="h-5 w-5 text-primary" />
        </div>
        <div className="flex-1">
          <h1 className="text-2xl font-bold text-foreground">
            {t("audit.title", "Audit Trail")}
          </h1>
          <p className="text-sm text-muted-foreground">
            {t("audit.description", "Browse the immutable audit ledger for compliance and debugging.")}
          </p>
        </div>
        {actions}
      </div>
    </div>
  );
}

function AuditTrailView({ tabs }: { tabs: ReactNode | null }) {
  const { t } = useTranslation();

  const maybeAutoStart = useOnboarding((s) => s.maybeAutoStart);
  useEffect(() => { const t = setTimeout(() => maybeAutoStart("audit"), 500); return () => clearTimeout(t); }, [maybeAutoStart]);

  // Default to agent mode (primary), conversation is secondary
  // The search lives in the URL (?mode=&agent=&version=&conversation=) so a
  // reload keeps it and an audit view can be shared. Seeded once from the URL;
  // the effect below writes changes back.
  const [searchParams, setSearchParams] = useSearchParams();
  const [initial] = useState(() => {
    const m: SearchMode = searchParams.get("mode") === "conversation" ? "conversation" : "agent";
    const v = parseInt(searchParams.get("version") ?? "", 10);
    return {
      mode: m,
      // `agentId` is the older name other pages still link with (the Workforce
      // agent panel); `agent` wins and the URL is normalised to it on sync.
      agent: searchParams.get("agent") ?? searchParams.get("agentId") ?? "",
      version: searchParams.get("version") ?? "",
      activeVersion: isNaN(v) ? undefined : v,
      conversation: searchParams.get("conversation") ?? "",
    };
  });
  const [mode, setMode] = useState<SearchMode>(initial.mode);
  const [conversationId, setConversationId] = useState(initial.conversation);
  const [searchValue, setSearchValue] = useState(initial.conversation);

  // Agent mode state — search triggers immediately on selection
  const [selectedAgentId, setSelectedAgentId] = useState(initial.agent);
  const [agentVersion, setAgentVersion] = useState(initial.version);
  const [activeAgentId, setActiveAgentId] = useState(initial.agent);
  const [activeAgentVersion, setActiveAgentVersion] = useState<number | undefined>(
    initial.agent ? initial.activeVersion : undefined,
  );

  useEffect(() => {
    const next = new URLSearchParams();
    if (mode === "conversation") {
      next.set("mode", "conversation");
      if (searchValue) next.set("conversation", searchValue);
    } else {
      if (activeAgentId) next.set("agent", activeAgentId);
      if (activeAgentId && agentVersion) next.set("version", agentVersion);
    }
    setSearchParams(next, { replace: true });
  }, [mode, searchValue, activeAgentId, agentVersion, setSearchParams]);

  const [skip, setSkip] = useState(0);

  // Queries. The NEWEST page (offset 0) has a query of its own that stays
  // mounted however far the user has paged, so auto-refresh and window-focus
  // refetches always re-read the head of the trail — the only place new rows
  // appear. "Load more" pages use a second query at the current offset; it is
  // disabled at offset 0, where it would only duplicate the head query.
  const headConv = useAuditTrail(mode === "conversation" ? searchValue : "", 0, PAGE_SIZE);
  const headAgent = useAuditTrailByAgent(
    mode === "agent" ? activeAgentId : "",
    activeAgentVersion,
    0,
    PAGE_SIZE,
  );
  const pageConv = useAuditTrail(
    mode === "conversation" && skip > 0 ? searchValue : "",
    skip,
    PAGE_SIZE,
  );
  const pageAgent = useAuditTrailByAgent(
    mode === "agent" && skip > 0 ? activeAgentId : "",
    activeAgentVersion,
    skip,
    PAGE_SIZE,
  );
  const headQuery = mode === "conversation" ? headConv : headAgent;
  const pageQuery = mode === "conversation" ? pageConv : pageAgent;

  const headEntries = headQuery.data;
  const pageEntries = pageQuery.data;
  const isLoading = headQuery.isLoading;
  // Without this a 500 rendered the "No audit entries found" empty state — the
  // most misleading possible result on a compliance screen.
  const isError = headQuery.isError || pageQuery.isError;
  const error = headQuery.error ?? pageQuery.error;
  const refetch = () => {
    void headQuery.refetch();
    if (skip > 0) void pageQuery.refetch();
  };
  const isFetching = headQuery.isFetching || pageQuery.isFetching;
  const hasSearched = mode === "conversation" ? !!searchValue : !!activeAgentId;

  // ─── Paging accumulator ──────────────────────────────────────
  // One flat list, deduplicated by entry id. The ledger is newest-first and
  // offset-paged, so every row written after page 1 was read shifts every later
  // page down: a page-per-offset map showed the shifted rows twice. Merging by
  // id makes overlap harmless, and the next offset is simply how many distinct
  // rows are loaded — the loaded rows are always a contiguous run from the head.
  const [loaded, setLoaded] = useState<AuditEntry[]>([]);
  // Whether the last page read (head or "Load more") came back full.
  const [lastPageFull, setLastPageFull] = useState(false);

  // When the newest page (skip 0) last arrived. Only that page can bring rows
  // newer than a verification report; older pages are covered (or not) by
  // `uncoveredCount`.
  const [headFetchedAt, setHeadFetchedAt] = useState(0);
  const trailUpdatedAt = headQuery.dataUpdatedAt;

  // Reset the accumulator whenever the search context changes. `skip` is reset
  // by whatever changes the context (the search handlers *and* the mode
  // toggles) so that it lands in the SAME render batch as the context change.
  useEffect(() => {
    setLoaded([]);
    setLastPageFull(false);
    setHeadFetchedAt(0);
  }, [mode, searchValue, activeAgentId, activeAgentVersion]);

  // The head page: new rows go in front, rows already loaded stay where they are.
  // `skip` is read but deliberately not a dependency: paging must not re-merge
  // the head, and a head refresh after paging must not reset `hasMore`.
  const skipRef = useRef(skip);
  skipRef.current = skip;
  useEffect(() => {
    if (!headEntries) return;
    setLoaded((prev) => mergeById(headEntries, prev));
    if (skipRef.current === 0) setLastPageFull(headEntries.length >= PAGE_SIZE);
    setHeadFetchedAt(trailUpdatedAt);
  }, [headEntries, trailUpdatedAt]);

  // A "Load more" page: appended, minus anything already loaded.
  useEffect(() => {
    if (!pageEntries || skipRef.current === 0) return;
    setLoaded((prev) => mergeById(prev, pageEntries));
    setLastPageFull(pageEntries.length >= PAGE_SIZE);
  }, [pageEntries]);

  const entries = loaded;
  const hasMore = lastPageFull;

  // Skeleton only for the very first page; later pages keep prior rows visible.
  const showInitialLoading = isLoading && entries.length === 0;

  // Group entries by step (conversation mode) or by conversation then step (agent mode)
  const stepGroups = useMemo(() => {
    if (!entries) return new Map<number, AuditEntry[]>();
    return groupByStep(entries);
  }, [entries]);

  const conversationGroups = useMemo(() => {
    if (!entries || mode !== "agent") return new Map<string, AuditEntry[]>();
    return groupByConversation(entries);
  }, [entries, mode]);

  // Summary stats
  const stats = useMemo(() => {
    if (!entries || entries.length === 0) return { count: 0, cost: 0, duration: 0, signed: 0 };
    return {
      count: entries.length,
      cost: entries.reduce((sum, e) => sum + e.cost, 0),
      duration: entries.reduce((sum, e) => sum + e.durationMs, 0),
      signed: entries.filter((e) => !!e.hmac).length,
    };
  }, [entries]);

  // ─── Agent mode: auto-search on selection ────────────────────
  const handleAgentChange = useCallback((newAgentId: string) => {
    setSelectedAgentId(newAgentId);
    setSkip(0);
    if (newAgentId) {
      setActiveAgentId(newAgentId);
      const v = parseInt(agentVersion, 10);
      setActiveAgentVersion(isNaN(v) ? undefined : v);
    } else {
      setActiveAgentId("");
      setActiveAgentVersion(undefined);
    }
  }, [agentVersion]);

  // When version changes and agent is selected, re-search
  const handleVersionChange = useCallback((newVersion: string) => {
    setAgentVersion(newVersion);
    if (selectedAgentId) {
      setSkip(0);
      setActiveAgentId(selectedAgentId);
      const v = parseInt(newVersion, 10);
      setActiveAgentVersion(isNaN(v) ? undefined : v);
    }
  }, [selectedAgentId]);

  // ─── Conversation mode: search on Enter or button ────────────
  const handleConversationSearch = useCallback(() => {
    const trimmed = conversationId.trim();
    if (!trimmed) return;
    setSkip(0);
    setSearchValue(trimmed);
  }, [conversationId]);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (e.key === "Enter") handleConversationSearch();
    },
    [handleConversationSearch],
  );

  // Auto-refresh
  const [autoRefresh, setAutoRefresh] = useState(false);

  // Integrity: asked of the backend, never inferred from `hmac` being present.
  // The report follows the trail rather than running on a timer of its own: it
  // is first requested once the newest page has arrived, and requested again
  // whenever that page is refreshed (auto-refresh, window focus). A report
  // requested before the newest rows were read never checked them, so until its
  // successor lands it may not be shown as verified (`reportStale`).
  const verification = useAuditVerification({
    mode,
    id: mode === "conversation" ? searchValue : activeAgentId,
    agentVersion: activeAgentVersion,
    enabled: headFetchedAt > 0,
  });
  const reportStale = !!verification.data && verification.data.requestedAt < headFetchedAt;
  const { refetch: refetchVerification, isFetching: isVerifying } = verification;
  // Once per head refresh, so a failing verify endpoint is not retried in a loop.
  const verifyRequestedForHead = useRef(0);
  useEffect(() => {
    if (!reportStale || isVerifying || verifyRequestedForHead.current === headFetchedAt) return;
    verifyRequestedForHead.current = headFetchedAt;
    void refetchVerification();
  }, [reportStale, isVerifying, headFetchedAt, refetchVerification]);
  const problemsById = useMemo(() => {
    const map = new Map<string, AuditEntryStatus>();
    for (const problem of verification.data?.problems ?? []) map.set(problem.entryId, problem.status);
    return map;
  }, [verification.data]);
  // Auto-refresh re-reads the head page, wherever the user has paged to.
  const activeQueryFn = headQuery.refetch;
  const autoRefreshRef = useRef(autoRefresh);
  autoRefreshRef.current = autoRefresh;

  useEffect(() => {
    if (!autoRefresh || !hasSearched) return;
    // Refreshes the trail only; the verification follows once it has landed.
    const id = setInterval(() => {
      if (autoRefreshRef.current) activeQueryFn();
    }, 10_000);
    return () => clearInterval(id);
  }, [autoRefresh, hasSearched, activeQueryFn]);

  // Export to JSON
  const handleExport = useCallback(() => {
    if (!entries || entries.length === 0) return;
    const blob = new Blob([JSON.stringify(entries, null, 2)], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `audit-${searchValue || activeAgentId || "export"}-${new Date().toISOString().slice(0, 10)}.json`;
    a.click();
    URL.revokeObjectURL(url);
  }, [entries, searchValue, activeAgentId]);

  // Data for dropdowns
  // Every agent, not just the deployed ones: the ledger outlives deployments,
  // so an agent that was undeployed last week still has an audit trail. The
  // deployed ones are listed first, in their own group.
  const { data: deployedAgents } = useDeployedAgents();
  const { data: allAgentPages } = useAllAgentDescriptors();
  const agentOptions = useMemo(() => {
    const deployedIds = new Set((deployedAgents ?? []).map((a) => a.id));
    const all = allAgentPages ? groupAgentsByName(allAgentPages.pages.flat()) : [];
    const known = new Set(all.map((a) => a.id));
    // An agent in the URL that the list does not (yet) contain must stay selectable.
    const extra = (deployedAgents ?? []).filter((a) => !known.has(a.id));
    const merged = [...all, ...extra].map((a) => ({ id: a.id, name: a.name || a.id }));
    const byName = (x: { name: string }, y: { name: string }) => x.name.localeCompare(y.name);
    return {
      deployed: merged.filter((a) => deployedIds.has(a.id)).sort(byName),
      other: merged.filter((a) => !deployedIds.has(a.id)).sort(byName),
      all: merged,
    };
  }, [deployedAgents, allAgentPages]);

  // Find agent name for display
  const activeAgentName = useMemo(() => {
    if (!activeAgentId) return null;
    return agentOptions.all.find((a) => a.id === activeAgentId)?.name ?? null;
  }, [activeAgentId, agentOptions]);

  return (
    <div className="space-y-6" data-testid="audit-page">
      {/* Header */}
      <AuditHeader
        actions={
          <div className="flex items-center gap-2">
            {/* Export */}
            <button
              type="button"
              onClick={handleExport}
              disabled={entries.length === 0}
              className="inline-flex items-center gap-1.5 rounded-lg border border-input bg-background px-3 py-2 text-sm font-medium text-foreground transition-colors hover:bg-muted disabled:opacity-50"
              data-testid="export-btn"
            >
              <Download className="h-4 w-4" />
              {t("audit.export", "Export")}
            </button>
          </div>
        }
      />
      {tabs}
      <div role={tabs ? "tabpanel" : undefined} id="audit-panel-trail" aria-labelledby={tabs ? "audit-tab-trail" : undefined} className="space-y-6">

      {/* Search bar */}
      <div className="rounded-xl border border-border bg-card p-4">
        {/* Mode toggle */}
        <div className="mb-3 flex items-center gap-2" data-tour="audit-mode-toggle">
          <button
            type="button"
            onClick={() => {
              setMode("agent");
              setSkip(0);
            }}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-all ${
              mode === "agent"
                ? "bg-primary text-primary-foreground shadow-sm"
                : "bg-foreground/5 text-foreground/60 hover:text-foreground/80"
            }`}
            data-testid="mode-agent"
          >
            <Bot className="h-3.5 w-3.5" />
            {t("audit.byAgent", "By Agent")}
          </button>
          <button
            type="button"
            onClick={() => {
              setMode("conversation");
              setSkip(0);
            }}
            className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-all ${
              mode === "conversation"
                ? "bg-primary text-primary-foreground shadow-sm"
                : "bg-foreground/5 text-foreground/60 hover:text-foreground/80"
            }`}
            data-testid="mode-conversation"
          >
            <MessageSquare className="h-3.5 w-3.5" />
            {t("audit.byConversation", "By Conversation")}
          </button>
        </div>

        {/* Input fields */}
        <div className="flex items-center gap-3">
          {mode === "agent" ? (
            <>
              <div className="relative flex-1">
                <select
                  value={selectedAgentId}
                  onChange={(e) => handleAgentChange(e.target.value)}
                  className="w-full appearance-none rounded-lg border border-border bg-background pe-8 ps-3 py-2 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
                  data-testid="agent-input"
                >
                  <option value="">{t("audit.selectAgent", "Select an agent…")}</option>
                  {agentOptions.deployed.length > 0 && (
                    <optgroup label={t("audit.agentsDeployed", "Deployed")}>
                      {agentOptions.deployed.map((agent) => (
                        <option key={agent.id} value={agent.id}>
                          {agent.name}
                        </option>
                      ))}
                    </optgroup>
                  )}
                  {agentOptions.other.length > 0 && (
                    <optgroup label={t("audit.agentsNotDeployed", "Not deployed")}>
                      {agentOptions.other.map((agent) => (
                        <option key={agent.id} value={agent.id}>
                          {agent.name}
                        </option>
                      ))}
                    </optgroup>
                  )}
                </select>
                <ChevronDown className="pointer-events-none absolute inset-e-2.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
              </div>
              <input
                type="text"
                value={agentVersion}
                onChange={(e) => handleVersionChange(e.target.value)}
                placeholder={t("audit.versionPlaceholder", "Version (optional)")}
                className="w-36 rounded-lg border border-border bg-background px-3 py-2 text-sm placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
                data-testid="version-input"
              />
            </>
          ) : (
            <>
              <input
                type="text"
                value={conversationId}
                onChange={(e) => setConversationId(e.target.value)}
                onKeyDown={handleKeyDown}
                placeholder={t("audit.conversationIdPlaceholder", "Enter conversation ID...")}
                className="flex-1 rounded-lg border border-border bg-background px-3 py-2 text-sm placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
                data-testid="conversation-input"
              />
              <button
                type="button"
                onClick={handleConversationSearch}
                disabled={!conversationId.trim()}
                className="inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 active:scale-[0.98] disabled:opacity-50 disabled:cursor-not-allowed"
                data-testid="search-button"
              >
                <Search className="h-4 w-4" />
                {t("audit.search", "Search")}
              </button>
            </>
          )}
          {/* Auto-refresh toggle */}
          {hasSearched && (
            <button
              type="button"
              onClick={() => setAutoRefresh((p) => !p)}
              className={`inline-flex items-center gap-1.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors ${
                autoRefresh
                  ? "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400"
                  : "bg-foreground/5 text-muted-foreground hover:text-foreground"
              }`}
              title={t("audit.autoRefreshToggle", "Toggle auto-refresh (every 10s)")}
              data-testid="auto-refresh-toggle"
            >
              <RefreshCw className={`h-4 w-4 ${autoRefresh ? "animate-spin" : ""}`} />
              {autoRefresh ? t("audit.autoRefreshOn", "Auto") : t("audit.autoRefreshOff", "Auto")}
            </button>
          )}
        </div>
      </div>

      {/* Summary strip */}
      {hasSearched && entries.length > 0 && (
        <div className="flex items-center gap-4 rounded-xl border border-border bg-card px-4 py-3" data-testid="summary-strip">
          {/* Context label */}
          {activeAgentName && mode === "agent" && (
            <>
              <div className="flex items-center gap-2 text-sm">
                <Bot className="h-4 w-4 text-primary" />
                <span className="font-semibold text-foreground">{activeAgentName}</span>
              </div>
              <div className="h-4 w-px bg-border" />
            </>
          )}
          <div className="flex items-center gap-2 text-sm">
            <BarChart3 className="h-4 w-4 text-primary" />
            <span className="font-semibold text-foreground">{stats.count}</span>
            <span className="text-muted-foreground">{t("audit.entries", "entries")}</span>
          </div>
          <div className="h-4 w-px bg-border" />
          <div className="flex items-center gap-2 text-sm">
            <Clock className="h-4 w-4 text-muted-foreground" />
            <span className="font-semibold text-foreground">{formatDuration(stats.duration)}</span>
            <span className="text-muted-foreground">{t("audit.totalDuration", "total")}</span>
          </div>
          {stats.cost > 0 && (
            <>
              <div className="h-4 w-px bg-border" />
              <div className="flex items-center gap-2 text-sm">
                <DollarSign className="h-4 w-4 text-ochre-500" />
                <span className="font-semibold text-ochre-500">{formatCost(stats.cost)}</span>
                <span className="text-muted-foreground">{t("audit.totalCost", "total cost")}</span>
              </div>
            </>
          )}
          {mode === "agent" && conversationGroups.size > 0 && (
            <>
              <div className="h-4 w-px bg-border" />
              <div className="flex items-center gap-2 text-sm">
                <MessageSquare className="h-4 w-4 text-muted-foreground" />
                <span className="font-semibold text-foreground">{conversationGroups.size}</span>
                <span className="text-muted-foreground">{t("audit.conversations", "conversations")}</span>
              </div>
            </>
          )}
          {isFetching && <Loader2 className="ms-auto h-4 w-4 animate-spin text-muted-foreground" />}
        </div>
      )}

      {/* Integrity banner — the backend's verification, not a count of hmac fields */}
      {hasSearched && entries.length > 0 && (
        <IntegrityBanner
          report={verification.data}
          isLoading={verification.isLoading}
          isError={verification.isError}
          stale={reportStale}
          onRetry={() => void verification.refetch()}
          signed={stats.signed}
          total={stats.count}
        />
      )}

      {/* Loading state — only for the first page; later pages keep prior rows. */}
      {showInitialLoading && hasSearched && <LoadingSkeleton />}

      {/* Empty state - no search yet */}
      {!hasSearched && (
        <div className="flex flex-col items-center justify-center rounded-xl border border-dashed border-border bg-card/50 py-16" data-testid="empty-state">
          <ShieldCheck className="h-12 w-12 text-muted-foreground/30" />
          <p className="mt-4 text-sm font-medium text-foreground/60">
            {mode === "agent"
              ? t("audit.emptyAgent", "Select an agent to view its audit trail")
              : t("audit.empty", "Search for audit entries")}
          </p>
          <p className="mt-1 text-xs text-muted-foreground">
            {mode === "agent"
              ? t("audit.emptyAgentHint", "Choose a deployed agent from the dropdown above to see all its audit records.")
              : t("audit.emptyHint", "Enter a conversation ID above to browse the audit trail.")}
          </p>
        </div>
      )}

      {/* Empty state - no results */}
      {hasSearched && !isLoading && isError && entries.length === 0 && (
        <ErrorState
          error={error}
          message={t("common.error")}
          onRetry={() => refetch()}
          retryLabel={t("common.retry")}
        />
      )}

      {/* Rows already loaded: report the failure without hiding them. */}
      {hasSearched && !isLoading && isError && entries.length > 0 && (
        <RefetchErrorNotice onRetry={() => refetch()} />
      )}

      {hasSearched && !isLoading && !isError && entries.length === 0 && (
        <div className="flex flex-col items-center justify-center rounded-xl border border-dashed border-border bg-card/50 py-16">
          <ShieldCheck className="h-12 w-12 text-muted-foreground/30" />
          <p className="mt-4 text-sm font-medium text-foreground/60">
            {t("audit.noResults", "No audit entries found")}
          </p>
          <p className="mt-1 text-xs text-muted-foreground">
            {t("audit.noResultsHint", "Try a different ID or check that the conversation has been processed.")}
          </p>
        </div>
      )}

      {/* Timeline view */}
      {hasSearched && entries.length > 0 && (
        <AuditProblemsContext.Provider value={problemsById}>
        <div className="space-y-4" data-testid="audit-timeline">
          {mode === "agent" && conversationGroups.size > 0 ? (
            /* Agent mode with multiple conversations — group by conversation */
            [...conversationGroups.entries()].map(([convId, convEntries]) => (
              <ConversationGroup
                key={convId}
                conversationId={convId}
                entries={convEntries}
                t={t}
              />
            ))
          ) : (
            /* Conversation mode or single conversation in agent mode — flat step view */
            [...stepGroups.entries()]
              .sort(([a], [b]) => a - b)
              .map(([stepIdx, stepEntries]) => (
                <StepGroup
                  key={stepIdx}
                  stepIdx={stepIdx}
                  stepEntries={stepEntries}
                  t={t}
                />
              ))
          )}

          {/* Load more */}
          {hasMore && (
            <div className="flex justify-center">
              <button
                type="button"
                onClick={() => setSkip(entries.length)}
                className="rounded-lg bg-foreground/5 px-6 py-2 text-sm font-medium text-foreground/60 transition-all hover:bg-foreground/10 hover:text-foreground/80"
                data-testid="load-more"
              >
                {t("audit.loadMore", "Load more")}
              </button>
            </div>
          )}
        </div>
        </AuditProblemsContext.Provider>
      )}
      </div>
    </div>
  );
}

/**
 * The integrity verdict for what the screen shows.
 *
 * Green only for a report the backend produced and `auditVerdict` calls
 * verified. Loading, a failed request, a deployment without a signing key and
 * anything not fully proven are all explicitly NOT green: on a compliance
 * screen "we could not check" must never read as "checked and fine".
 */
function IntegrityBanner({
  report,
  isLoading,
  isError,
  onRetry,
  stale,
  signed,
  total,
}: {
  report: AuditVerificationReport | undefined;
  isLoading: boolean;
  isError: boolean;
  onRetry: () => void;
  /** The trail on screen was read after this report was requested. */
  stale: boolean;
  signed: number;
  total: number;
}) {
  const { t } = useTranslation();
  const signatureLine = t("audit.verify.signatureCount", {
    count: signed,
    total,
    defaultValue: "{{count}} of {{total}} loaded entries carry a signature.",
  });

  const verifying = (
    <div className="flex items-center gap-3 rounded-xl border border-border bg-card px-4 py-3" data-testid="integrity-banner" data-verdict="loading">
      <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" />
      <p className="text-sm text-muted-foreground">{t("audit.verify.loading", "Verifying signatures…")}</p>
    </div>
  );

  if (isLoading) return verifying;

  if (isError || !report) {
    return (
      <div className="flex items-center gap-3 rounded-xl border border-border bg-card px-4 py-3" data-testid="integrity-banner" data-verdict="error">
        <Shield className="h-4 w-4 shrink-0 text-muted-foreground" />
        <div className="min-w-0 flex-1">
          <p className="text-sm font-medium text-foreground/70">
            {t("audit.verify.errorTitle", "Integrity not verified")}
          </p>
          <p className="text-xs text-muted-foreground">
            {t("audit.verify.errorDesc", "The verification request failed, so nothing here has been checked.")} {signatureLine}
          </p>
        </div>
        <button
          type="button"
          onClick={onRetry}
          className="shrink-0 text-xs font-medium text-primary hover:underline"
          data-testid="integrity-retry"
        >
          {t("common.retry", "Retry")}
        </button>
      </div>
    );
  }

  const verdict = auditVerdict(report, total);
  const uncovered = uncoveredCount(report, total);
  const checked = t("audit.verify.checked", {
    count: report.entriesChecked,
    defaultValue: "Checked the {{count}} most recent entries.",
  });

  // A clean report over rows it never saw proves nothing about them: wait for
  // the re-verification the page has already requested. (A disproven signature
  // stays disproven however many rows arrive after it, so other verdicts show.)
  if (verdict === "verified" && stale) return verifying;

  if (verdict === "verified") {
    return (
      <div className="flex items-center gap-3 rounded-xl border border-emerald-500/30 bg-emerald-500/5 px-4 py-3" data-testid="integrity-banner" data-verdict="verified">
        <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-emerald-500/15">
          <Fingerprint className="h-4 w-4 text-emerald-500" />
        </div>
        <div className="min-w-0 flex-1">
          <p className="text-sm font-medium text-emerald-700 dark:text-emerald-400">
            {t("audit.verify.verifiedTitle", "Signatures verified")}
          </p>
          <p className="text-xs text-emerald-600/70 dark:text-emerald-400/60">
            {checked}{" "}
            {report.chainStatus === "INTACT"
              ? t("audit.verify.chainIntact", "No entry is missing from the sequence.")
              : t("audit.verify.chainNotApplicable", "Across conversations only signatures are checked, not the sequence.")}
          </p>
          {(report.agentSignatureLegacy ?? 0) > 0 && (
            <p className="text-xs text-emerald-600/70 dark:text-emerald-400/60" data-testid="integrity-legacy-keys">
              {t(
                "audit.verify.legacyAgentKeys",
                "Some agent signatures were made with a legacy key: one the agent has superseded, or one below the minimum algorithm now in force. They verify; the entries are marked.",
              )}
            </p>
          )}
        </div>
        <div className="flex shrink-0 items-center gap-1.5 rounded-full bg-emerald-500/10 px-2.5 py-1">
          <ShieldCheck className="h-3.5 w-3.5 text-emerald-500" />
          <span className="text-xs font-semibold text-emerald-600 dark:text-emerald-400">
            {t("audit.verify.verifiedBadge", "VERIFIED")}
          </span>
        </div>
      </div>
    );
  }

  if (verdict === "tampered") {
    const agentSignatures = agentSignatureInvalidCount(report);
    const removed = signatureRemovedCount(report);
    const disproven = Math.max(
      0,
      report.invalid - Math.min(report.recoverySkipped, report.invalid) - unknownKeyCount(report) - agentSignatures - removed,
    );
    return (
      <div className="flex items-start gap-3 rounded-xl border border-destructive/40 bg-destructive/5 px-4 py-3" data-testid="integrity-banner" data-verdict="tampered" role="alert">
        <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-destructive/15">
          <ShieldX className="h-4 w-4 text-destructive" />
        </div>
        <div className="min-w-0 flex-1 space-y-0.5">
          <p className="text-sm font-medium text-destructive">
            {t("audit.verify.tamperedTitle", "Integrity check failed")}
          </p>
          {disproven > 0 && (
            <p className="text-xs text-foreground" data-testid="tampered-content">
              {t("audit.verify.tamperedInvalid", {
                count: disproven,
                defaultValue: "{{count}} entry signature(s) do not match their content — the entries were changed after they were written.",
              })}
            </p>
          )}
          {removed > 0 && (
            <p className="text-xs text-foreground" data-testid="tampered-signature-removed">
              {t("audit.verify.tamperedSignatureRemoved", {
                count: removed,
                defaultValue: "{{count}} entry(ies) carry no signature although signing was already on when they were written. Either someone removed the signature in the database, or a server ran without the signing key at that time. Check that every server has the same key; if it had, treat these entries as altered.",
              })}
            </p>
          )}
          {agentSignatures > 0 && (
            <p className="text-xs text-foreground" data-testid="tampered-agent-signature">
              {t("audit.verify.tamperedAgentSignature", {
                count: agentSignatures,
                defaultValue: "{{count}} agent signature(s) do not verify — the content is intact, but the signature was altered or forged.",
              })}
            </p>
          )}
          {report.chainStatus === "BROKEN" && (
            <p className="text-xs text-foreground" data-testid="tampered-chain">
              {t("audit.verify.tamperedChain", {
                sequences: report.missingSequences.slice(0, 10).join(", "),
                defaultValue: "Entries are missing from the sequence ({{sequences}}) — the record has been shortened.",
              })}
            </p>
          )}
          <p className="text-xs text-muted-foreground">{checked}</p>
        </div>
      </div>
    );
  }

  if (verdict === "signing-disabled") {
    return (
      <div className="flex items-center gap-3 rounded-xl border border-border bg-card px-4 py-3" data-testid="integrity-banner" data-verdict="signing-disabled">
        <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-foreground/5">
          <Shield className="h-4 w-4 text-muted-foreground" />
        </div>
        <div className="min-w-0 flex-1">
          <p className="text-sm font-medium text-foreground/70">
            {t("audit.verify.disabledTitle", "Signatures cannot be verified")}
          </p>
          <p className="text-xs text-muted-foreground">
            {t("audit.integrityNoneDesc", "Configure a vault master key to enable automatic HMAC-SHA256 signing on all future audit entries.")}
          </p>
        </div>
      </div>
    );
  }

  // unverified — nothing disproven, but not everything proven either
  const reasons: string[] = [];
  // Which reasons apply, as ids a test can assert without matching translated copy.
  const reasonIds: string[] = [];
  if (report.unsigned > 0) {
    reasonIds.push("unsigned");
    reasons.push(t("audit.verify.reasonUnsigned", { count: report.unsigned, defaultValue: "{{count}} unsigned entry(ies)" }));
  }
  const unknown = unknownKeyCount(report);
  if (unknown > 0) {
    reasonIds.push("unknown-key");
    reasons.push(t("audit.verify.reasonUnknownKey", { count: unknown, defaultValue: "{{count}} signed with a key this deployment no longer holds" }));
  }
  if (report.agentSignatureUnproven > 0) {
    reasonIds.push("agent-signature");
    reasons.push(
      t("audit.verify.reasonAgentSignature", {
        count: report.agentSignatureUnproven,
        defaultValue: "{{count}} entry(ies) whose agent signature is missing, revoked or can no longer be checked",
      }),
    );
  }
  if (report.recoverySkipped > 0) {
    reasonIds.push("skipped");
    reasons.push(t("audit.verify.reasonSkipped", { count: report.recoverySkipped, defaultValue: "{{count}} older entry(ies) not checked" }));
  }
  if (report.chainStatus === "INCOMPLETE" || report.chainStatus === "UNAVAILABLE") {
    reasonIds.push("chain");
    reasons.push(t("audit.verify.reasonChain", "the sequence could not be fully established"));
  }
  if ((report.duplicateSequences?.length ?? 0) > 0) {
    reasonIds.push("duplicates");
    reasons.push(t("audit.verify.reasonDuplicates", "duplicate sequence numbers"));
  }
  if (uncovered > 0) {
    reasonIds.push("uncovered");
    reasons.push(t("audit.verify.reasonUncovered", { count: uncovered, defaultValue: "{{count}} loaded entry(ies) older than the checked window" }));
  }
  return (
    <div className="flex items-start gap-3 rounded-xl border border-warn-500/30 bg-warn-500/5 px-4 py-3" data-testid="integrity-banner" data-verdict="unverified">
      <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-warn-500/15">
        <ShieldAlert className="h-4 w-4 text-warn-500" />
      </div>
      <div className="min-w-0 flex-1 space-y-0.5">
        <p className="text-sm font-medium text-warn-700 dark:text-warn-400">
          {t("audit.verify.unverifiedTitle", "Not fully verified")}
        </p>
        <p className="text-xs text-warn-600/80 dark:text-warn-400/70" data-testid="unverified-reasons" data-reasons={reasonIds.join(" ")}>
          {t("audit.verify.unverifiedDesc", {
            reasons: reasons.join("; "),
            defaultValue: "No signature was disproven, but not everything could be checked: {{reasons}}.",
          })}
        </p>
        <p className="text-xs text-muted-foreground">{checked}</p>
      </div>
    </div>
  );
}
