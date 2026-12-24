import { useState, useCallback, useEffect, useId, useRef } from "react";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { useTranslation } from "react-i18next";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import {
  ChevronDown,
  ChevronRight,
  Plus,
  Trash2,
  X,
  ShieldCheck,
  Zap,
  Search,
  Loader2,
  AlertCircle,
  RefreshCw,
  ListPlus,
  ListMinus,
  Check,
  FileText,
  AlertTriangle,
  RotateCcw,
  ArrowRightLeft,
  FileOutput,
  MessageCircle,
  Code2,
  ServerCog,
} from "lucide-react";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { useOwningAgentId } from "@/hooks/use-owning-agent";
import { ConnectionReferenceWarning } from "@eddi/app-kit/components/shared/connection-reference-warning";
import {
  discoverMcpTools,
  type McpToolInfo,
} from "@/lib/api/mcp-discover";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { RenamableKeyInput } from "@eddi/app-kit/components/editors/renamable-key-input";
import {
  formatJsonArgument,
  hasOwnKey,
  nextFreeKey,
  parseJsonArgument,
  renameKey,
  toolArgumentKind,
  type ToolArgumentKind,
} from "@eddi/app-kit/components/editors/editor-value-utils";
import { cn } from "@eddi/app-kit/lib/utils";
import {
  PropertyInstructionsEditor,
  OutputBuildInstructionsEditor,
  QrBuildInstructionsEditor,
  type PropertyInstruction,
  type OutputBuildingInstruction,
  type QuickRepliesBuildingInstruction,
} from "@eddi/app-kit/components/editors/apicalls-editor";

// ─── Types matching McpCallsConfiguration backend model ──────────────────────

/** Mirrors the shared RetryConfiguration backend model. */
export interface McpRetryConfiguration {
  maxAttempts?: number;
  backoffDelayMs?: number;
  backoffMultiplier?: number;
  maxBackoffDelayMs?: number;
}

/** Base PreRequest — MCP only uses property instructions. */
export interface McpPreRequest {
  propertyInstructions?: PropertyInstruction[];
}

/** Base PostResponse — property instructions plus output/QR building. */
export interface McpPostResponse {
  propertyInstructions?: PropertyInstruction[];
  outputBuildInstructions?: OutputBuildingInstruction[];
  qrBuildInstructions?: QuickRepliesBuildingInstruction[];
}

export interface McpCall {
  name?: string;
  description?: string;
  actions?: string[];
  toolName?: string;
  toolArguments?: Record<string, unknown>;
  saveResponse?: boolean;
  responseObjectName?: string;
  continueOnError?: boolean;
  /**
   * How much of the tool result is kept in conversation memory, in characters
   * (EDDI 6.6+). A longer result is truncated before it is stored. Unset or
   * ≤ 0 means the server default, {@link DEFAULT_MCP_MAX_RESPONSE_SIZE}.
   */
  maxResponseSizeInBytes?: number;
  retry?: McpRetryConfiguration;
  preRequest?: McpPreRequest;
  postResponse?: McpPostResponse;
}

export interface McpCallsConfig {
  name?: string;
  mcpServerUrl?: string;
  transport?: string;
  apiKey?: string;
  timeoutMs?: number;
  toolsWhitelist?: string[];
  toolsBlacklist?: string[];
  /** Give the agent two extra tools that list and read the server's MCP resources. Absent or false: none. */
  exposeResources?: boolean;
  /** Take the server's read-only marks at their word, so approvals can name them as `mcp.readonly:*`. Absent or false: ignored. */
  trustToolHints?: boolean;
  mcpCalls?: McpCall[];
}

// ─── Sub-components ──────────────────────────────────────────────────────────

/**
 * One MCP tool argument.
 *
 * A string is a Qute template the engine renders; any other JSON value is sent
 * to the tool as-is (`McpCallsTask`). The value input used to be
 * `String(value)` written back as a string, so a stored `5` was saved as `"5"`
 * and an object as `"[object Object]"` the first time the row was touched.
 * The row now edits a non-string as JSON and keeps its type.
 */
function ToolArgumentRow({
  name,
  value,
  readOnly,
  isNameAvailable,
  onRename,
  onValueChange,
  onRemove,
  testId,
}: {
  name: string;
  value: unknown;
  readOnly?: boolean;
  isNameAvailable: (next: string) => boolean;
  onRename: (next: string) => void;
  onValueChange: (next: unknown) => void;
  onRemove: () => void;
  testId: string;
}) {
  const { t } = useTranslation();
  const [kind, setKind] = useState<ToolArgumentKind>(() => toolArgumentKind(value));
  const [jsonDraft, setJsonDraft] = useState(() => formatJsonArgument(value));
  const [jsonInvalid, setJsonInvalid] = useState(false);

  // A value replaced from outside (version switch, JSON tab) resets the row.
  const lastValue = useRef(value);
  useEffect(() => {
    if (Object.is(value, lastValue.current)) return;
    lastValue.current = value;
    setKind(toolArgumentKind(value));
    setJsonDraft(formatJsonArgument(value));
    setJsonInvalid(false);
  }, [value]);

  const emit = (next: unknown) => {
    lastValue.current = next;
    onValueChange(next);
  };

  const switchKind = (next: ToolArgumentKind) => {
    setKind(next);
    setJsonInvalid(false);
    if (next === "json") {
      // "5" becomes 5, "true" becomes true; text that is not JSON stays a
      // JSON string until it is edited into something else.
      const text = typeof value === "string" ? value : formatJsonArgument(value);
      const parsed = parseJsonArgument(text);
      const nextValue = parsed.ok ? parsed.value : text;
      setJsonDraft(formatJsonArgument(nextValue));
      emit(nextValue);
    } else {
      emit(typeof value === "string" ? value : formatJsonArgument(value));
    }
  };

  const inputClass =
    "h-7 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";

  return (
    <div className="flex items-center gap-1.5" data-testid={testId}>
      <RenamableKeyInput
        value={name}
        onRename={onRename}
        isAvailable={isNameAvailable}
        readOnly={readOnly}
        aria-label={t("mcpcallsEditor.argumentName", "Argument name")}
        className="h-7 w-28 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        data-testid={`${testId}-name`}
      />
      <select
        value={kind}
        onChange={(e) => switchKind(e.target.value as ToolArgumentKind)}
        disabled={readOnly}
        aria-label={t("mcpcallsEditor.argumentType", "Argument type")}
        className="h-7 rounded border border-input bg-background px-1 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
        data-testid={`${testId}-kind`}
      >
        <option value="text">{t("mcpcallsEditor.argumentText", "Text")}</option>
        <option value="json">JSON</option>
      </select>
      {kind === "text" ? (
        <input
          type="text"
          value={typeof value === "string" ? value : formatJsonArgument(value)}
          onChange={(e) => emit(e.target.value)}
          readOnly={readOnly}
          placeholder="{memory.current.input}"
          className={inputClass}
          data-testid={`${testId}-value`}
        />
      ) : (
        <input
          type="text"
          value={jsonDraft}
          onChange={(e) => {
            setJsonDraft(e.target.value);
            const parsed = parseJsonArgument(e.target.value);
            setJsonInvalid(!parsed.ok);
            // Only valid JSON is stored; the last valid value stays until then.
            if (parsed.ok) emit(parsed.value);
          }}
          readOnly={readOnly}
          placeholder='5, true, {"limit": 10}'
          aria-invalid={jsonInvalid || undefined}
          title={jsonInvalid ? t("mcpcallsEditor.argumentInvalidJson", "Not valid JSON — the last valid value is kept") : undefined}
          className={cn(inputClass, jsonInvalid && "border-destructive focus:ring-destructive")}
          data-testid={`${testId}-value`}
        />
      )}
      {!readOnly && (
        <button
          type="button"
          onClick={onRemove}
          aria-label={t("mcpcallsEditor.removeArgument", "Remove argument")}
          className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
        >
          <X className="h-3 w-3" />
        </button>
      )}
    </div>
  );
}

function TagListInput({
  label,
  tags,
  onChange,
  readOnly,
  placeholder,
  testId,
}: {
  label: string;
  tags: string[];
  onChange: (t: string[]) => void;
  readOnly?: boolean;
  placeholder?: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const [input, setInput] = useState("");

  const add = () => {
    const trimmed = input.trim();
    if (trimmed && !tags.includes(trimmed)) {
      onChange([...tags, trimmed]);
      setInput("");
    }
  };

  return (
    <div className="space-y-1.5" data-testid={testId}>
      <label className="block text-xs font-medium text-muted-foreground">
        {label}
      </label>
      <div className="flex flex-wrap gap-1.5">
        {tags.map((tag, i) => (
          <span
            key={i}
            className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary"
          >
            {tag}
            {!readOnly && (
              <button
                type="button"
                onClick={() => onChange(tags.filter((_, j) => j !== i))}
                className="rounded p-0.5 hover:bg-primary/20 transition-colors"
                aria-label={t("common.removeItem", { item: tag, defaultValue: "Remove {{item}}" })}
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </span>
        ))}
        {tags.length === 0 && (
          <span className="text-xs text-muted-foreground italic">—</span>
        )}
      </div>
      {!readOnly && (
        <div className="flex gap-1.5">
          <input
            type="text"
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={(e) => {
              if (isImeComposing(e)) return;
              if (e.key === "Enter") {
                e.preventDefault();
                add();
              }
            }}
            placeholder={placeholder}
            className="h-8 flex-1 rounded-md border border-input bg-background px-2 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
          <button
            aria-label={t("common.add", "Add")}
            type="button"
            onClick={add}
            className="inline-flex h-8 items-center gap-1 rounded-md border border-input px-2 text-xs font-medium text-foreground transition-colors hover:bg-secondary"
          >
            <Plus className="h-3 w-3" />
          </button>
        </div>
      )}
    </div>
  );
}

/** Wrapper around EditorSection that auto-opens when forceOpen transitions to true */
function McpSection({
  forceOpen,
  defaultOpen = true,
  ...rest
}: React.ComponentProps<typeof EditorSection> & { forceOpen?: boolean }) {
  const [autoOpened, setAutoOpened] = useState(false);

  useEffect(() => {
    if (forceOpen) setAutoOpened(true);
  }, [forceOpen]);

  return <EditorSection defaultOpen={autoOpened || defaultOpen} {...rest} />;
}

// ─── Discovered Tools Panel ──────────────────────────────────────────────────

function DiscoveredToolsPanel({
  tools,
  whitelist,
  blacklist,
  onAddWhitelist,
  onAddBlacklist,
  readOnly,
}: {
  tools: McpToolInfo[];
  whitelist: string[];
  blacklist: string[];
  onAddWhitelist: (name: string) => void;
  onAddBlacklist: (name: string) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div
      className="space-y-1.5 rounded-lg border border-border bg-card/50 p-3"
      data-testid="discovered-tools-panel"
    >
      <p className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
        {t("mcpcallsEditor.discoveredTools", "Available Tools")} ({tools.length})
      </p>
      <div className="grid gap-1.5">
        {tools.map((tool) => {
          const inWhitelist = whitelist.includes(tool.name);
          const inBlacklist = blacklist.includes(tool.name);

          return (
            <div
              key={tool.name}
              className="group flex items-start gap-2 rounded-md border border-border/50 bg-background px-2.5 py-1.5 transition-colors hover:border-border"
              data-testid="discovered-tool-item"
            >
              <div className="min-w-0 flex-1">
                <p className="font-mono text-xs font-semibold text-foreground">
                  {tool.name}
                </p>
                {tool.description && (
                  <p className="text-[10px] text-muted-foreground leading-tight mt-0.5">
                    {tool.description}
                  </p>
                )}
              </div>
              {!readOnly && (
                <div className="flex shrink-0 items-center gap-1">
                  {inWhitelist ? (
                    <span className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-emerald-600 bg-emerald-50 dark:text-emerald-400 dark:bg-emerald-950/50">
                      <Check className="h-2.5 w-2.5" />
                      {t("mcpcallsEditor.whitelisted", "Whitelisted")}
                    </span>
                  ) : (
                    <button
                      type="button"
                      onClick={() => onAddWhitelist(tool.name)}
                      className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-emerald-600 hover:bg-emerald-50 dark:text-emerald-400 dark:hover:bg-emerald-950/50 transition-colors"
                      title={t("mcpcallsEditor.addToWhitelist", "Add to whitelist")}
                    >
                      <ListPlus className="h-3 w-3" />
                      {t("mcpcallsEditor.addWhitelist", "Whitelist")}
                    </button>
                  )}
                  {inBlacklist ? (
                    <span className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-red-600 bg-red-50 dark:text-red-400 dark:bg-red-950/50">
                      <Check className="h-2.5 w-2.5" />
                      {t("mcpcallsEditor.blacklisted", "Blacklisted")}
                    </span>
                  ) : (
                    <button
                      type="button"
                      onClick={() => onAddBlacklist(tool.name)}
                      className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] font-medium text-red-600 hover:bg-red-50 dark:text-red-400 dark:hover:bg-red-950/50 transition-colors"
                      title={t("mcpcallsEditor.addToBlacklist", "Add to blacklist")}
                    >
                      <ListMinus className="h-3 w-3" />
                      {t("mcpcallsEditor.addBlacklist", "Blacklist")}
                    </button>
                  )}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );
}

// ─── Retry (RetryConfiguration) sub-form ─────────────────────────────────────

/** Server default for `maxResponseSizeInBytes` — `McpCall.DEFAULT_MAX_RESPONSE_SIZE_IN_BYTES`, the httpcall default. */
const DEFAULT_MCP_MAX_RESPONSE_SIZE = 2_000_000;

/**
 * The cap on how much of a rule-triggered MCP result is stored in conversation
 * memory (EDDI 6.6+). Memory is loaded on every turn, and a call returning
 * megabytes used to be stored whole on every step it ran. Left blank it is not
 * written at all, so an older backend's strict parser is never handed it.
 */
function McpMaxResponseSize({
  call,
  onChange,
  readOnly,
}: {
  call: McpCall;
  onChange: (c: McpCall) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const hintId = useId();
  return (
    <div className="space-y-1" data-testid="mcp-max-response-size">
      <div className="flex flex-wrap items-center gap-2">
        <label htmlFor={id} className="text-xs text-foreground">
          {t("mcpcallsEditor.maxResponseSize", "Max stored response size (characters)")}
        </label>
        <NumberInput
          id={id}
          integer
          value={call.maxResponseSizeInBytes}
          onChange={(v) => onChange({ ...call, maxResponseSizeInBytes: v })}
          readOnly={readOnly}
          placeholder={String(DEFAULT_MCP_MAX_RESPONSE_SIZE)}
          aria-describedby={hintId}
          className="h-7 w-28 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring aria-[invalid=true]:border-destructive"
          data-testid="mcp-max-response-size-input"
        />
      </div>
      <p id={hintId} className="text-[10px] text-muted-foreground">
        {t(
          "mcpcallsEditor.maxResponseSizeHint",
          "A longer tool result is cut to this many characters before it is saved in conversation memory (a warning is logged). Blank, 0 or less uses the default of 2,000,000 (about 2 MB). Needs server version 6.6 or later.",
        )}
      </p>
    </div>
  );
}

function McpRetryEditor({
  retry,
  onChange,
  readOnly,
}: {
  retry?: McpRetryConfiguration;
  onChange: (r: McpRetryConfiguration | undefined) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  if (!retry) {
    if (readOnly) {
      return (
        <p className="text-[10px] italic text-muted-foreground">
          {t("mcpcallsEditor.noRetryPolicy", "No retry policy")}
        </p>
      );
    }
    return (
      <button
        type="button"
        onClick={() =>
          onChange({
            maxAttempts: 3,
            backoffDelayMs: 1000,
            backoffMultiplier: 2.0,
            maxBackoffDelayMs: 10000,
          })
        }
        className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        data-testid="add-mcp-retry"
      >
        <RotateCcw className="h-3 w-3" />
        {t("mcpcallsEditor.addRetryPolicy", "Add Retry Policy")}
      </button>
    );
  }

  return (
    <div
      className="rounded-lg border border-border/60 bg-card/50 p-3 space-y-2"
      data-testid="mcp-retry-editor"
    >
      <div className="grid grid-cols-2 gap-2">
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("mcpcallsEditor.maxAttempts", "Max Attempts")}
          </label>
          <NumberInput aria-label={t("mcpcallsEditor.maxAttempts", "Max Attempts")} placeholder="3" integer
            min={1}
            value={retry.maxAttempts}
            onChange={(v) =>
              onChange({ ...retry, maxAttempts: v })
            }
            readOnly={readOnly}
            data-testid="mcp-retry-max-attempts"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("mcpcallsEditor.backoffDelayMs", "Backoff Delay (ms)")}
          </label>
          <NumberInput aria-label={t("mcpcallsEditor.backoffDelayMs", "Backoff Delay (ms)")} placeholder="1000" integer
            min={0}
            value={retry.backoffDelayMs}
            onChange={(v) =>
              onChange({ ...retry, backoffDelayMs: v })
            }
            readOnly={readOnly}
            data-testid="mcp-retry-backoff-delay"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("mcpcallsEditor.backoffMultiplier", "Backoff Multiplier")}
          </label>
          <NumberInput aria-label={t("mcpcallsEditor.backoffMultiplier", "Backoff Multiplier")} placeholder="2.0"
            min={1}
            step={0.1}
            value={retry.backoffMultiplier}
            onChange={(v) =>
              onChange({ ...retry, backoffMultiplier: v })
            }
            readOnly={readOnly}
            data-testid="mcp-retry-multiplier"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("mcpcallsEditor.maxBackoffDelayMs", "Max Backoff (ms)")}
          </label>
          <NumberInput aria-label={t("mcpcallsEditor.maxBackoffDelayMs", "Max Backoff (ms)")} placeholder="10000" integer
            min={0}
            value={retry.maxBackoffDelayMs}
            onChange={(v) =>
              onChange({ ...retry, maxBackoffDelayMs: v })
            }
            readOnly={readOnly}
            data-testid="mcp-retry-max-backoff"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
      </div>
      {!readOnly && (
        <button
          type="button"
          onClick={() => onChange(undefined)}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-[10px] text-muted-foreground hover:text-destructive transition-colors"
          data-testid="remove-mcp-retry"
        >
          <Trash2 className="h-3 w-3" />
          {t("mcpcallsEditor.removeRetryPolicy", "Remove Retry Policy")}
        </button>
      )}
    </div>
  );
}

// ─── McpCall Editor ──────────────────────────────────────────────────────────

/**
 * A stable React key per tool argument, surviving renames and the removal of
 * other rows. Keying by name remounts a row on every rename (losing focus
 * mid-word); keying by position hands a row's local state (its Text/JSON kind)
 * to its neighbour when a row above is removed.
 */
function useStableArgumentIds(names: string[]) {
  const [ids] = useState(() => new Map<string, number>());
  const counter = useRef(0);
  // Render only ever adds an entry, and adding is idempotent: a repeated or
  // abandoned render finds the entry it added and reuses it. Removing is not —
  // an abandoned render that dropped a name would hand it a new id (and its row
  // a remount, losing its Text/JSON kind) when the name came back — so names
  // that are gone are pruned only after a commit.
  const result = names.map((name) => {
    let id = ids.get(name);
    if (id === undefined) {
      id = counter.current++;
      ids.set(name, id);
    }
    return id;
  });
  const namesKey = JSON.stringify(names);
  useEffect(() => {
    const current = new Set(JSON.parse(namesKey) as string[]);
    for (const name of [...ids.keys()]) {
      if (!current.has(name)) ids.delete(name);
    }
  }, [ids, namesKey]);
  const rename = (from: string, to: string) => {
    const id = ids.get(from);
    if (id === undefined) return;
    ids.delete(from);
    ids.set(to, id);
  };
  return { ids: result, rename };
}

function McpCallEditor({
  call,
  onChange,
  onRemove,
  readOnly,
  discoveredTools = [],
}: {
  call: McpCall;
  onChange: (c: McpCall) => void;
  onRemove: () => void;
  readOnly?: boolean;
  discoveredTools?: McpToolInfo[];
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(true);
  const [showSchema, setShowSchema] = useState(false);
  const argumentIds = useStableArgumentIds(Object.keys(call.toolArguments ?? {}));
  const toolListId = useId();
  const matchedTool = discoveredTools.find((tl) => tl.name === call.toolName);

  return (
    <div
      className="rounded-xl border border-border bg-card shadow-sm"
      data-testid="mcp-call-editor"
    >
      {/* Header */}
      <div className="flex items-center gap-2 p-3">
        <button
          type="button"
          onClick={() => setExpanded(!expanded)}
          className="rounded p-0.5 text-muted-foreground hover:text-foreground transition-colors"
        >
          {expanded ? (
            <ChevronDown className="h-4 w-4" />
          ) : (
            <ChevronRight className="h-4 w-4 rtl:rotate-180" />
          )}
        </button>
        <Zap className="h-4 w-4 text-ochre-500" />
        <input
          type="text"
          value={call.name ?? ""}
          onChange={(e) => onChange({ ...call, name: e.target.value })}
          readOnly={readOnly}
          placeholder={t("mcpcallsEditor.callName", "Call name")}
          className="h-8 w-40 rounded-md border border-input bg-background px-2 text-xs font-semibold text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        />
        <span className="flex-1 truncate font-mono text-xs text-muted-foreground">
          → {call.toolName || "…"}
        </span>
        {!readOnly && (
          <button
            type="button"
            onClick={onRemove}
            className="rounded p-1.5 text-muted-foreground hover:text-destructive transition-colors"
            aria-label={t("mcpcallsEditor.removeCall", "Remove Call")}
          >
            <Trash2 className="h-4 w-4" />
          </button>
        )}
      </div>

      {expanded && (
        <div className="space-y-3 border-t px-4 py-3">
          {/* Description */}
          <div>
            <label className="mb-1 flex items-center gap-1 text-xs font-medium text-muted-foreground">
              <FileText className="h-3 w-3" />
              {t("mcpcallsEditor.description", "Description")}
            </label>
            <input aria-label={t("mcpcallsEditor.description", "Description")}
              type="text"
              value={call.description ?? ""}
              onChange={(e) => onChange({ ...call, description: e.target.value })}
              readOnly={readOnly}
              placeholder={t(
                "mcpcallsEditor.descriptionPlaceholder",
                "Natural language description for LLM agents"
              )}
              className="h-8 w-full rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="mcp-call-description"
            />
          </div>

          {/* Tool name (combobox from discovered tools, free-text fallback) */}
          <div>
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.toolName", "Tool Name")}
            </label>
            <input aria-label={t("mcpcallsEditor.toolName", "Tool Name")}
              type="text"
              value={call.toolName ?? ""}
              onChange={(e) =>
                onChange({ ...call, toolName: e.target.value })
              }
              readOnly={readOnly}
              list={discoveredTools.length > 0 ? toolListId : undefined}
              placeholder="e.g. search_documents"
              className="h-8 w-full rounded-md border border-input bg-background px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="tool-name-input"
            />
            {discoveredTools.length > 0 && (
              <datalist id={toolListId} data-testid="tool-name-options">
                {discoveredTools.map((tl) => (
                  <option key={tl.name} value={tl.name}>
                    {tl.description}
                  </option>
                ))}
              </datalist>
            )}
            {/* Discovered-tool parameter schema (expandable) */}
            {matchedTool?.parameters != null && (
              <div className="mt-1.5" data-testid="tool-schema">
                <button
                  type="button"
                  onClick={() => setShowSchema(!showSchema)}
                  className="inline-flex items-center gap-1 text-[10px] font-medium text-muted-foreground hover:text-foreground transition-colors"
                  data-testid="tool-schema-toggle"
                >
                  {showSchema ? (
                    <ChevronDown className="h-2.5 w-2.5" />
                  ) : (
                    <ChevronRight className="h-2.5 w-2.5 rtl:rotate-180" />
                  )}
                  <Code2 className="h-2.5 w-2.5" />
                  {t("mcpcallsEditor.parameterSchema", "Parameter Schema")}
                </button>
                {showSchema && (
                  <pre
                    className="mt-1 max-h-48 overflow-auto rounded-md border border-border bg-muted/50 p-2 font-mono text-[10px] leading-tight text-foreground"
                    data-testid="tool-schema-content"
                  >
                    {JSON.stringify(matchedTool.parameters, null, 2)}
                  </pre>
                )}
              </div>
            )}
          </div>

          {/* Actions */}
          <TagListInput
            label={t("mcpcallsEditor.triggerActions", "Trigger Actions")}
            tags={call.actions ?? []}
            onChange={(a) => onChange({ ...call, actions: a })}
            readOnly={readOnly}
            placeholder="e.g. search, lookup"
            testId="call-actions"
          />

          {/* Tool arguments */}
          <div>
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.toolArguments", "Tool Arguments")}
            </label>
            <div className="space-y-1.5">
              {Object.entries(call.toolArguments ?? {}).map(([k, v], i) => (
                <ToolArgumentRow
                  key={argumentIds.ids[i]}
                  name={k}
                  value={v}
                  readOnly={readOnly}
                  isNameAvailable={(next) => !hasOwnKey(call.toolArguments ?? {}, next)}
                  onRename={(next) => {
                    argumentIds.rename(k, next);
                    onChange({
                      ...call,
                      toolArguments: renameKey(call.toolArguments ?? {}, k, next),
                    });
                  }}
                  onValueChange={(next) =>
                    onChange({
                      ...call,
                      toolArguments: { ...call.toolArguments, [k]: next },
                    })
                  }
                  onRemove={() => {
                    const next = { ...call.toolArguments };
                    delete next[k];
                    onChange({ ...call, toolArguments: next });
                  }}
                  testId={`tool-argument-${i}`}
                />
              ))}
            </div>
            {!readOnly && (
              <button
                type="button"
                onClick={() => {
                  onChange({
                    ...call,
                    toolArguments: {
                      ...call.toolArguments,
                      [nextFreeKey(Object.keys(call.toolArguments ?? {}), "arg")]: "",
                    },
                  });
                }}
                className="mt-1 inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                data-testid="add-tool-argument"
              >
                <Plus className="h-3 w-3" />
                {t("mcpcallsEditor.addArgument", "Add Argument")}
              </button>
            )}
          </div>

          {/* Response options */}
          <div className="grid grid-cols-2 gap-4">
            <label className="inline-flex items-center gap-2 text-xs text-foreground">
              <input
                type="checkbox"
                checked={call.saveResponse ?? true}
                onChange={(e) =>
                  onChange({ ...call, saveResponse: e.target.checked })
                }
                disabled={readOnly}
                className="h-3.5 w-3.5 rounded border-input accent-primary"
              />
              {t("mcpcallsEditor.saveResponse", "Save Response")}
            </label>
            {(call.saveResponse ?? true) && (
              <input
                type="text"
                value={call.responseObjectName ?? ""}
                onChange={(e) =>
                  onChange({ ...call, responseObjectName: e.target.value })
                }
                readOnly={readOnly}
                placeholder={t(
                  "mcpcallsEditor.responseObjectName",
                  "Response object name"
                )}
                className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            )}
          </div>

          {(call.saveResponse ?? true) && (
            <McpMaxResponseSize call={call} onChange={onChange} readOnly={readOnly} />
          )}

          {/* Error handling */}
          <div>
            <label className="inline-flex items-center gap-2 text-xs text-foreground">
              <input
                type="checkbox"
                checked={call.continueOnError ?? false}
                onChange={(e) =>
                  onChange({ ...call, continueOnError: e.target.checked })
                }
                disabled={readOnly}
                className="h-3.5 w-3.5 rounded border-input accent-primary"
                data-testid="mcp-continue-on-error"
              />
              <AlertTriangle className="h-3.5 w-3.5 text-warn-500" />
              {t("mcpcallsEditor.continueOnError", "Continue on Error")}
            </label>
            {call.continueOnError && (
              <p className="mt-1 ps-6 text-[10px] text-muted-foreground">
                {t(
                  "mcpcallsEditor.continueOnErrorHint",
                  "On failure the pipeline continues; the error is exposed at "
                )}
                <code className="font-mono text-foreground">
                  {(call.responseObjectName || "response") + "Error"}
                </code>
              </p>
            )}
          </div>

          {/* Retry & Backoff */}
          <EditorSection
            label={t("mcpcallsEditor.retryBackoff", "Retry & Backoff")}
            icon={RotateCcw}
            defaultOpen={!!call.retry}
          >
            <McpRetryEditor
              retry={call.retry}
              onChange={(r) => onChange({ ...call, retry: r })}
              readOnly={readOnly}
            />
          </EditorSection>

          {/* Pre-Request */}
          <EditorSection
            label={t("mcpcallsEditor.preRequest", "Pre-Request")}
            icon={ArrowRightLeft}
            defaultOpen={!!call.preRequest?.propertyInstructions?.length}
          >
            <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
              <ArrowRightLeft className="h-3 w-3" />
              {t("mcpcallsEditor.propertyInstructions", "Property Instructions")}
            </h6>
            <PropertyInstructionsEditor
              instructions={call.preRequest?.propertyInstructions ?? []}
              onChange={(list) =>
                onChange({
                  ...call,
                  preRequest: { ...call.preRequest, propertyInstructions: list },
                })
              }
              readOnly={readOnly}
            />
          </EditorSection>

          {/* Post-Response */}
          <EditorSection
            label={t("mcpcallsEditor.postResponse", "Post-Response")}
            icon={FileOutput}
            defaultOpen={
              !!(call.postResponse?.propertyInstructions?.length ||
                call.postResponse?.outputBuildInstructions?.length ||
                call.postResponse?.qrBuildInstructions?.length)
            }
          >
            <div className="space-y-3">
              <div>
                <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <ArrowRightLeft className="h-3 w-3" />
                  {t("mcpcallsEditor.propertyInstructions", "Property Instructions")}
                </h6>
                <PropertyInstructionsEditor
                  instructions={call.postResponse?.propertyInstructions ?? []}
                  onChange={(list) =>
                    onChange({
                      ...call,
                      postResponse: {
                        ...call.postResponse,
                        propertyInstructions: list,
                      },
                    })
                  }
                  readOnly={readOnly}
                />
              </div>
              <div>
                <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <FileOutput className="h-3 w-3" />
                  {t("mcpcallsEditor.outputBuildInstructions", "Output Build Instructions")}
                </h6>
                <OutputBuildInstructionsEditor
                  instructions={call.postResponse?.outputBuildInstructions ?? []}
                  onChange={(list) =>
                    onChange({
                      ...call,
                      postResponse: {
                        ...call.postResponse,
                        outputBuildInstructions: list,
                      },
                    })
                  }
                  readOnly={readOnly}
                />
              </div>
              <div>
                <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <MessageCircle className="h-3 w-3" />
                  {t("mcpcallsEditor.qrBuildInstructions", "Quick Reply Build Instructions")}
                </h6>
                <QrBuildInstructionsEditor
                  instructions={call.postResponse?.qrBuildInstructions ?? []}
                  onChange={(list) =>
                    onChange({
                      ...call,
                      postResponse: {
                        ...call.postResponse,
                        qrBuildInstructions: list,
                      },
                    })
                  }
                  readOnly={readOnly}
                />
              </div>
            </div>
          </EditorSection>
        </div>
      )}
    </div>
  );
}

// ─── Main Editor ─────────────────────────────────────────────────────────────

interface McpCallsEditorProps {
  data: McpCallsConfig;
  onChange: (data: McpCallsConfig) => void;
  readOnly?: boolean;
}

export function McpCallsEditor({
  data,
  onChange,
  readOnly,
}: McpCallsEditorProps) {
  const { t } = useTranslation();
  const owningAgentId = useOwningAgentId();

  // Discovery state
  const [discoveredTools, setDiscoveredTools] = useState<McpToolInfo[]>([]);
  const [isDiscovering, setIsDiscovering] = useState(false);
  const [discoveryError, setDiscoveryError] = useState<string | null>(null);
  const [hasDiscovered, setHasDiscovered] = useState(false);

  const update = useCallback(
    (patch: Partial<McpCallsConfig>) => onChange({ ...data, ...patch }),
    [data, onChange]
  );

  const handleDiscover = useCallback(async () => {
    if (!data.mcpServerUrl?.trim()) return;
    setIsDiscovering(true);
    setDiscoveryError(null);
    setDiscoveredTools([]);
    try {
      const result = await discoverMcpTools(
        data.mcpServerUrl,
        data.transport ?? "http",
        data.apiKey ?? ""
      );
      setDiscoveredTools(result.tools);
      setHasDiscovered(true);
    } catch (err: unknown) {
      const msg =
        err && typeof err === "object" && "message" in err
          ? String((err as { message: string }).message)
          : t("mcpcallsEditor.discoveryError", "Could not connect to MCP server");
      setDiscoveryError(msg);
      setHasDiscovered(true);
    } finally {
      setIsDiscovering(false);
    }
  }, [data.mcpServerUrl, data.transport, data.apiKey, t]);

  const addToWhitelist = useCallback(
    (name: string) => {
      const current = data.toolsWhitelist ?? [];
      if (!current.includes(name)) {
        update({ toolsWhitelist: [...current, name] });
      }
    },
    [data.toolsWhitelist, update]
  );

  const addToBlacklist = useCallback(
    (name: string) => {
      const current = data.toolsBlacklist ?? [];
      if (!current.includes(name)) {
        update({ toolsBlacklist: [...current, name] });
      }
    },
    [data.toolsBlacklist, update]
  );

  return (
    <div className="space-y-6" data-testid="mcpcalls-form-editor">
      {/* Server Connection */}
      <EditorSection
        label={t("mcpcallsEditor.serverConnection", "Server Connection")}
        icon={ServerCog}
      >
        <div className="grid gap-3 sm:grid-cols-2">
          <div className="sm:col-span-2">
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.displayName", "Display Name")}
            </label>
            <input aria-label={t("mcpcallsEditor.displayName", "Display Name")}
              type="text"
              value={data.name ?? ""}
              onChange={(e) => update({ name: e.target.value })}
              readOnly={readOnly}
              placeholder="e.g. My MCP Server"
              className="h-8 w-full rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="mcp-name-input"
            />
          </div>
          <div className="sm:col-span-2">
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.serverUrl", "MCP Server URL")}
            </label>
            <div className="flex gap-2">
              <input
                type="url"
                value={data.mcpServerUrl ?? ""}
                onChange={(e) => update({ mcpServerUrl: e.target.value })}
                readOnly={readOnly}
                placeholder="http://localhost:7070/mcp"
                className="h-8 flex-1 rounded-md border border-input bg-background px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="mcp-url-input"
              />
              {!readOnly && (
                <button
                  type="button"
                  onClick={handleDiscover}
                  disabled={isDiscovering || !data.mcpServerUrl?.trim()}
                  className="inline-flex h-8 items-center gap-1.5 rounded-md bg-primary px-3 text-xs font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50 disabled:cursor-not-allowed"
                  data-testid="discover-tools-btn"
                >
                  {isDiscovering ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  ) : (
                    <Search className="h-3.5 w-3.5" />
                  )}
                  {isDiscovering
                    ? t("mcpcallsEditor.discovering", "Connecting…")
                    : t("mcpcallsEditor.discoverTools", "Discover Tools")}
                </button>
              )}
            </div>
          </div>
          <div>
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.transport", "Transport")}
            </label>
            <select aria-label={t("mcpcallsEditor.transport", "Transport")}
              value={data.transport ?? "http"}
              onChange={(e) => update({ transport: e.target.value })}
              disabled={readOnly}
              className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
              data-testid="mcp-transport-select"
            >
              <option value="http">HTTP</option>
              <option value="sse">SSE</option>
            </select>
          </div>
          <div>
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.timeoutMs", "Timeout (ms)")}
            </label>
            <NumberInput aria-label={t("mcpcallsEditor.timeoutMs", "Timeout (ms)")} placeholder="30000" integer
              value={data.timeoutMs}
              onChange={(v) =>
                update({ timeoutMs: v })
              }
              readOnly={readOnly}
              className="h-8 w-full rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
          <div className="sm:col-span-2">
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("mcpcallsEditor.apiKey", "API Key / Vault Reference")}
            </label>
            {/* One of the three places the backend resolves ${connection:…}:
                the reference must be the whole value, and a PER_USER or
                CALLER_SUPPLIED connection is withheld from discovery. */}
            <SecretKeyPicker
              agentId={owningAgentId}
              value={data.apiKey ?? ""}
              onChange={(v) => update({ apiKey: v })}
              readOnly={readOnly}
              placeholder="${vault:my-mcp-key}"
              testId="mcp-apikey-input"
              destinationUrl={data.mcpServerUrl}
              connections
            />
            <ConnectionReferenceWarning
              value={data.apiKey}
              testId="mcp-apikey-connection-warning"
            />
          </div>
        </div>
      </EditorSection>

      {/* Tool Governance */}
      <McpSection
        label={t("mcpcallsEditor.toolGovernance", "Tool Governance")}
        toggleTestId="mcp-governance-toggle"
        icon={ShieldCheck}
        defaultOpen={
          (data.toolsWhitelist?.length ?? 0) > 0 ||
          (data.toolsBlacklist?.length ?? 0) > 0 ||
          data.exposeResources === true ||
          data.trustToolHints === true
        }
        forceOpen={hasDiscovered}
      >
        <p className="text-[10px] text-muted-foreground -mt-1 mb-2">
          {t(
            "mcpcallsEditor.governanceHint",
            "Control which tools are exposed. Whitelist = only these; Blacklist = exclude these."
          )}
        </p>

        {/* Discovery results */}
        {isDiscovering && (
          <div
            className="flex items-center gap-2 rounded-lg border border-border bg-card/50 px-3 py-4 text-xs text-muted-foreground"
            data-testid="discovery-loading"
          >
            <Loader2 className="h-4 w-4 animate-spin text-primary" />
            {t("mcpcallsEditor.discovering", "Connecting…")}
          </div>
        )}

        {discoveryError && (
          <div
            className="flex items-center gap-2 rounded-lg border border-destructive/30 bg-destructive/5 px-3 py-3"
            data-testid="discovery-error"
          >
            <AlertCircle className="h-4 w-4 shrink-0 text-destructive" />
            <p className="flex-1 text-xs text-destructive">{discoveryError}</p>
            <button
              type="button"
              onClick={handleDiscover}
              className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs font-medium text-destructive hover:bg-destructive/10 transition-colors"
            >
              <RefreshCw className="h-3 w-3" />
              {t("mcpcallsEditor.retry", "Retry")}
            </button>
          </div>
        )}

        {!isDiscovering && hasDiscovered && !discoveryError && discoveredTools.length === 0 && (
          <div
            className="rounded-lg border border-border bg-card/50 px-3 py-4 text-center text-xs text-muted-foreground"
            data-testid="discovery-empty"
          >
            {t("mcpcallsEditor.noToolsFound", "No tools found on this server")}
          </div>
        )}

        {discoveredTools.length > 0 && (
          <DiscoveredToolsPanel
            tools={discoveredTools}
            whitelist={data.toolsWhitelist ?? []}
            blacklist={data.toolsBlacklist ?? []}
            onAddWhitelist={addToWhitelist}
            onAddBlacklist={addToBlacklist}
            readOnly={readOnly}
          />
        )}

        <TagListInput
          label={t("mcpcallsEditor.whitelist", "Whitelist (only allow)")}
          tags={data.toolsWhitelist ?? []}
          onChange={(w) => update({ toolsWhitelist: w })}
          readOnly={readOnly}
          placeholder="tool_name"
          testId="tools-whitelist"
        />
        <TagListInput
          label={t("mcpcallsEditor.blacklist", "Blacklist (exclude)")}
          tags={data.toolsBlacklist ?? []}
          onChange={(b) => update({ toolsBlacklist: b })}
          readOnly={readOnly}
          placeholder="tool_name"
          testId="tools-blacklist"
        />
        <label className="flex items-start gap-2 text-xs">
          <input
            type="checkbox"
            checked={data.exposeResources === true}
            onChange={(e) => update({ exposeResources: e.target.checked })}
            disabled={readOnly}
            className="mt-0.5 h-4 w-4 shrink-0 rounded border-input accent-primary"
            data-testid="mcp-expose-resources"
          />
          <span>
            <span className="font-medium text-foreground/80">
              {t("mcpcallsEditor.exposeResources", "Let agents read the server's resources")}
            </span>
            <span className="block text-[11px] text-muted-foreground">
              {t(
                "mcpcallsEditor.exposeResourcesHint",
                "Adds two tools that list and read the documents the server publishes. Off by default. The whitelist and blacklist do not apply to them.",
              )}
            </span>
          </span>
        </label>
        <label className="flex items-start gap-2 text-xs">
          <input
            type="checkbox"
            checked={data.trustToolHints === true}
            onChange={(e) => update({ trustToolHints: e.target.checked })}
            disabled={readOnly}
            className="mt-0.5 h-4 w-4 shrink-0 rounded border-input accent-primary"
            data-testid="mcp-trust-tool-hints"
          />
          <span>
            <span className="font-medium text-foreground/80">
              {t("mcpcallsEditor.trustToolHints", "Trust which tools the server marks read-only")}
            </span>
            <span className="block text-[11px] text-muted-foreground">
              {t(
                "mcpcallsEditor.trustToolHintsHint",
                "Lets tool approvals name those tools as mcp.readonly:*, for example to exempt them. The server decides what it marks, so turn this on only for a server you trust. Off by default.",
              )}
            </span>
          </span>
        </label>
      </McpSection>

      {/* Pipeline Calls */}
      <EditorSection
        label={t("mcpcallsEditor.pipelineCalls", "Pipeline Calls")}
        icon={Zap}
        defaultOpen={(data.mcpCalls?.length ?? 0) > 0}
      >
        <p className="text-[10px] text-muted-foreground -mt-1 mb-2">
          {t(
            "mcpcallsEditor.pipelineHint",
            "Deterministic, action-triggered tool calls (pipeline mode)."
          )}
        </p>
        <div className="space-y-3">
          {(data.mcpCalls ?? []).map((call, i) => (
            <McpCallEditor
              key={i}
              call={call}
              onChange={(c) => {
                const next = [...(data.mcpCalls ?? [])];
                next[i] = c;
                update({ mcpCalls: next });
              }}
              onRemove={() =>
                update({
                  mcpCalls: (data.mcpCalls ?? []).filter((_, j) => j !== i),
                })
              }
              readOnly={readOnly}
              discoveredTools={discoveredTools}
            />
          ))}
          {!readOnly && (
            <button
              type="button"
              onClick={() =>
                update({
                  mcpCalls: [
                    ...(data.mcpCalls ?? []),
                    {
                      name: "",
                      toolName: "",
                      actions: [],
                      toolArguments: {},
                      saveResponse: true,
                    },
                  ],
                })
              }
              className="inline-flex items-center gap-1.5 rounded-lg border border-dashed border-border px-3 py-2 text-xs text-muted-foreground hover:text-foreground hover:border-primary/50 transition-colors"
              data-testid="add-mcp-call"
            >
              <Plus className="h-3.5 w-3.5" />
              {t("mcpcallsEditor.addCall", "Add MCP Call")}
            </button>
          )}
        </div>
      </EditorSection>
    </div>
  );
}
