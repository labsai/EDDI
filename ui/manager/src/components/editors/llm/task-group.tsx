import { useCallback, useContext, useEffect, useId, useMemo, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, ChevronDown, ChevronRight } from "lucide-react";
import { EditorSectionOverridesContext } from "@eddi/app-kit/components/editors/editor-section-overrides";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";

export interface TaskGroupProps {
  id: string;
  title: string;
  description: string;
  /** What the group holds, shown on the collapsed row. */
  summary: string;
  /** A value in the task itself that is not accepted; reporters inside add to it. */
  problem?: boolean;
  modified?: boolean;
  /** A search match: open whatever the user's toggle says. */
  forceOpen?: boolean;
  /** Filtered out by the search: hidden, never unmounted. */
  hidden?: boolean;
  children: ReactNode;
}

/**
 * One collapsed row of related settings. The content is mounted on first need and
 * then only hidden, so half-typed drafts and validity reports survive.
 */
export function TaskGroup({
  id,
  title,
  description,
  summary,
  problem = false,
  modified,
  forceOpen,
  hidden,
  children,
}: TaskGroupProps) {
  const { t } = useTranslation();
  const panelId = useId();
  // Closed even when it holds values: the row names them. Only a problem (or a
  // search match) opens it unasked.
  const [userOpen, setUserOpen] = useState(problem);
  // A problem that appears later (a server refusal) opens the group once.
  useEffect(() => {
    if (problem) setUserOpen(true);
  }, [problem]);
  const open = userOpen || !!forceOpen;
  const [wasOpen, setWasOpen] = useState(open);
  if (open && !wasOpen) setWasOpen(true);

  // Listen to what fields inside report, and pass it on to the editor layout.
  const parent = useContext(EditorValidityContext);
  const [reported, setReported] = useState<Readonly<Record<string, boolean>>>({});
  const report = useCallback(
    (reportId: string, reason: string | null) => {
      parent?.report(reportId, reason);
      setReported((current) => {
        if (!!current[reportId] === !!reason) return current;
        const next = { ...current };
        if (reason) next[reportId] = true;
        else delete next[reportId];
        return next;
      });
    },
    [parent],
  );
  const validity = useMemo(() => ({ report }), [report]);
  const hasProblem = problem || Object.keys(reported).length > 0;
  const hasReport = Object.keys(reported).length > 0;
  useEffect(() => {
    if (hasReport) setUserOpen(true);
  }, [hasReport]);

  return (
    <div className="rounded-lg border border-border bg-card/40" data-testid={`llm-group-${id}`} hidden={hidden} data-open={open}>
      <h4>
        <button
          type="button"
          onClick={() => setUserOpen(!open)}
          aria-expanded={open}
          aria-controls={panelId}
          className="flex w-full flex-wrap items-center gap-x-2 gap-y-0.5 rounded-lg px-3 py-2 text-start hover:bg-secondary/40 focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          data-testid={`llm-group-${id}-toggle`}
        >
          {open ? (
            <ChevronDown className="h-3.5 w-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
          ) : (
            <ChevronRight className="h-3.5 w-3.5 shrink-0 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
          )}
          <span className="text-xs font-semibold text-foreground">{title}</span>
          {hasProblem && (
            <span
              className="inline-flex items-center gap-1 rounded-full bg-destructive/15 px-1.5 text-[10px] font-semibold text-destructive dark:text-red-400"
              data-testid={`llm-group-${id}-problem`}
            >
              <AlertTriangle className="h-2.5 w-2.5" aria-hidden="true" />
              {t("llmEditor.group.needsAttention", "Needs attention")}
            </span>
          )}
          {modified && (
            <span
              className="rounded-full bg-warn-100 px-1.5 text-[10px] font-medium text-warn-800 dark:bg-warn-900/30 dark:text-warn-400"
              data-testid={`llm-group-${id}-modified`}
            >
              {t("editor.modified", "Modified")}
            </span>
          )}
          <span
            className="ms-auto min-w-0 max-w-full truncate text-[10px] text-muted-foreground"
            title={summary}
            data-testid={`llm-group-${id}-summary`}
          >
            {summary}
          </span>
          <span className="basis-full truncate ps-5 text-[10px] text-muted-foreground">{description}</span>
        </button>
      </h4>
      {(wasOpen || problem) && (
        <div id={panelId} className="space-y-3 border-t border-border px-3 py-3" hidden={!open}>
          <EditorValidityContext.Provider value={validity}>{children}</EditorValidityContext.Provider>
        </div>
      )}
    </div>
  );
}

export interface SettingBlockProps {
  /** Whether the task has something set here, or a problem: the section starts open. */
  defaultOpen: boolean;
  /** Undefined while not searching. */
  match?: boolean;
  /** Keep a non-matching block visible: its whole group matched. */
  keep?: boolean;
  children: ReactNode;
}

/** One section inside a group: tells an `EditorSection` in it how to start. */
export function SettingBlock({ defaultOpen, match, keep, children }: SettingBlockProps) {
  const overrides = useMemo(
    () => ({ defaultOpen, forceOpen: match === true, keepMounted: true }),
    [defaultOpen, match],
  );
  return (
    <EditorSectionOverridesContext.Provider value={overrides}>
      <div hidden={match === false && !keep}>{children}</div>
    </EditorSectionOverridesContext.Provider>
  );
}
