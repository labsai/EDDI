import { Link } from "react-router-dom";
import { ArrowRight } from "lucide-react";
import { useMayOpenScreen } from "@eddi/app-kit/hooks/use-auth";

/** A link to the page where a section's results live — nothing for a role that may not open it. */
export function ScreenLink({ to, label, testId }: { to: string; label: string; testId?: string }) {
  const mayOpen = useMayOpenScreen();
  if (!mayOpen(to.split("?")[0]!)) return null;
  return (
    <Link
      to={to}
      className="flex w-fit items-center gap-1 text-xs font-medium text-primary underline-offset-2 hover:underline"
      data-testid={testId}
    >
      {label}
      <ArrowRight className="h-3 w-3 rtl:rotate-180" aria-hidden="true" />
    </Link>
  );
}
