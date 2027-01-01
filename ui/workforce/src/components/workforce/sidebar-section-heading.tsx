import { ChevronDown } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";

/** A sidebar section's title, which also opens and closes the section. */
export function SidebarSectionHeading({
  label,
  open,
  onToggle,
  testId,
  action,
}: {
  label: string;
  open: boolean;
  onToggle: () => void;
  testId: string;
  /** A control beside the title, such as "New agent team". */
  action?: React.ReactNode;
}) {
  return (
    <div className="flex items-center gap-1 pb-1 pt-2">
      <h2 className="min-w-0 flex-1">
        <button
          type="button"
          onClick={onToggle}
          aria-expanded={open}
          data-testid={testId}
          className="flex w-full items-center gap-1 rounded ps-2 pe-2 py-0.5 text-start text-xs font-medium uppercase tracking-wider text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <span className="min-w-0 truncate">{label}</span>
          <ChevronDown
            className={cn("h-3 w-3 shrink-0 transition-transform", !open && "-rotate-90 rtl:rotate-90")}
            aria-hidden="true"
          />
        </button>
      </h2>
      {action}
    </div>
  );
}
