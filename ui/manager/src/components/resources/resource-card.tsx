import { useTranslation } from "react-i18next";
import {
  Copy,
  Trash2,
  MoreVertical,
  ExternalLink,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import type { AgentDescriptor } from "@eddi/app-kit/lib/api/agents";
import { useState } from "react";
import { Link } from "react-router-dom";
import { accessFor } from "@/lib/access";
import { getResourceType } from "@eddi/app-kit/lib/api/resources";
import { getResourceTypeIcon } from "@eddi/app-kit/lib/resource-type-icons";

interface ResourceCardProps {
  item: AgentDescriptor & { id: string; version: number };
  typeSlug: string;
  onDuplicate: (id: string, version: number) => void;
  onDelete: (id: string, version: number) => void;
}

export function ResourceCard({
  item,
  typeSlug,
  onDuplicate,
  onDelete,
}: ResourceCardProps) {
  const { t } = useTranslation();
  const [menuOpen, setMenuOpen] = useState(false);
  // Derived here rather than taken as a prop, so a caller cannot forget to
  // pass it and silently get the unrestricted menu back.
  const access = accessFor(item.callerLevel);
  const Icon = getResourceTypeIcon(typeSlug);
  const timeAgo = formatTimeAgo(item.lastModifiedOn);

  return (
    <div
      className={cn(
        "group relative flex flex-col rounded-xl border bg-card p-5 shadow-sm transition-all duration-200",
        "hover:shadow-md hover:border-primary/30"
      )}
      data-testid={`resource-card-${item.id}`}
    >
      {/* Icon + menu */}
      <div className="flex items-start justify-between">
        <div className="rounded-lg bg-primary/10 p-2">
          <Icon className="h-5 w-5 text-primary" />
        </div>

        {/* Context menu. Hidden outright when the caller may do neither of the
            things in it — an empty menu is worse than no menu. */}
        {(access.canView || access.canOwn) && (
          <div
            className="relative"
            onKeyDown={(e) => {
              if (e.key === "Escape" && menuOpen) {
                e.preventDefault();
                setMenuOpen(false);
              }
            }}
          >
            <button
              type="button"
              onClick={() => setMenuOpen(!menuOpen)}
              aria-label={t("common.moreActions", "More actions")}
              aria-expanded={menuOpen}
              className="reveal-on-touch rounded-md p-1 text-muted-foreground opacity-0 transition-opacity hover:bg-secondary hover:text-foreground group-hover:opacity-100 group-focus-within:opacity-100 [@media(hover:none)]:p-2"
              data-testid={`resource-menu-${item.id}`}
            >
              <MoreVertical className="h-4 w-4" />
            </button>
            {menuOpen && (
              <>
                <div
                  className="fixed inset-0 z-40"
                  onClick={() => setMenuOpen(false)}
                />
                <div className="absolute inset-e-0 z-50 mt-1 w-44 rounded-lg border bg-popover py-1 shadow-lg">
                  {access.canView && getResourceType(typeSlug)?.duplicable !== false && (
                    <button
                      onClick={() => {
                        onDuplicate(item.id, item.version);
                        setMenuOpen(false);
                      }}
                      className="flex w-full items-center gap-2 px-3 py-2 text-sm text-popover-foreground hover:bg-secondary"
                      data-testid={`resource-card-duplicate-${item.id}`}
                    >
                      <Copy className="h-4 w-4" />
                      {t("common.duplicate")}
                    </button>
                  )}
                  {access.canOwn && (
                    <button
                      onClick={() => {
                        onDelete(item.id, item.version);
                        setMenuOpen(false);
                      }}
                      className="flex w-full items-center gap-2 px-3 py-2 text-sm text-destructive hover:bg-destructive/10"
                      data-testid={`resource-card-delete-${item.id}`}
                    >
                      <Trash2 className="h-4 w-4" />
                      {t("common.delete")}
                    </button>
                  )}
                </div>
              </>
            )}
          </div>
        )}
      </div>

      {/* Info */}
      <div className="mt-4 flex-1">
        <Link
          to={`/manage/resources/${typeSlug}/${item.id}`}
          className="wrap-anywhere text-lg font-semibold text-foreground hover:text-primary transition-colors"
        >
          {item.name || t("resources.unnamed", "Unnamed Resource")}
          <ExternalLink className="ms-1 inline h-3.5 w-3.5 opacity-0 group-hover:opacity-50" />
        </Link>
        <p className="mt-0.5 font-mono text-xs text-muted-foreground/70 truncate" title={item.id}>
          {item.id}
        </p>
        <p className="mt-1 line-clamp-2 text-sm text-muted-foreground">
          {item.description || t("resources.noDescription", "No description")}
        </p>
      </div>

      {/* Footer */}
      <div className="mt-4 flex items-center justify-between border-t border-border pt-3">
        <span
          className="text-xs text-muted-foreground"
          title={new Date(item.lastModifiedOn).toLocaleString()}
        >
          {timeAgo}
        </span>
        <span className="rounded-full bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary">
          v{item.version}
        </span>
      </div>
    </div>
  );
}

function formatTimeAgo(timestamp: number): string {
  const now = Date.now();
  const diff = now - timestamp;
  const minutes = Math.floor(diff / 60000);
  const hours = Math.floor(diff / 3600000);
  const days = Math.floor(diff / 86400000);

  if (minutes < 1) return "Just now";
  if (minutes < 60) return `${minutes}m ago`;
  if (hours < 24) return `${hours}h ago`;
  if (days < 30) return `${days}d ago`;
  return new Date(timestamp).toLocaleDateString();
}
