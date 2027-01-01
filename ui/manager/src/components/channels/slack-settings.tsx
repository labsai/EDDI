import { useEffect, useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { Input } from "@eddi/app-kit/components/ui/input";

interface SlackWorkspaceFieldProps {
  value: string;
  onChange: (teamId: string) => void;
  /** The last save was refused because the workspace ID is missing. */
  needed: boolean;
  testId: string;
  /** The smaller label of the detail page. */
  compact?: boolean;
}

/** The optional workspace ID (`platformConfig.teamId`) of a Slack integration. */
export function SlackWorkspaceField({ value, onChange, needed, testId, compact = false }: SlackWorkspaceFieldProps) {
  const { t } = useTranslation();
  const uid = useId();
  const input = useRef<HTMLInputElement>(null);
  const missing = needed && !value.trim();
  // To the field, wherever the form is scrolled to.
  useEffect(() => {
    if (missing) input.current?.focus();
  }, [missing]);

  return (
    <div className={compact ? "space-y-1" : "space-y-1.5"}>
      <label htmlFor={uid} className={compact ? "text-xs font-medium" : "text-sm font-medium text-foreground"}>
        {t("channels.workspaceId", "Workspace ID (optional)")}
      </label>
      <Input
        ref={input}
        id={uid}
        data-testid={testId}
        value={value}
        onChange={(e) => onChange(e.target.value.trim())}
        placeholder="T0123ABCDEF"
        aria-invalid={missing || undefined}
        aria-describedby={missing ? `${uid}-hint ${uid}-error` : `${uid}-hint`}
      />
      <p className="text-xs text-muted-foreground" id={`${uid}-hint`}>
        {t(
          "channels.workspaceIdHint",
          "The ID of your Slack workspace; it starts with T. To find it, open Slack in a browser: it is the part of the address after app.slack.com/client/. You only need to enter it when you are asked to; otherwise the workspace is taken from the bot token.",
        )}
      </p>
      {missing && (
        <p className="text-xs text-destructive" id={`${uid}-error`} role="alert" data-testid={`${testId}-needed`}>
          {t(
            "channels.workspaceIdNeeded",
            "Please enter the workspace ID. It is needed because there are other Slack integrations that you may not edit, and this one must not serve the same workspace. Nothing was saved yet.",
          )}
        </p>
      )}
    </div>
  );
}
