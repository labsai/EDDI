import { useId } from "react";
import { useTranslation } from "react-i18next";
import { Input } from "@eddi/app-kit/components/ui/input";

interface TeamsPlatformFieldsProps {
  platformConfig: Record<string, string>;
  onChange: (platformConfig: Record<string, string>) => void;
}

/**
 * The platformConfig of a `teams` integration. Ids only: the bot's
 * credential lives in the EDDI connection named here.
 */
export function TeamsPlatformFields({ platformConfig, onChange }: TeamsPlatformFieldsProps) {
  const { t } = useTranslation();
  const uid = useId();
  const set = (key: string, value: string) => {
    const next = { ...platformConfig };
    if (value.trim()) next[key] = value.trim();
    else delete next[key];
    onChange(next);
  };
  const field = (key: string, label: string, hint: string, placeholder: string) => (
    <div className="space-y-1.5" key={key}>
      <label className="text-sm font-medium text-foreground" htmlFor={`${uid}-${key}`}>{label}</label>
      <Input
        id={`${uid}-${key}`}
        data-testid={`teams-${key}`}
        value={platformConfig[key] ?? ""}
        onChange={(e) => set(key, e.target.value)}
        placeholder={placeholder}
      />
      <p className="text-xs text-muted-foreground">{hint}</p>
    </div>
  );
  return (
    <>
      {field("appId", t("teamsChannel.appId", "Microsoft App ID"),
        t("teamsChannel.appIdHint", "Required. The Azure Bot's Microsoft App ID."), "00000000-0000-0000-0000-000000000000")}
      {field("tenantId", t("teamsChannel.tenantId", "Tenant ID"),
        t("teamsChannel.tenantIdHint", "Required. The Entra tenant of the bot's single-tenant app registration."), "00000000-0000-0000-0000-000000000000")}
      {field("connection", t("teamsChannel.connection", "Connection"),
        t("teamsChannel.connectionHint", "Required. A SERVICE OAuth client-credentials connection for the same app ID, with the tenant's token URL and the scope https://api.botframework.com/.default. Saving obtains one token to prove it."), "teams-bot")}
      {field("allowedTenantIds", t("teamsChannel.allowedTenantIds", "Further allowed tenants"),
        t("teamsChannel.allowedTenantIdsHint", "Optional, comma-separated. Empty means the bot's own tenant only."), "")}
      {field("conversationId", t("teamsChannel.conversationId", "Channel or group chat ID"),
        t("teamsChannel.conversationIdHint", "Optional. A 19:… conversation this integration answers in. Leave empty to serve personal chats."), "19:…@thread.tacv2")}
      <div className="space-y-1.5">
        <label className="flex items-center gap-2 text-sm font-medium text-foreground cursor-pointer">
          <input
            type="checkbox"
            data-testid="teams-aiLabel"
            checked={platformConfig.aiLabel?.trim().toLowerCase() !== "false"}
            onChange={(e) => {
              const next = { ...platformConfig };
              if (e.target.checked) delete next.aiLabel;
              else next.aiLabel = "false";
              onChange(next);
            }}
            className="accent-primary"
          />
          {t("teamsChannel.aiLabel", "Label answers as AI-generated")}
        </label>
        <p className="text-xs text-muted-foreground">
          {t("teamsChannel.aiLabelHint", "Teams shows an \"AI generated\" label on the agent's answers. Thumbs-up/down buttons appear when the agent's version takes reply ratings.")}
        </p>
      </div>
    </>
  );
}
