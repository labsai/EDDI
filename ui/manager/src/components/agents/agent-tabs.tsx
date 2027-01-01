import { useEffect, useRef, type KeyboardEvent } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { AGENT_PANEL_ID, AGENT_TABS, type AgentTab } from "./use-agent-tabs";

export function AgentTabStrip({
  tab,
  onSelect,
  modified,
  invalid,
}: {
  tab: AgentTab;
  onSelect: (tab: AgentTab) => void;
  modified: ReadonlySet<AgentTab>;
  invalid: ReadonlySet<AgentTab>;
}) {
  const { t, i18n } = useTranslation();
  const listRef = useRef<HTMLDivElement>(null);
  const labels: Record<AgentTab, string> = {
    overview: t("agentDetail.tabs.overview", "Overview"),
    behavior: t("agentDetail.tabs.behavior", "Behavior"),
    memory: t("agentDetail.tabs.memory", "Memory"),
    safety: t("agentDetail.tabs.safety", "Safety & approvals"),
    publishing: t("agentDetail.tabs.publishing", "Publishing"),
    quality: t("agentDetail.tabs.quality", "Quality"),
    advanced: t("agentDetail.tabs.advanced", "Advanced"),
  };

  // Only the strip scrolls: scrollIntoView would also move the page, and undo a
  // hash link's scroll to its section.
  useEffect(() => {
    const list = listRef.current;
    const active = list?.querySelector<HTMLElement>('[aria-selected="true"]');
    if (!list || !active) return;
    const outer = list.getBoundingClientRect();
    const inner = active.getBoundingClientRect();
    if (inner.left < outer.left) list.scrollLeft -= outer.left - inner.left;
    else if (inner.right > outer.right) list.scrollLeft += inner.right - outer.right;
  }, [tab]);

  function handleKeyDown(e: KeyboardEvent) {
    const index = AGENT_TABS.indexOf(tab);
    const forward = i18n.dir() === "rtl" ? "ArrowLeft" : "ArrowRight";
    const backward = forward === "ArrowRight" ? "ArrowLeft" : "ArrowRight";
    let next: number;
    if (e.key === forward) next = (index + 1) % AGENT_TABS.length;
    else if (e.key === backward) next = (index - 1 + AGENT_TABS.length) % AGENT_TABS.length;
    else if (e.key === "Home") next = 0;
    else if (e.key === "End") next = AGENT_TABS.length - 1;
    else return;
    e.preventDefault();
    const id = AGENT_TABS[next]!;
    onSelect(id);
    listRef.current?.querySelector<HTMLElement>(`#agent-tab-${id}`)?.focus();
  }

  return (
    <div
      ref={listRef}
      role="tablist"
      aria-label={t("agentDetail.tabs.label", "Agent settings")}
      onKeyDown={handleKeyDown}
      className="flex max-w-full gap-1 overflow-x-auto border-b border-border"
    >
      {AGENT_TABS.map((id) => {
        const selected = id === tab;
        return (
          <button
            key={id}
            id={`agent-tab-${id}`}
            type="button"
            role="tab"
            aria-selected={selected}
            aria-controls={AGENT_PANEL_ID}
            tabIndex={selected ? 0 : -1}
            onClick={() => onSelect(id)}
            className={cn(
              "inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap border-b-2 px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
              selected ? "border-primary text-foreground" : "border-transparent text-muted-foreground hover:text-foreground",
            )}
            data-testid={`agent-tab-${id}`}
          >
            {labels[id]}
            {modified.has(id) && (
              <span className="inline-flex items-center" data-testid={`agent-tab-${id}-modified`}>
                <span className="h-1.5 w-1.5 rounded-full bg-warn-500" aria-hidden="true" />
                <span className="sr-only">{t("agentDetail.tabs.modified", "unsaved changes")}</span>
              </span>
            )}
            {invalid.has(id) && (
              <span className="inline-flex items-center" data-testid={`agent-tab-${id}-invalid`}>
                <AlertTriangle className="h-3.5 w-3.5 text-destructive" aria-hidden="true" />
                <span className="sr-only">{t("agentDetail.tabs.invalid", "has an invalid value")}</span>
              </span>
            )}
          </button>
        );
      })}
    </div>
  );
}
