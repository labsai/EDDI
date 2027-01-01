import { useContext, useId, useState } from "react";
import { ChevronDown, ChevronRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { EditorSectionOverridesContext } from "./editor-section-overrides";

/**
 * Shared collapsible section wrapper used across all form editors.
 *
 * Two visual variants:
 * - `"inline"` (default): lightweight header, no card border — used inside editor forms
 * - `"card"`: full card wrapper with border + padding — used in agent detail sections
 */

export interface EditorSectionProps {
  label: string;
  defaultOpen?: boolean;
  icon?: React.ComponentType<{ className?: string }>;
  accent?: string;
  variant?: "inline" | "card";
  /** `data-testid` of the header button that opens and collapses the section. */
  toggleTestId?: string;
  /**
   * Marks the section as holding unsaved edits — a pill beside the label (shown
   * on the header, so a collapsed section still says so).
   */
  modified?: boolean;
  children: React.ReactNode;
}

export function EditorSection({
  label,
  defaultOpen = true,
  icon: Icon,
  accent,
  variant = "inline",
  toggleTestId,
  modified = false,
  children,
}: EditorSectionProps) {
  const { t } = useTranslation();
  const overrides = useContext(EditorSectionOverridesContext);
  const [userOpen, setUserOpen] = useState(overrides?.defaultOpen ?? defaultOpen);
  const open = userOpen || !!overrides?.forceOpen;
  const [wasOpen, setWasOpen] = useState(open);
  if (open && !wasOpen) setWasOpen(true);
  const mounted = open || (!!overrides?.keepMounted && wasOpen);
  // While forced open the header has nothing to collapse.
  const toggle = () => setUserOpen(!open);
  const content = <EditorSectionOverridesContext.Provider value={null}>{children}</EditorSectionOverridesContext.Provider>;
  const modifiedPill = modified && (
    <span
      className="inline-flex items-center gap-1 rounded-full bg-warn-100 px-2 py-0.5 text-[10px] font-medium normal-case tracking-normal text-warn-800 dark:bg-warn-900/30 dark:text-warn-400"
      data-testid="section-modified"
    >
      <span className="h-1.5 w-1.5 rounded-full bg-warn-500" aria-hidden="true" />
      {t("editor.modified", "Modified")}
    </span>
  );
  const panelId = useId();

  if (variant === "card") {
    // The heading wraps the button (not the other way round): a heading inside a
    // button is invalid and flattens to plain button text for assistive tech.
    return (
      <section className="rounded-xl border bg-card shadow-sm">
        <h2 className="text-lg font-semibold text-foreground">
          <button
            type="button"
            onClick={toggle}
            aria-expanded={open}
            aria-controls={panelId}
            data-testid={toggleTestId}
            className="flex w-full items-center gap-2 border-b border-border p-5 text-start"
          >
            {open ? (
              <ChevronDown className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
            ) : (
              <ChevronRight className="h-4 w-4 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
            )}
            {Icon && <Icon className={`h-5 w-5 ${accent ?? "text-primary"}`} aria-hidden="true" />}
            {label}
            {modifiedPill}
          </button>
        </h2>
        {mounted && (
          <div id={panelId} className="p-5 space-y-4" hidden={!open}>
            {content}
          </div>
        )}
      </section>
    );
  }

  return (
    <div>
      <button
        type="button"
        onClick={toggle}
        aria-expanded={open}
        aria-controls={panelId}
        data-testid={toggleTestId}
        className="mb-1.5 flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground hover:text-foreground transition-colors"
      >
        {open ? (
          <ChevronDown className="h-3 w-3" />
        ) : (
          <ChevronRight className="h-3 w-3 rtl:rotate-180" />
        )}
        {Icon && <Icon className={`h-3.5 w-3.5 ${accent ?? ""}`} />}
        {label}
        {modifiedPill}
      </button>
      {mounted && (
        <div id={panelId} className="space-y-2" hidden={!open}>
          {content}
        </div>
      )}
    </div>
  );
}
