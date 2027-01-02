import { useTranslation } from "react-i18next";
import { ArrowUpCircle, ExternalLink } from "lucide-react";
import { UpdateCheckCard } from "@/components/shared/update-check-card";
import { useUserSurvey } from "@/hooks/use-user-survey";
import { USER_SURVEY_URL } from "@/lib/api/user-survey";

/**
 * "Is a newer EDDI out, and how do I get it?"
 *
 * Its own screen rather than a block on the dashboard: upgrading is a
 * deployment chore an operator goes looking for, not something the daily view
 * should keep offering. The update banner links here.
 */
export function UpdatesPage() {
  const { t } = useTranslation();
  const { enabled: surveyEnabled } = useUserSurvey();

  return (
    // Capped rather than full-bleed: the card is three version cells and a
    // button, which on a wide screen strands the button an inch from anything
    // it relates to — and the release notes below it are prose, which reads
    // badly at 1000px a line.
    <div className="max-w-3xl space-y-6" data-testid="updates-page">
      <div>
        <h1
          className="flex items-center gap-2 text-3xl font-bold text-foreground"
          data-testid="updates-page-title"
        >
          <ArrowUpCircle className="h-8 w-8 text-primary" aria-hidden="true" />
          {t("updates.title", "Updates")}
        </h1>
        <p className="mt-1 text-muted-foreground" data-testid="updates-page-description">
          {t(
            "updates.description",
            "Check whether a newer {{productName}} release is available. Nothing is sent until you ask.",
          )}
        </p>
      </div>

      <UpdateCheckCard />

      {/* The way back to the survey once its dashboard card is gone. Administrators
          only, and absent when switched off or white-labelled, like the card. */}
      {surveyEnabled && (
        <p className="text-sm text-muted-foreground">
          <a
            href={USER_SURVEY_URL}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center gap-1 underline underline-offset-2 hover:no-underline"
            data-testid="updates-survey-link"
          >
            {t("userSurvey.link", "Tell us how you use {{productName}}")}
            <ExternalLink className="h-3 w-3" aria-hidden="true" />
            <span className="sr-only">({t("common.opensNewTab", "opens in new tab")})</span>
          </a>
        </p>
      )}
    </div>
  );
}
