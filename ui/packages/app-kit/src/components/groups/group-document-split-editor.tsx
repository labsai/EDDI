import { useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { NumberInput } from "../editors/number-input";
import type { AgentGroupConfiguration, DocumentSplitConfig, GroupAttachmentConfig } from "../../lib/api/groups";
import { isLiveGroupSplitKey, ROLE_PREFIX } from "../../lib/group-live-keys";
import {
  DOCUMENT_SPLIT_CEILINGS,
  DOCUMENT_SPLIT_DEFAULTS,
  DOCUMENT_SPLIT_PLACEHOLDERS,
  MAX_INSTRUCTION_CHARS,
  MEMBER_SHARING_DEFAULT_MAX,
  chapterTakers,
  documentSplitProblems,
  memberRoles,
  memberSharingProblems,
  withSplitValue,
  type SplitProblem,
} from "../../lib/group-document-split";

/**
 * "Split a document across the team" (WP-3.5): the group's `documentSplit`
 * block, mounted in {@link GroupAdvancedEditor}.
 *
 * Writes are minimal: a field the designer did not touch stays absent (the
 * placeholder shows the default), and keys the panel does not render
 * (`split.*`, `waitForStructure`) ride along untouched.
 * Turning the switch off removes the block, with two exceptions, both because a
 * `split` decides how configured tasks' file parts resolve: a block with a
 * `split` stays, with `enabled: false`; a stored block that was not enabled to
 * begin with comes back exactly as stored.
 *
 * The cost estimate is the server's: there is no endpoint for it, so the help
 * text says what happens instead of computing a number here.
 */
export function GroupDocumentSplitSection({
  value,
  stored,
  onChange,
  config,
}: {
  value: DocumentSplitConfig | null | undefined;
  /** The block as loaded — what switching off restores when it was not enabled. */
  stored: DocumentSplitConfig | null | undefined;
  onChange: (next: DocumentSplitConfig | null | undefined) => void;
  config: Pick<AgentGroupConfiguration, "members" | "moderatorAgentId">;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const instructionRef = useRef<HTMLTextAreaElement>(null);
  const enabled = value?.enabled === true;
  const problems = documentSplitProblems(value, config);

  const set = (path: string, next: unknown) => onChange(withSplitValue(value, path, next));

  // What switching off dropped, so switching back on brings back every key —
  // including those without a control, which the designer could not re-enter.
  // It wins over `value`, which is the stored block again after switching off
  // a block that was not enabled when loaded.
  const droppedRef = useRef<DocumentSplitConfig | null | undefined>(undefined);
  const toggle = (on: boolean) => {
    if (on) onChange({ ...(droppedRef.current ?? value ?? {}), enabled: true });
    else {
      droppedRef.current = value;
      if (stored?.enabled !== true) onChange(stored);
      else onChange(value?.split ? { ...value, enabled: false } : undefined);
    }
  };

  const problemText = (p: SplitProblem) => t(p.key, { defaultValue: p.fallback, ...(p.values ?? {}) });
  const fieldError = (path: string) =>
    problems
      .filter((p) => p.path === path)
      .map((p) => (
        <p key={p.key} role="alert" className="text-[10px] text-destructive" data-testid={`split-error-${path}`}>
          {problemText(p)}
        </p>
      ));

  /** A stored value the select does not offer: shown and kept, never coerced. */
  const storedOption = (current: string | null | undefined, offered: readonly string[]) =>
    current && !offered.includes(current) ? (
      <option value={current} data-testid="split-stored-option">
        {t("groups.documentSplit.storedValue", "{{value}} (stored; not offered in this version)", { value: current })}
      </option>
    ) : null;

  const insertPlaceholder = (placeholder: string) => {
    const current = value?.perUnitInstruction ?? "";
    const el = instructionRef.current;
    const at = el && el.selectionStart != null ? el.selectionStart : current.length;
    const end = el && el.selectionEnd != null ? el.selectionEnd : at;
    set("perUnitInstruction", current.slice(0, at) + placeholder + current.slice(end));
  };

  const inputCls =
    "h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";
  const numCls = `${inputCls} w-24`;

  const assign = value?.assign ?? undefined;
  const assignMode = assign?.startsWith(ROLE_PREFIX) ? "ROLE" : (assign ?? "");
  const assignOffered = (["ROUND_ROBIN"] as const).filter((v) => isLiveGroupSplitKey("assign", v));
  const roleLive = isLiveGroupSplitKey("assign", ROLE_PREFIX);
  const roles = memberRoles(config);
  const storedRole = assign?.startsWith(ROLE_PREFIX) ? assign.slice(ROLE_PREFIX.length) : undefined;

  const mergeOffered = ["MODERATOR_SYNTHESIS", "CONCATENATE", "HIERARCHICAL"].filter((v) =>
    isLiveGroupSplitKey("merge.strategy", v),
  );
  const mergeLabels: Record<string, string> = {
    MODERATOR_SYNTHESIS: t("groups.documentSplit.mergeSynthesis", "Moderator synthesis"),
    CONCATENATE: t("groups.documentSplit.mergeConcatenate", "Concatenate (no model call)"),
    HIERARCHICAL: "HIERARCHICAL",
  };
  const failureOffered = ["NOTE_GAP", "FAIL"].filter((v) => isLiveGroupSplitKey("onUnitFailure", v));
  const failureLabels: Record<string, string> = {
    NOTE_GAP: t("groups.documentSplit.failureNoteGap", "Note the gap"),
    FAIL: t("groups.documentSplit.failureFail", "Fail the discussion"),
  };

  const takers = chapterTakers(config, assign);
  const perMember = value?.maxUnitsPerMember ?? DOCUMENT_SPLIT_DEFAULTS.maxUnitsPerMember;

  const numberField = (
    path: "maxUnitsPerMember" | "maxParallelUnits" | "maxCostPerUnit",
    label: string,
  ) => {
    if (!isLiveGroupSplitKey(path)) return null;
    const id = `${uid}-${path}`;
    const integer = path !== "maxCostPerUnit";
    const current = value?.[path];
    return (
      <div className="space-y-0.5">
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor={id} className="w-40 text-[10px] text-muted-foreground">
            {label}
          </label>
          <NumberInput
            id={id}
            integer={integer}
            min={integer ? 1 : 0}
            step={integer ? 1 : 0.01}
            max={integer ? DOCUMENT_SPLIT_CEILINGS[path as keyof typeof DOCUMENT_SPLIT_CEILINGS] : undefined}
            value={typeof current === "number" ? current : undefined}
            onChange={(v) => set(path, v)}
            placeholder={String(DOCUMENT_SPLIT_DEFAULTS[path])}
            className={numCls}
            data-testid={`split-${path}`}
          />
          <span className="text-[10px] text-muted-foreground">
            {t("groups.documentSplit.defaultN", "(default {{n}})", { n: DOCUMENT_SPLIT_DEFAULTS[path] })}
          </span>
        </div>
        {fieldError(path)}
      </div>
    );
  };

  return (
    <section className="space-y-1.5 border-t border-border pt-2.5" data-testid="group-document-split">
      <label className="flex items-center gap-2 text-xs font-medium text-foreground">
        <input
          type="checkbox"
          checked={enabled}
          onChange={(e) => toggle(e.target.checked)}
          className="h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="split-enable"
        />
        {t("groups.documentSplit.title", "Split a document across the team")}
      </label>
      <p className="text-[10px] text-muted-foreground">
        {t(
          "groups.documentSplit.hint",
          "Files one task per chapter of the PDF the discussion is started with, in document order, with no planning turn. Runs at the PLAN or EXECUTE phase, with exactly one stored PDF attached.",
        )}
      </p>
      {enabled && (
        <div className="space-y-2 ps-5">
          {isLiveGroupSplitKey("perUnitInstruction") && (
            <div className="space-y-1">
              <label htmlFor={`${uid}-instruction`} className="block text-[10px] text-muted-foreground">
                {t("groups.documentSplit.instruction", "Instruction per chapter")}
              </label>
              <textarea
                id={`${uid}-instruction`}
                ref={instructionRef}
                value={value?.perUnitInstruction ?? ""}
                onChange={(e) => set("perUnitInstruction", e.target.value === "" ? undefined : e.target.value)}
                maxLength={MAX_INSTRUCTION_CHARS + 1}
                rows={3}
                placeholder={t(
                  "groups.documentSplit.instructionPlaceholderText",
                  "Empty: the default instruction (summarize the chapter).",
                )}
                className="w-full rounded-md border border-input bg-background px-2 py-1 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="split-instruction"
              />
              <div className="flex flex-wrap items-center gap-1">
                <span className="text-[10px] text-muted-foreground">
                  {t("groups.documentSplit.placeholders", "Placeholders:")}
                </span>
                {DOCUMENT_SPLIT_PLACEHOLDERS.map((p) => (
                  <button
                    key={p}
                    type="button"
                    onClick={() => insertPlaceholder(p)}
                    className="rounded border border-border bg-background px-1.5 py-0.5 font-mono text-[10px] text-foreground hover:bg-secondary"
                    data-testid={`split-chip-${p}`}
                  >
                    {p}
                  </button>
                ))}
              </div>
              {fieldError("perUnitInstruction")}
            </div>
          )}

          {(assignOffered.length > 0 || roleLive) && (
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <label htmlFor={`${uid}-assign`} className="w-40 text-[10px] text-muted-foreground">
                  {t("groups.documentSplit.assign", "Assign")}
                </label>
                <select
                  id={`${uid}-assign`}
                  value={assignMode}
                  onChange={(e) => {
                    const mode = e.target.value;
                    if (mode === "ROLE") set("assign", ROLE_PREFIX + (storedRole ?? roles[0] ?? ""));
                    else set("assign", mode || undefined);
                  }}
                  className={`${inputCls} w-48`}
                  data-testid="split-assign"
                >
                  <option value="">{t("groups.documentSplit.assignDefault", "Default (round robin)")}</option>
                  {assignOffered.map((v) => (
                    <option key={v} value={v}>
                      {t("groups.documentSplit.assignRoundRobin", "Round robin")}
                    </option>
                  ))}
                  {roleLive && <option value="ROLE">{t("groups.documentSplit.assignRole", "By role…")}</option>}
                  {storedOption(assignMode === "ROLE" ? undefined : assign, assignOffered)}
                </select>
                {assignMode === "ROLE" && (
                  <select
                    value={storedRole ?? ""}
                    onChange={(e) => set("assign", ROLE_PREFIX + e.target.value)}
                    aria-label={t("groups.documentSplit.role", "Role")}
                    className={`${inputCls} w-40`}
                    data-testid="split-role"
                  >
                    {roles.length === 0 && !storedRole && (
                      <option value="">{t("groups.documentSplit.noRoles", "No member has a role")}</option>
                    )}
                    {roles.map((r) => (
                      <option key={r} value={r}>
                        {r}
                      </option>
                    ))}
                    {storedRole && !roles.includes(storedRole) && (
                      <option value={storedRole}>{storedRole}</option>
                    )}
                  </select>
                )}
              </div>
              {fieldError("assign")}
            </div>
          )}

          {mergeOffered.length > 0 && (
            <div className="flex flex-wrap items-center gap-2">
              <label htmlFor={`${uid}-merge`} className="w-40 text-[10px] text-muted-foreground">
                {t("groups.documentSplit.merge", "Merge")}
              </label>
              <select
                id={`${uid}-merge`}
                value={value?.merge?.strategy ?? ""}
                onChange={(e) => set("merge.strategy", e.target.value || undefined)}
                className={`${inputCls} w-56`}
                data-testid="split-merge"
              >
                <option value="">{t("groups.documentSplit.mergeDefault", "Default (moderator synthesis)")}</option>
                {mergeOffered.map((v) => (
                  <option key={v} value={v}>
                    {mergeLabels[v]}
                  </option>
                ))}
                {storedOption(value?.merge?.strategy, mergeOffered)}
              </select>
            </div>
          )}

          {numberField("maxUnitsPerMember", t("groups.documentSplit.perMember", "Chapters per member"))}
          {numberField("maxParallelUnits", t("groups.documentSplit.parallel", "Parallel chapters"))}
          {numberField("maxCostPerUnit", t("groups.documentSplit.costPerUnit", "Cost ceiling per chapter (USD)"))}

          {failureOffered.length > 0 && (
            <div className="flex flex-wrap items-center gap-2">
              <label htmlFor={`${uid}-failure`} className="w-40 text-[10px] text-muted-foreground">
                {t("groups.documentSplit.onFailure", "On failure")}
              </label>
              <select
                id={`${uid}-failure`}
                value={value?.onUnitFailure ?? ""}
                onChange={(e) => set("onUnitFailure", e.target.value || undefined)}
                className={`${inputCls} w-48`}
                data-testid="split-failure"
              >
                <option value="">{t("groups.documentSplit.failureDefault", "Default (note the gap)")}</option>
                {failureOffered.map((v) => (
                  <option key={v} value={v}>
                    {failureLabels[v]}
                  </option>
                ))}
                {storedOption(value?.onUnitFailure, failureOffered)}
              </select>
            </div>
          )}

          {isLiveGroupSplitKey("retryOnOtherMember") && (
            <div className="space-y-0.5">
              <label className="flex items-center gap-2 text-xs text-foreground">
                <input
                  type="checkbox"
                  checked={value?.retryOnOtherMember !== false}
                  // The backend default is true, so only "off" is written.
                  onChange={(e) => set("retryOnOtherMember", e.target.checked ? undefined : false)}
                  aria-describedby={`${uid}-retry-hint`}
                  className="h-3 w-3 rounded border-input accent-primary"
                  data-testid="split-retryOnOtherMember"
                />
                {t("groups.documentSplit.retry", "Retry a failed chapter on another member")}
              </label>
              <p id={`${uid}-retry-hint`} className="text-[10px] text-muted-foreground">
                {t(
                  "groups.documentSplit.retryHint",
                  "On by default: a chapter that fails is tried once more by the next member. Off: it goes straight to the failure rule above.",
                )}
              </p>
            </div>
          )}

          <p className="text-[10px] text-muted-foreground" data-testid="split-capacity">
            {t(
              "groups.documentSplit.capacity",
              "{{members}} member(s) × {{perMember}} chapters = at most {{tasks}} tasks; a document with more chapters has neighbouring chapters merged to fit.",
              { members: takers, perMember, tasks: takers * perMember },
            )}
          </p>
          {fieldError("members")}
          <p className="text-[10px] text-muted-foreground">
            {t(
              "groups.documentSplit.estimateHint",
              "The cost is estimated when the run starts, before any model call: above the discussion's cost ceiling (protocol.maxCostPerDiscussion) the run is refused, naming both amounts.",
            )}
          </p>
        </div>
      )}
    </section>
  );
}

/**
 * "Members may share files": the group's `attachmentConfig` (WP-3.4), which
 * offers members the `shareWithGroup` tool. Same write rules as the split
 * panel: minimal keys, and switching off removes a block that was on.
 */
export function GroupMemberSharingSection({
  value,
  stored,
  onChange,
}: {
  value: GroupAttachmentConfig | null | undefined;
  stored: GroupAttachmentConfig | null | undefined;
  onChange: (next: GroupAttachmentConfig | null | undefined) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const enabled = value?.allowMemberSharing === true;
  const problems = memberSharingProblems(value);

  const droppedRef = useRef<GroupAttachmentConfig | null | undefined>(undefined);
  const toggle = (on: boolean) => {
    if (on) onChange({ ...(droppedRef.current ?? value ?? {}), allowMemberSharing: true });
    else {
      droppedRef.current = value;
      onChange(stored?.allowMemberSharing === true ? undefined : stored);
    }
  };

  const setMax = (v: number | undefined) => {
    const next: GroupAttachmentConfig = { ...(value ?? {}) };
    if (v === undefined) delete next.maxSharedPerDiscussion;
    else next.maxSharedPerDiscussion = v;
    onChange(next);
  };

  return (
    <section className="space-y-1.5 border-t border-border pt-2.5" data-testid="group-member-sharing">
      <label className="flex items-center gap-2 text-xs font-medium text-foreground">
        <input
          type="checkbox"
          checked={enabled}
          onChange={(e) => toggle(e.target.checked)}
          className="h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="sharing-enable"
        />
        {t("groups.attachmentConfig.title", "Members may share files")}
      </label>
      <p className="text-[10px] text-muted-foreground">
        {t(
          "groups.attachmentConfig.hint",
          "Offers members the shareWithGroup tool, which hands a file of their own conversation to the discussion. Each member agent must also allow handing files to delegates in its Documents section. A file is refused while the group has a HUMAN member who is not its owner.",
        )}
      </p>
      {enabled && (
        <div className="space-y-0.5 ps-5">
          <div className="flex flex-wrap items-center gap-2">
            <label htmlFor={`${uid}-max`} className="w-40 text-[10px] text-muted-foreground">
              {t("groups.attachmentConfig.max", "Max files per discussion")}
            </label>
            <NumberInput
              id={`${uid}-max`}
              integer
              min={1}
              value={typeof value?.maxSharedPerDiscussion === "number" ? value.maxSharedPerDiscussion : undefined}
              onChange={setMax}
              placeholder={String(MEMBER_SHARING_DEFAULT_MAX)}
              className="h-8 w-24 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="sharing-max"
            />
            <span className="text-[10px] text-muted-foreground">
              {t("groups.attachmentConfig.maxHint", "(default {{n}}; the deployment's bound applies)", {
                n: MEMBER_SHARING_DEFAULT_MAX,
              })}
            </span>
          </div>
          {problems.map((p) => (
            <p key={p.key} role="alert" className="text-[10px] text-destructive" data-testid="sharing-error">
              {t(p.key, { defaultValue: p.fallback, ...(p.values ?? {}) })}
            </p>
          ))}
        </div>
      )}
    </section>
  );
}
