import i18n from "i18next";

// One class-name joiner for the Manager and the primitives it shares with the
// Chat UI (@eddi/ui).
// The formatting helpers the team components share live there too.
export { cn, formatDuration, formatUsd, getInitials, hashColor } from "@eddi/ui";

/**
 * A past timestamp as "5h ago", in the app's language (`Intl.RelativeTimeFormat`).
 * From `dateFrom` days on, the date itself.
 */
export function formatRelativeTime(timestamp: number, dateFrom = Infinity): string {
  if (!timestamp || !Number.isFinite(timestamp)) return "—";
  const diff = Date.now() - timestamp;
  if (diff < 0 || !Number.isFinite(diff)) return "—";
  const lang = i18n.resolvedLanguage ?? i18n.language ?? "en";
  const minutes = Math.floor(diff / 60_000);
  const hours = Math.floor(minutes / 60);
  const days = Math.floor(hours / 24);
  if (days >= dateFrom) return new Date(timestamp).toLocaleDateString(lang);
  // "narrow" is the compact "5h ago" in English; in German it reads "vor 5 m".
  const style = lang.startsWith("en") ? "narrow" : "short";
  if (minutes < 1) return new Intl.RelativeTimeFormat(lang, { style, numeric: "auto" }).format(0, "second");
  const format = new Intl.RelativeTimeFormat(lang, { style });
  if (days > 0) return format.format(-days, "day");
  if (hours > 0) return format.format(-hours, "hour");
  return format.format(-minutes, "minute");
}

/** Agent deployment status color configuration */
export const statusConfig: Record<
  string,
  { label: string; color: string; dot: string }
> = {
  READY: {
    label: "Deployed",
    color: "text-emerald-600 dark:text-emerald-400",
    dot: "bg-emerald-500",
  },
  IN_PROGRESS: {
    label: "Deploying",
    color: "text-warn-600 dark:text-warn-400",
    dot: "bg-warn-500",
  },
  ERROR: {
    label: "Error",
    color: "text-destructive",
    dot: "bg-destructive",
  },
  NOT_FOUND: {
    label: "Not deployed",
    color: "text-muted-foreground",
    dot: "bg-muted-foreground/50",
  },
};

/** Lightweight URL validation — catches obvious non-URLs before hitting the server */
export function isValidUrl(s: string): boolean {
  try {
    const u = new URL(s);
    return u.protocol === "http:" || u.protocol === "https:";
  } catch {
    return false;
  }
}
