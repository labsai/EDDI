import { useTranslation } from "react-i18next";
import { ExternalLink, MessagesSquare } from "lucide-react";
import { Button } from "@eddi/ui";
import { Card, CardContent } from "@/components/ui/card";
import { useUserSurvey } from "@/hooks/use-user-survey";
import { USER_SURVEY_URL } from "@/lib/api/user-survey";

/**
 * Invites administrators to the EDDI user survey.
 *
 * In the flow of the dashboard rather than a pop-up: it must not cover or
 * interrupt anything. The backend decides when it is due and remembers the
 * answer for the whole deployment (`UserSurveyService`).
 */
export function UserSurveyCard() {
  const { t } = useTranslation();
  const { show, answer } = useUserSurvey();
  if (!show) return null;

  return (
    <Card data-testid="user-survey-card">
      <CardContent className="flex flex-wrap items-center justify-between gap-4 py-5">
        <div className="flex min-w-0 flex-1 basis-80 items-start gap-3">
          <MessagesSquare className="mt-0.5 h-6 w-6 shrink-0 text-primary" aria-hidden="true" />
          <div>
            <p className="font-medium">{t("userSurvey.title", "How do you use {{productName}}?")}</p>
            <p className="max-w-prose text-sm text-muted-foreground">
              {t(
                "userSurvey.description",
                "{{productName}} sends us no usage data, so we only know who uses it if you tell us. The survey takes about two minutes and every question is optional. It opens on eddi.technology, and this server sends nothing.",
              )}
            </p>
          </div>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button asChild>
            <a
              href={USER_SURVEY_URL}
              target="_blank"
              rel="noopener noreferrer"
              onClick={() => answer("TAKEN")}
              // A middle click opens it too, and fires no click event.
              onAuxClick={(e) => e.button === 1 && answer("TAKEN")}
              data-testid="user-survey-take"
            >
              {t("userSurvey.take", "Take the survey")}
              <ExternalLink className="h-4 w-4" aria-hidden="true" />
              <span className="sr-only">({t("common.opensNewTab", "opens in new tab")})</span>
            </a>
          </Button>
          <Button variant="outline" onClick={() => answer("LATER")} data-testid="user-survey-later">
            {t("userSurvey.later", "Later")}
          </Button>
          <Button variant="ghost" onClick={() => answer("NEVER")} data-testid="user-survey-never">
            {t("userSurvey.never", "Don't ask again")}
          </Button>
        </div>
      </CardContent>
    </Card>
  );
}
