import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import { ChevronDown, Settings } from "lucide-react";
import { AppLink } from "@eddi/app-kit/components/shared/app-link";
import { cn } from "@eddi/app-kit/lib/utils";
import { KnowledgeHealthCard } from "@/components/workforce/knowledge-health-card";
import { TemplatesPanel } from "@/components/workforce/templates-panel";
import { CatalogPreview } from "@/components/workforce/catalog-view";
import { useStoredFlag } from "@/hooks/use-stored-flag";
import type { DiscussionTemplate } from "@/hooks/use-templates";

/**
 * What only people who build need on Home: templates, knowledge health, what
 * end users are offered and the way to the Manager. Closed until asked for, so
 * the page stays about chatting; the choice is remembered. Its queries run only
 * while it is open. Render it for authors only.
 */
export function HomeAuthorSection() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [open, toggle] = useStoredFlag("workforce-home-author-open", false);

  return (
    <section
      aria-label={t("Workforce.home.authorSection", "Build and manage")}
      className="border-t border-border pt-4"
      data-testid="home-author-section"
    >
      <h2>
        <button
          type="button"
          onClick={toggle}
          aria-expanded={open}
          data-testid="home-author-toggle"
          className="flex w-full items-center gap-2 rounded text-start text-lg font-semibold text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <ChevronDown className={cn("h-4 w-4 shrink-0 transition-transform", !open && "-rotate-90 rtl:rotate-90")} aria-hidden="true" />
          {t("Workforce.home.authorSection", "Build and manage")}
        </button>
      </h2>
      <p className="mt-0.5 text-sm text-muted-foreground">
        {t("Workforce.home.authorSectionHint", "Templates, knowledge health and what end users see. Only people who build agents see this.")}
      </p>

      {open && (
        <div className="mt-4 space-y-8">
          <TemplatesPanel
            onUseTemplate={(template: DiscussionTemplate) => navigate(`/workforce/new?template=${template.id}`)}
          />
          <KnowledgeHealthCard />
          <CatalogPreview />
          <AppLink
            to="/manage/agents"
            data-testid="home-manage-agents"
            className="inline-flex items-center gap-2 rounded text-sm font-medium text-primary hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <Settings className="h-4 w-4" aria-hidden="true" />
            {t("quickActions.manageWorkforce", "Manage agents")}
          </AppLink>
        </div>
      )}
    </section>
  );
}
