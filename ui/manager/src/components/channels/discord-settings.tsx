import { useId, useState } from "react";
import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button, Badge } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import {
  discordEventsEndpointUrl,
  discordInteractionsEndpointUrl,
  getChannelCurrentVersion,
  registerDiscordCommands,
  type DiscordCommandRegistration,
} from "@/lib/api/channels";
import { discordInstallUrl, isDiscordSnowflake, isDiscordSnowflakeList } from "@/lib/discord-channel";

interface DiscordPlatformFieldsProps {
  platformConfig: Record<string, string>;
  onChange: (platformConfig: Record<string, string>) => void;
}

/**
 * The platformConfig of a `discord` integration. Ids and options only: the
 * bot token lives in the EDDI connection named here.
 */
export function DiscordPlatformFields({ platformConfig, onChange }: DiscordPlatformFieldsProps) {
  const { t } = useTranslation();
  const uid = useId();
  const set = (key: string, value: string) => {
    const next = { ...platformConfig };
    if (value.trim()) next[key] = value.trim();
    else delete next[key];
    onChange(next);
  };
  const field = (key: string, label: string, hint: string, placeholder: string, error?: string, required = false) => (
    <div className="space-y-1.5" key={key}>
      <label className="text-sm font-medium text-foreground" htmlFor={`${uid}-${key}`}>{label}</label>
      <Input
        id={`${uid}-${key}`}
        data-testid={`discord-${key}`}
        value={platformConfig[key] ?? ""}
        onChange={(e) => set(key, e.target.value)}
        placeholder={placeholder}
        required={required || undefined}
        aria-required={required || undefined}
        aria-invalid={error ? true : undefined}
        aria-describedby={error ? `${uid}-${key}-hint ${uid}-${key}-error` : `${uid}-${key}-hint`}
      />
      <p className="text-xs text-muted-foreground" id={`${uid}-${key}-hint`}>{isolateReferences(hint)}</p>
      {error ? (
        <p className="text-xs text-destructive" id={`${uid}-${key}-error`} role="alert" data-testid={`discord-${key}-invalid`}>{error}</p>
      ) : null}
    </div>
  );
  const approversValid = isDiscordSnowflakeList(platformConfig.hitlApproverUserIds);
  return (
    <>
      {field("applicationId", t("discordChannel.applicationId", "Application ID"),
        t("discordChannel.applicationIdHint", "Required. Developer Portal → General Information → Application ID."), "111222333444555666", undefined, true)}
      {field("publicKey", t("discordChannel.publicKey", "Public key"),
        t("discordChannel.publicKeyHint", "Required. Developer Portal → General Information → Public Key (64 hex characters). It is public; {{productName}} verifies every request with it."), "", undefined, true)}
      {field("connection", t("discordChannel.connection", "Connection"),
        t("discordChannel.connectionHint", "Required. A SERVICE static connection sending 'Authorization: Bot ${vault:…}' with the bot token, allowed to reach https://discord.com. On save, {{productName}} asks Discord which application the token belongs to."), "discord-bot", undefined, true)}
      {field("allowedGuildIds", t("discordChannel.allowedGuildIds", "Allowed server IDs"),
        t("discordChannel.allowedGuildIdsHint", "Required, comma-separated. Commands from any other server are refused."), "123456789012345678", undefined, true)}
      {field("channelId", t("discordChannel.channelId", "Text channel ID"),
        t("discordChannel.channelIdHint", "Required. The text channel this integration answers in; it answers in threads it starts there."), "987654321098765432", undefined, true)}
      {field("commandName", t("discordChannel.commandName", "Slash command"),
        t("discordChannel.commandNameHint", "Optional, lower-case, 1–32 characters. Default: eddi."), "eddi")}
      {field("hitlApproverUserIds", t("discordChannel.hitlApproverUserIds", "Approver user IDs"),
        t("discordChannel.hitlApproverUserIdsHint", "Optional, comma-separated Discord user IDs. Only these Discord users can approve or reject a paused turn from the approval card; leave empty for cards without buttons."),
        "123456789012345678",
        approversValid ? undefined : t("discordChannel.hitlApproverUserIdsInvalid", "Every entry must be a Discord user ID: 17–20 digits, separated by commas."))}
    </>
  );
}

interface DiscordSetupProps {
  integrationId: string | undefined;
  platformConfig: Record<string, string>;
  /** Whether the page has unsaved edits: registration uses the stored version. */
  dirty: boolean;
  /**
   * The version on screen. Registration always uses the CURRENT stored version,
   * so it is refused when this one is older.
   */
  version?: number;
  /** Opens another version of this integration. */
  onOpenVersion?: (version: number) => void;
}

/**
 * The Discord setup steps on a saved integration: the two endpoint URLs for the
 * Developer Portal, the install link, and slash-command registration.
 */
export function DiscordSetup({ integrationId, platformConfig, dirty, version, onOpenVersion }: DiscordSetupProps) {
  const { t } = useTranslation();
  const [registering, setRegistering] = useState(false);
  // The current version, when it turned out newer than the one on screen.
  const [newer, setNewer] = useState<number | null>(null);
  const [result, setResult] = useState<DiscordCommandRegistration | null>(null);
  const applicationId = platformConfig.applicationId ?? "";
  // The URLs carry the id as a path segment: anything but a snowflake shows none.
  const validApplicationId = isDiscordSnowflake(applicationId);
  const origin = window.location.origin;

  const register = async () => {
    if (!integrationId) return;
    setRegistering(true);
    try {
      // The backend registers the current version: checked at the click, so a
      // version saved elsewhere since the page opened is caught too.
      if (version !== undefined) {
        const current = await getChannelCurrentVersion(integrationId);
        if (current !== version) {
          setNewer(current);
          return;
        }
      }
      setNewer(null);
      // The version shown goes along: a save between the check above and this call is
      // refused by the backend (409) instead of registered.
      const registration = await registerDiscordCommands(integrationId, version);
      setResult(registration);
      const failed = registration.guilds.filter((g) => g.status < 200 || g.status >= 300).length;
      if (failed === 0) toast.success(t("discordChannel.registered", "Slash command registered"));
      else toast.error(t("discordChannel.registerPartial", "Registration failed in {{failed}} of {{total}} servers", { failed, total: registration.guilds.length }));
    } catch (err) {
      if (isApiError(err) && err.status === 409 && version !== undefined) {
        try {
          setNewer(await getChannelCurrentVersion(integrationId));
          return;
        } catch {
          // fall through to the error toast
        }
      }
      toast.error(getErrorMessage(err));
    } finally {
      setRegistering(false);
    }
  };

  return (
    <div className="space-y-3 text-xs text-muted-foreground" data-testid="discord-setup">
      {validApplicationId ? (
        <>
          <div className="space-y-1">
            <p className="font-medium text-foreground">{t("discordChannel.interactionsUrl", "Interactions Endpoint URL")}</p>
            <code className="block rounded-lg bg-background border border-border px-3 py-2 font-mono break-all" data-testid="discord-interactions-url">
              {discordInteractionsEndpointUrl(origin, applicationId)}
            </code>
            <p>{t("discordChannel.interactionsUrlHint", "Paste it into the Developer Portal → General Information → Interactions Endpoint URL. One URL per application; Discord checks it with a signed PING.")}</p>
          </div>
          <div className="space-y-1">
            <p className="font-medium text-foreground">{t("discordChannel.eventsUrl", "Webhook Events URL (optional)")}</p>
            <code className="block rounded-lg bg-background border border-border px-3 py-2 font-mono break-all" data-testid="discord-events-url">
              {discordEventsEndpointUrl(origin, applicationId)}
            </code>
            <p>{t("discordChannel.eventsUrlHint", "Developer Portal → Webhooks. Subscribe to Application Authorized to be warned when the bot is added to a server outside the allowed list.")}</p>
          </div>
          <div className="space-y-1">
            <p className="font-medium text-foreground">{t("discordChannel.install", "Install the bot")}</p>
            <a className="text-primary underline break-all" href={discordInstallUrl(applicationId)} target="_blank" rel="noreferrer noopener" data-testid="discord-install-link">
              {t("discordChannel.installLink", "Open the install link")}
            </a>
            <p>{t("discordChannel.installHint", "Installs the app in a server with the bot and applications.commands scopes and the thread permissions it needs. Turn off User Install in the Developer Portal: user-installed commands are refused.")}</p>
          </div>
        </>
      ) : null}
      <div className="space-y-2">
        <p>{t("discordChannel.registerHint", "Register the slash command in every allowed server after saving, and again when the command name or the server list changes.")}</p>
        <Button size="sm" variant="outline" data-testid="discord-register-commands" disabled={!integrationId || dirty || registering} onClick={register}>
          {t("discordChannel.register", "Register slash command")}
        </Button>
        {newer !== null ? (
          <div className="space-y-1" data-testid="discord-register-stale">
            <p className="text-destructive">
              {t("discordChannel.registerStale", "This page shows version {{version}}; registration would use the current version {{current}}. Open the current version to register.", { version, current: newer })}
            </p>
            {onOpenVersion ? (
              <Button
                size="sm"
                variant="link"
                className="h-auto p-0"
                data-testid="discord-open-current"
                onClick={() => {
                  onOpenVersion(newer);
                  setNewer(null);
                }}
              >
                {t("discordChannel.openCurrent", "Open version {{current}}", { current: newer })}
              </Button>
            ) : null}
          </div>
        ) : null}
        {result ? (
          <ul className="space-y-1" data-testid="discord-register-result">
            {result.guilds.map((g) => (
              <li key={g.guildId} className="flex flex-wrap items-center gap-2" data-testid={`discord-register-${g.guildId}`}>
                <code className="font-mono">{g.guildId}</code>
                <Badge variant={g.status >= 200 && g.status < 300 ? "success" : "destructive"}>{g.status || "—"}</Badge>
                {g.error ? <span>{g.error}</span> : null}
              </li>
            ))}
          </ul>
        ) : null}
      </div>
    </div>
  );
}
