// stat-card.tsx — KPI stat card for analytics dashboard

import type { ReactNode } from "react";

interface StatCardProps {
  label: string;
  value: ReactNode;
  subtitle?: string;
  icon: React.ComponentType<{ className?: string }>;
  delay?: number;
}

function StatCard({ label, value, subtitle, icon: Icon, delay = 0 }: StatCardProps) {

  return (
    <div
      className="rounded-xl border border-border bg-card p-4 sm:p-5 br-card-premium br-card-enter"
      style={{ "--enter-delay": `${delay}ms` } as React.CSSProperties}
    >
      {/* On a phone the cards sit two abreast and a long word ("Abschlussquote")
          leaves no room beside it, so the icon goes on top. */}
      <div className="flex flex-col-reverse items-start gap-2 sm:flex-row sm:justify-between">
        <div className="min-w-0 max-w-full flex-1 break-words">
          <p className="text-xs text-muted-foreground uppercase tracking-wider hyphens-auto">
            {label}
          </p>
          <p className="mt-1 text-2xl font-bold">{value}</p>
          {subtitle && (
            <p className="mt-1 text-sm text-muted-foreground">{subtitle}</p>
          )}
        </div>
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-muted">
          <Icon className="h-5 w-5 text-muted-foreground" />
        </div>
      </div>
    </div>
  );
}

export { StatCard };
export type { StatCardProps };
