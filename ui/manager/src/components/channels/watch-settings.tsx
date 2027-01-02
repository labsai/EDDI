import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Eye, Plus, Trash2 } from "lucide-react";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { useWatchPreview } from "@/hooks/use-watch";
import { WatchPreviewResult } from "./watch-preview";
import { WatchScheduleFields } from "./watch-schedule";
import {
  WATCH_DEFAULTS,
  WATCH_LIMITS,
  deliversChanges,
  nextSourceId,
  patchBlock,
  backlogProblems,
  watchProblems,
  type WatchSettings,
  type WatchSource,
} from "@/lib/watch-channel";
import { watchProblemText } from "@/lib/watch-problem-text";

const selectClass =
  "flex h-9 w-full rounded-lg border border-border bg-background px-3 text-sm text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary";
const areaClass =
  "w-full rounded-lg border border-border bg-background px-3 py-2 text-sm text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary";

/**
 * Edits a list as text (terms one per line, tags comma-separated). The text is
 * kept locally so a separator being typed is not swallowed; it is re-read from
 * the value only when the value changes to something the text does not say.
 */
function ListField({
  id, value, onChange, separator, multiline, testId, placeholder,
}: {
  id: string;
  value: string[] | undefined;
  onChange: (next: string[] | undefined) => void;
  separator: "," | "\n";
  multiline?: boolean;
  testId: string;
  placeholder?: string;
}) {
  const joiner = separator === "," ? ", " : "\n";
  const parse = (text: string) => text.split(separator).map((s) => s.trim()).filter(Boolean);
  const [text, setText] = useState((value ?? []).join(joiner));
  const [seen, setSeen] = useState(JSON.stringify(value ?? []));
  const incoming = JSON.stringify(value ?? []);
  if (incoming !== seen) {
    setSeen(incoming);
    if (JSON.stringify(parse(text)) !== incoming) setText((value ?? []).join(joiner));
  }
  const change = (next: string) => {
    setText(next);
    const list = parse(next);
    setSeen(JSON.stringify(list));
    onChange(list.length > 0 ? list : undefined);
  };
  return multiline ? (
    <textarea id={id} data-testid={testId} className={areaClass} rows={3} value={text} placeholder={placeholder} onChange={(e) => change(e.target.value)} />
  ) : (
    <Input id={id} data-testid={testId} className="h-9 text-sm" value={text} placeholder={placeholder} onChange={(e) => change(e.target.value)} />
  );
}

/** A number box: empty removes the key, so the backend default applies. */
function NumberField({
  label, value, onChange, placeholder, testId, step, hint,
}: {
  label: string;
  value: number | undefined;
  onChange: (next: number | undefined) => void;
  placeholder: string;
  testId: string;
  step?: string;
  hint?: string;
}) {
  const id = useId();
  return (
    <div className="space-y-1">
      <label htmlFor={id} className="text-xs font-medium">{label}</label>
      <Input
        id={id}
        data-testid={testId}
        type="number"
        step={step ?? "1"}
        className="h-9 text-sm"
        value={value ?? ""}
        placeholder={placeholder}
        onChange={(e) => onChange(e.target.value === "" ? undefined : Number(e.target.value))}
      />
      {hint && <p className="text-[10px] text-muted-foreground">{hint}</p>}
    </div>
  );
}

let sourceKeySeq = 0;
const newSourceKey = () => `watch-source-${++sourceKeySeq}`;

/** The list of feeds; also used on its own by the create dialog. */
export function WatchSourcesFields({
  watch, onChange,
}: {
  watch: WatchSettings;
  onChange: (next: WatchSettings) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const sources = watch.sources ?? [];
  const [keys, setKeys] = useState<string[]>(() => sources.map(newSourceKey));
  if (keys.length !== sources.length) {
    setKeys(sources.map((_, i) => keys[i] ?? newSourceKey()));
  }
  const setSource = (index: number, patch: Partial<WatchSource>) =>
    onChange({ ...watch, sources: sources.map((s, i) => (i === index ? (patchBlock(s, patch) as WatchSource) : s)) });

  return (
    <div className="space-y-3">
      {sources.map((source, index) => (
        <fieldset key={keys[index] ?? index} className="rounded-lg border border-border p-3 space-y-2" data-testid={`watch-source-${index}`}>
          <legend className="px-1 text-xs font-medium">{t("sourceWatch.sourceNumber", "Source {{number}}", { number: index + 1 })}</legend>
          <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
            <div className="space-y-1">
              <label htmlFor={`${uid}-${index}-id`} className="text-xs font-medium">{t("sourceWatch.sourceId", "Source ID")}</label>
              <Input id={`${uid}-${index}-id`} data-testid={`watch-source-id-${index}`} className="h-9 text-sm font-mono" value={source.id ?? ""} onChange={(e) => setSource(index, { id: e.target.value })} />
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-${index}-label`} className="text-xs font-medium">{t("sourceWatch.sourceLabel", "Label (optional)")}</label>
              <Input id={`${uid}-${index}-label`} data-testid={`watch-source-label-${index}`} className="h-9 text-sm" value={source.label ?? ""} onChange={(e) => setSource(index, { label: e.target.value || undefined })} />
            </div>
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-${index}-url`} className="text-xs font-medium">{t("sourceWatch.sourceUrl", "Feed URL (RSS or Atom)")}</label>
            <Input id={`${uid}-${index}-url`} data-testid={`watch-source-url-${index}`} className="h-9 text-sm" type="url" value={source.url ?? ""} placeholder="https://example.org/feed.xml" onChange={(e) => setSource(index, { url: e.target.value })} />
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-${index}-tags`} className="text-xs font-medium">{t("sourceWatch.sourceTags", "Tags (comma separated, optional)")}</label>
            <ListField id={`${uid}-${index}-tags`} testId={`watch-source-tags-${index}`} separator="," value={source.tags} onChange={(tags) => setSource(index, { tags })} />
          </div>
          <div className="flex justify-end">
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="text-xs text-destructive gap-1"
              data-testid={`watch-source-remove-${index}`}
              aria-label={t("sourceWatch.removeSource", "Remove source {{number}}", { number: index + 1 })}
              onClick={() => {
                setKeys(keys.filter((_, i) => i !== index));
                onChange({ ...watch, sources: sources.filter((_, i) => i !== index) });
              }}
            >
              <Trash2 className="h-3 w-3" aria-hidden="true" />{t("sourceWatch.remove", "Remove")}
            </Button>
          </div>
        </fieldset>
      ))}
      <Button
        type="button"
        variant="outline"
        size="sm"
        className="gap-1"
        data-testid="watch-add-source"
        disabled={sources.length >= WATCH_LIMITS.maxSources}
        onClick={() => {
          setKeys([...keys, newSourceKey()]);
          onChange({ ...watch, sources: [...sources, { id: nextSourceId(sources), url: "" }] });
        }}
      >
        <Plus className="h-3.5 w-3.5" aria-hidden="true" />{t("sourceWatch.addSource", "Add source")}
      </Button>
    </div>
  );
}

/** The `watch` block of a source-watch integration, with a preview of the draft. */
export function WatchSettingsFields({
  watch, onChange, targets = [], zonelessId,
}: {
  watch: WatchSettings;
  onChange: (next: WatchSettings) => void;
  /** The integration's targets: a `BACKLOG` one changes what delivery may be. */
  targets?: readonly { type?: string }[];
  /** See {@link WatchScheduleFields}. */
  zonelessId?: string;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const preview = useWatchPreview();
  // The draft the last preview read; its result is not shown for another one.
  const [previewed, setPreviewed] = useState("");
  const current = previewed === JSON.stringify(watch);
  const problems = watchProblems(watch);
  // Target rules block saving, not the preview, which only reads the feeds.
  const targetProblems = backlogProblems(watch, targets);
  const hasBacklog = targets.some((target) => target.type === "BACKLOG");
  const allBacklog = hasBacklog && targets.every((target) => target.type === "BACKLOG");
  const filter = watch.filter;
  const delivery = watch.delivery;
  const limits = watch.limits;
  /** An unset block is dropped from the settings rather than sent as `{}`. */
  const setBlock = <K extends "filter" | "delivery" | "limits">(key: K, patch: Partial<NonNullable<WatchSettings[K]>>) =>
    onChange(patchBlock(watch, { [key]: patchBlock(watch[key] as Record<string, unknown> | undefined, patch as Record<string, unknown>) } as Partial<WatchSettings>) ?? {});
  const set = (patch: Partial<WatchSettings>) => onChange(patchBlock(watch, patch) ?? {});
  const mode = delivery?.mode?.toUpperCase() ?? (hasBacklog ? "PER_ITEM" : "DIGEST");
  const firstRun = watch.firstRun?.toUpperCase() ?? "BASELINE";

  return (
    <div className="space-y-5" data-testid="watch-settings">
      <p className="text-xs text-muted-foreground">
        {t("sourceWatch.intro", "{{productName}} reads these feeds on a schedule and, for what is new, starts a turn or a discussion, or files a task for a team. Feed text is untrusted: give whoever works on it only the tools they need.")}
      </p>
      <WatchSourcesFields watch={watch} onChange={onChange} />

      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <WatchScheduleFields watch={watch} onChange={set} zonelessId={zonelessId} />
        <div className="space-y-1">
          <label htmlFor={`${uid}-events`} className="text-xs font-medium">{t("sourceWatch.events", "Deliver")}</label>
          <select id={`${uid}-events`} data-testid="watch-events" className={selectClass} value={deliversChanges(watch) ? "changed" : "new"} onChange={(e) => set({ events: e.target.value === "changed" ? ["NEW", "CHANGED"] : ["NEW"] })}>
            <option value="new">{t("sourceWatch.eventsNew", "New items only")}</option>
            <option value="changed">{t("sourceWatch.eventsChanged", "New and changed items")}</option>
          </select>
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-firstrun`} className="text-xs font-medium">{t("sourceWatch.firstRun", "First run")}</label>
          <select id={`${uid}-firstrun`} data-testid="watch-first-run" className={selectClass} value={firstRun} onChange={(e) => set({ firstRun: e.target.value })}>
            <option value="BASELINE">{t("sourceWatch.firstRunBaseline", "Only record what is there")}</option>
            <option value="LATEST">{t("sourceWatch.firstRunLatest", "Also deliver the newest items")}</option>
            {!["BASELINE", "LATEST"].includes(firstRun) && <option value={firstRun}>{watch.firstRun}</option>}
          </select>
        </div>
      </div>

      <fieldset className="space-y-3 border-t border-border/50 pt-3">
        <legend className="text-xs font-semibold text-muted-foreground">{t("sourceWatch.filterSection", "Filter")}</legend>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor={`${uid}-include`} className="text-xs font-medium">{t("sourceWatch.includeTerms", "Include: one term per line")}</label>
            <ListField id={`${uid}-include`} testId="watch-include" separator={"\n"} multiline value={filter?.includeAny} onChange={(includeAny) => setBlock("filter", { includeAny })} />
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-exclude`} className="text-xs font-medium">{t("sourceWatch.excludeTerms", "Exclude: one term per line")}</label>
            <ListField id={`${uid}-exclude`} testId="watch-exclude" separator={"\n"} multiline value={filter?.excludeAny} onChange={(excludeAny) => setBlock("filter", { excludeAny })} />
          </div>
        </div>
        <NumberField label={t("sourceWatch.maxAge", "Maximum age (hours)")} testId="watch-max-age" value={filter?.maxAgeHours} placeholder={t("sourceWatch.noLimit", "No limit")} onChange={(maxAgeHours) => setBlock("filter", { maxAgeHours })} />
      </fieldset>

      <fieldset className="space-y-3 border-t border-border/50 pt-3">
        <legend className="text-xs font-semibold text-muted-foreground">{t("sourceWatch.deliverySection", "Delivery and limits")}</legend>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor={`${uid}-mode`} className="text-xs font-medium">{t("sourceWatch.mode", "Delivery mode")}</label>
            <select id={`${uid}-mode`} data-testid="watch-mode" className={selectClass} value={mode} onChange={(e) => setBlock("delivery", { mode: e.target.value })}>
              <option value="DIGEST" disabled={hasBacklog}>{t("sourceWatch.modeDigest", "Digest: one start per poll")}</option>
              <option value="PER_ITEM">{t("sourceWatch.modePerItem", "One start per item")}</option>
              {!["DIGEST", "PER_ITEM"].includes(mode) && <option value={mode}>{delivery?.mode}</option>}
            </select>
          </div>
          {/* Per item, `maxItems` only limits what a first run with LATEST delivers. */}
          {(mode !== "PER_ITEM" || firstRun === "LATEST" || delivery?.maxItems != null) && (
            <NumberField
              label={mode === "PER_ITEM" ? t("sourceWatch.maxItemsFirstRun", "Newest items delivered on the first run") : t("sourceWatch.maxItems", "Items per digest")}
              testId="watch-max-items"
              value={delivery?.maxItems}
              placeholder={String(WATCH_DEFAULTS.maxItems)}
              onChange={(maxItems) => setBlock("delivery", { maxItems })}
            />
          )}
          <NumberField label={t("sourceWatch.maxItemsPerPoll", "Items per poll")} testId="watch-max-items-per-poll" value={limits?.maxItemsPerPoll} placeholder={String(WATCH_DEFAULTS.maxItemsPerPoll)} onChange={(maxItemsPerPoll) => setBlock("limits", { maxItemsPerPoll })} />
          <NumberField label={t("sourceWatch.maxDeliveries", "Starts or team tasks per day (UTC)")} testId="watch-max-deliveries" value={limits?.maxDeliveriesPerDay} placeholder={String(WATCH_DEFAULTS.maxDeliveriesPerDay)} onChange={(maxDeliveriesPerDay) => setBlock("limits", { maxDeliveriesPerDay })} />
          <NumberField
            label={t("sourceWatch.budget", "Daily cost budget (USD)")}
            testId="watch-budget"
            step="any"
            value={limits?.dailyCostBudgetUsd}
            placeholder={t("sourceWatch.noLimit", "No limit")}
            hint={t("sourceWatch.budgetHint", "Counts agent turns, agent team discussions and work after an approval. Team backlog tasks are paid from the team's budget. A model without a price counts as $0, so the budget cannot stop it.")}
            onChange={(dailyCostBudgetUsd) => setBlock("limits", { dailyCostBudgetUsd })}
          />
          <NumberField label={t("sourceWatch.maxAttempts", "Delivery attempts per item")} testId="watch-max-attempts" value={limits?.maxAttempts} placeholder={String(WATCH_DEFAULTS.maxAttempts)} onChange={(maxAttempts) => setBlock("limits", { maxAttempts })} />
          <NumberField label={t("sourceWatch.maxWaitingItems", "Most items waiting")} testId="watch-max-waiting" value={limits?.maxWaitingItems} placeholder={String(WATCH_DEFAULTS.maxWaitingItems)} onChange={(maxWaitingItems) => setBlock("limits", { maxWaitingItems })} />
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-template`} className="text-xs font-medium">{t("sourceWatch.inputTemplate", "Input template")}</label>
          <textarea id={`${uid}-template`} data-testid="watch-input-template" className={`${areaClass} font-mono text-xs`} rows={4} disabled={allBacklog && watch.inputTemplate == null} value={watch.inputTemplate ?? ""} placeholder="{event.data.items}" onChange={(e) => set({ inputTemplate: e.target.value || undefined })} />
          {hasBacklog && (
            <p className="text-[10px] text-muted-foreground" data-testid="watch-backlog-hint">{t("sourceWatch.backlogDeliveryHint", "A team backlog target delivers item by item, and {{productName}} writes the task text itself: the input template applies to other targets only.")}</p>
          )}
          <p className="text-[10px] text-muted-foreground">{t("sourceWatch.inputTemplateHint", "Empty sends a list of titles and links, to an agent as well as to an agent team. The items are at {event.data.items}.")}</p>
        </div>
      </fieldset>

      {problems.length + targetProblems.length > 0 && (
        <ul className="list-disc ps-5 text-xs text-destructive" data-testid="watch-problems">
          {[...problems, ...targetProblems].map((problem, i) => <li key={i}>{watchProblemText(t, problem)}</li>)}
        </ul>
      )}

      <div className="space-y-2 border-t border-border/50 pt-3">
        <Button type="button" variant="outline" size="sm" className="gap-1" data-testid="watch-preview-button" disabled={preview.isPending || problems.length > 0} onClick={() => { setPreviewed(JSON.stringify(watch)); preview.mutate(watch); }}>
          <Eye className="h-3.5 w-3.5" aria-hidden="true" />
          {preview.isPending ? t("sourceWatch.previewing", "Reading feeds…") : t("sourceWatch.preview", "Preview")}
        </Button>
        <p className="text-[10px] text-muted-foreground">{t("sourceWatch.previewHint", "Reads the feeds with these settings. Nothing is saved or started. At most 10 a minute.")}</p>
        {current && preview.isError && (
          <p className="text-xs text-destructive break-words" role="alert" data-testid="watch-preview-error">{getErrorMessage(preview.error)}</p>
        )}
        {current && preview.data && <WatchPreviewResult preview={preview.data} />}
      </div>
    </div>
  );
}
