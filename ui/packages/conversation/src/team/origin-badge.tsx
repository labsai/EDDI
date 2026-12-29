import { useTranslation } from "react-i18next";
import { Mail, Rss } from "lucide-react";

/**
 * Where work that did not start with a person came from: a mail (`email`) or a
 * source watch's feed (`feed`). Renders nothing for anything a person started,
 * and for an origin this UI does not know.
 */
export function OriginBadge({ origin }: { origin?: string | null }) {
  const { t } = useTranslation();
  if (origin !== "email" && origin !== "feed") return null;
  const Icon = origin === "email" ? Mail : Rss;
  return (
    <span
      className="inline-flex items-center gap-1 rounded-full bg-muted px-1.5 py-0 text-[10px] font-medium text-muted-foreground"
      data-testid={`origin-badge-${origin}`}
    >
      <Icon className="h-2.5 w-2.5" aria-hidden="true" />
      {origin === "email" ? t("groups.turnOrigin.email", "From mail") : t("groups.turnOrigin.feed", "From a feed")}
    </span>
  );
}
