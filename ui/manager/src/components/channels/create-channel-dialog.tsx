import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";
import { useState, useCallback } from "react";
import { toast } from "sonner";
import { useTranslation } from "react-i18next";
import { ChevronRight, ChevronLeft, AlertCircle } from "lucide-react";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { SlackWorkspaceField } from "./slack-settings";
import { SchemeHint } from "./webhook-settings";
import { EmailPlatformFields } from "./email-settings";
import { DiscordPlatformFields } from "./discord-settings";
import { discordConfigProblems } from "@/lib/discord-channel";
import { TeamsPlatformFields } from "./teams-settings";
import { WatchSourcesFields } from "./watch-settings";
import { newWatchSettings, watchProblems, type WatchSettings } from "@/lib/watch-channel";
import { watchProblemText } from "@/lib/watch-problem-text";
import { teamsConfigProblems } from "@/lib/teams-channel";
import {
  emailConfigProblems,
  emailControlProblems,
  emailRelayHost,
  initialEmailPlatformConfig,
  withEmailFixedKeys,
  type EmailControlLike,
} from "@/lib/email-channel";
import { channelErrorMessage, isSlackWorkspaceNeeded, toastChannelWarnings } from "@/lib/email-channel-messages";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { isEmptyOrReference } from "@/lib/channel-secrets";
import { StepDots } from "@/components/shared/step-dots";
import { useCreateChannel } from "@/hooks/use-channels";
import {
  CHANNEL_TYPES,
  WEBHOOK_SIGNATURE_SCHEMES,
  createDefaultTarget,
  type ChannelIntegrationConfiguration,
} from "@/lib/api/channels";

interface CreateChannelDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onCreated?: (id: string) => void;
  defaultAgentId?: string;
}

type Step = "type" | "credentials" | "target";
const STEPS: Step[] = ["type", "credentials", "target"];

export function CreateChannelDialog({
  open,
  onOpenChange,
  onCreated,
  defaultAgentId,
}: CreateChannelDialogProps) {
  const { t } = useTranslation();
  const createMutation = useCreateChannel();

  const [step, setStep] = useState<Step>("type");
  const [name, setName] = useState("");
  const [channelType, setChannelType] = useState("slack");
  const [channelId, setChannelId] = useState("");
  const [teamId, setTeamId] = useState("");
  // The last attempt was refused because the workspace ID is missing.
  const [teamIdNeeded, setTeamIdNeeded] = useState(false);
  const [botToken, setBotToken] = useState("");
  const [signingSecret, setSigningSecret] = useState("");
  const [signatureScheme, setSignatureScheme] = useState("eddi-v1");
  const [emailConfig, setEmailConfig] = useState<Record<string, string>>(initialEmailPlatformConfig);
  const [discordConfig, setDiscordConfig] = useState<Record<string, string>>({});
  const [teamsConfig, setTeamsConfig] = useState<Record<string, string>>({});
  const [emailControl, setEmailControl] = useState<EmailControlLike | null>(null);
  const [targetAgentId, setTargetAgentId] = useState(defaultAgentId ?? "");
  const [watch, setWatch] = useState<WatchSettings>(newWatchSettings);

  const reset = useCallback(() => {
    setStep("type");
    setName("");
    setChannelType("slack");
    setChannelId("");
    setTeamId("");
    setTeamIdNeeded(false);
    setBotToken("");
    setSigningSecret("");
    setSignatureScheme("eddi-v1");
    setEmailConfig(initialEmailPlatformConfig());
    setDiscordConfig({});
    setTeamsConfig({});
    setEmailControl(null);
    setWatch(newWatchSettings());
    setTargetAgentId(defaultAgentId ?? "");
  }, [defaultAgentId]);

  const isWebhook = channelType === "webhook";
  const isEmail = channelType === "email";
  const isDiscord = channelType === "discord";
  const isTeams = channelType === "teams";
  const isWatch = channelType === "watch";
  const stepIndex = STEPS.indexOf(step);
  const isFirst = stepIndex === 0;
  const isLast = stepIndex === STEPS.length - 1;

  const canProceed = () => {
    switch (step) {
      case "type": return name.trim().length > 0;
      // Both credentials are optional here, but if given they must be vault
      // references: see `plaintextSecretFields`.
      case "credentials":
        // A webhook is authenticated by its signature alone, so its secret is
        // required (the backend refuses to save one without it).
        if (isWatch) return watchProblems(watch).length === 0;
        if (isWebhook) return signingSecret.trim().length > 0 && isEmptyOrReference(signingSecret);
        // The backend re-checks every rule; this only spares a round trip.
        if (isEmail) return emailConfigProblems(emailConfig).length === 0 && emailControlProblems(emailControl, emailRelayHost(emailConfig)).length === 0;
        if (isDiscord) return discordConfigProblems(discordConfig).length === 0;
        if (isTeams) return teamsConfigProblems(teamsConfig).length === 0;
        return channelId.trim().length > 0 && isEmptyOrReference(botToken) && isEmptyOrReference(signingSecret);
      case "target": return targetAgentId.trim().length > 0;
    }
  };

  const handleNext = () => { if (!isLast) setStep(STEPS[stepIndex + 1]!); };
  const handleBack = () => { if (!isFirst) setStep(STEPS[stepIndex - 1]!); };

  const handleCreate = async () => {
    const config: ChannelIntegrationConfiguration = {
      name: name.trim(),
      channelType,
      platformConfig: isWatch
        ? {}
        : isEmail
        ? withEmailFixedKeys(emailConfig)
        : isDiscord
        ? { ...discordConfig }
        : isTeams
        ? { ...teamsConfig }
        : isWebhook
        ? { signingSecret: signingSecret.trim(), signatureScheme }
        : {
            channelId: channelId.trim(),
            ...(teamId ? { teamId } : {}),
            botToken: botToken.trim(),
            signingSecret: signingSecret.trim(),
          },
      // A new email integration holds a stranger's mail for review instead of
      // dropping it (email channel v3 §15 Q4); it can be switched back to drop.
      ...(isEmail ? { emailControl: { ...emailControl, onRefused: { notAllowlisted: "review" as const } } } : {}),
      ...(isWatch ? { watch } : {}),
      targets: [createDefaultTarget(targetAgentId.trim(), isEmail)],
      defaultTargetName: "default",
    };

    setTeamIdNeeded(false);
    try {
      const result = await createMutation.mutateAsync(config);
      const location = result?.location ?? "";
      toastChannelWarnings(result?.warnings ?? [], t);
      const match = location.match(/channels\/([^?]+)/);
      const newId = match?.[1] ?? "";
      onCreated?.(newId);
      onOpenChange(false);
      reset();
    } catch (err) {
      if (isSlackWorkspaceNeeded(err)) {
        // Asked for at its field; everything entered stays.
        setTeamIdNeeded(true);
        setStep("credentials");
        return;
      }
      toast.error(channelErrorMessage(err, t));
    }
  };

  /** Close and clear — but not mid-create, or the request's result lands on a reset form. */
  const dismiss = () => {
    if (createMutation.isPending) return;
    reset();
    onOpenChange(false);
  };

  if (!open) return null;

  return (
    // The shared dialog: focus trap, Escape (a child that handled it marks it with
    // preventDefault and is left alone) and focus return.
    <AccessibleDialog
      open
      onClose={dismiss}
      title={t("channels.createTitle", "Create Channel Integration")}
      testId="create-channel-dialog"
      maxWidth="max-w-lg"
    >
      <div className="p-5">
        <StepDots total={STEPS.length} current={stepIndex} />

        <div className="space-y-4 min-h-[200px]">
          {/* Step 1: Type & Name */}
          {step === "type" && (
            <>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-channel-name">
                  {t("channels.name", "Name")}
                </label>
                <Input
                  id="create-channel-name"
                  data-testid="create-channel-name"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder={t("channels.namePlaceholder", "e.g. Engineering AI Hub")}
                  autoFocus
                />
              </div>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-channel-type">{t("channels.channelType", "Channel Type")}</label>
                <select
                  id="create-channel-type"
                  data-testid="create-channel-type"
                  className="flex h-9 w-full rounded-lg border border-border bg-background px-3 py-1 text-sm text-foreground transition-colors focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary"
                  value={channelType}
                  onChange={(e) => setChannelType(e.target.value)}
                >
                  {CHANNEL_TYPES.map((ct) => (
                    <option key={ct} value={ct}>{ct.charAt(0).toUpperCase() + ct.slice(1)}</option>
                  ))}
                </select>
              </div>
            </>
          )}

          {/* Step 2: Credentials */}
          {step === "credentials" && isWebhook && (
            <>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-webhook-signing-field">{t("channels.signingSecret", "Signing Secret")}</label>
                <SecretKeyPicker id="create-webhook-signing-field" referenceOnly usage="signing" testId="create-webhook-signing-secret" value={signingSecret} onChange={setSigningSecret} placeholder="${vault:webhook-signing-secret}" />
                <p className="text-xs text-muted-foreground">{isolateReferences(t("webhook.signingSecretHint", "Required. The shared HMAC secret, stored in the secrets vault and referenced as ${vault:…}."))}</p>
              </div>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-webhook-scheme">{t("webhook.signatureScheme", "Signature scheme")}</label>
                <select
                  id="create-webhook-scheme"
                  data-testid="create-webhook-scheme"
                  className="flex h-9 w-full rounded-lg border border-border bg-background px-3 py-1 text-sm text-foreground"
                  value={signatureScheme}
                  onChange={(e) => setSignatureScheme(e.target.value)}
                >
                  {WEBHOOK_SIGNATURE_SCHEMES.map((s) => (<option key={s} value={s}>{s}</option>))}
                </select>
                <SchemeHint scheme={signatureScheme} className="text-xs text-muted-foreground" testId="create-webhook-scheme-hint" />
              </div>
            </>
          )}
          {step === "credentials" && isEmail && (
            <EmailPlatformFields
              platformConfig={emailConfig}
              onChange={setEmailConfig}
              emailControl={emailControl}
              onEmailControlChange={setEmailControl}
            />
          )}
          {step === "credentials" && isDiscord && (
            <DiscordPlatformFields platformConfig={discordConfig} onChange={setDiscordConfig} />
          )}
          {step === "credentials" && isWatch && (
            <>
              <p className="text-xs text-muted-foreground">
                {t("sourceWatch.createHint", "Add the feeds to read. Schedule, filter and delivery settings can be changed after creation.")}
              </p>
              <WatchSourcesFields watch={watch} onChange={setWatch} />
              {watchProblems(watch).length > 0 && (
                <ul className="list-disc ps-5 text-xs text-destructive" data-testid="watch-problems">
                  {watchProblems(watch).map((problem, i) => <li key={i}>{watchProblemText(t, problem)}</li>)}
                </ul>
              )}
            </>
          )}
          {step === "credentials" && isTeams && (
            <TeamsPlatformFields platformConfig={teamsConfig} onChange={setTeamsConfig} />
          )}
          {step === "credentials" && !isWebhook && !isEmail && !isDiscord && !isTeams && !isWatch && (
            <>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-channel-id">
                  {t("channels.channelId", "Slack Channel ID")}
                </label>
                <Input id="create-channel-id" data-testid="create-channel-id" value={channelId} onChange={(e) => setChannelId(e.target.value)} placeholder="C0123ABCDEF" autoFocus />
                <p className="text-xs text-muted-foreground">{t("channels.channelIdHint", "Right-click a Slack channel → View channel details → copy the Channel ID")}</p>
              </div>
              <SlackWorkspaceField testId="create-channel-workspace-id" value={teamId} onChange={setTeamId} needed={teamIdNeeded} />
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground">{t("channels.botToken", "Bot Token")}</label>
                <SecretKeyPicker referenceOnly usage="channel" testId="create-channel-bot-token" value={botToken} onChange={setBotToken} placeholder="${vault:slack-bot-token}" />
                <p className="text-xs text-muted-foreground">{t("channels.botTokenHint", "Bot User OAuth Token. Use a vault reference for security.")}</p>
              </div>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground">{t("channels.signingSecret", "Signing Secret")}</label>
                <SecretKeyPicker referenceOnly usage="signing" testId="create-channel-signing-secret" value={signingSecret} onChange={setSigningSecret} placeholder="${vault:slack-signing-secret}" />
                <p className="text-xs text-muted-foreground">{t("channels.signingSecretHint", "From your Slack App's Basic Information page.")}</p>
              </div>
            </>
          )}

          {/* Step 3: Default Target */}
          {step === "target" && (
            <>
              <div className="rounded-lg border border-warn-200 bg-warn-50 p-3 dark:border-warn-800 dark:bg-warn-950/30">
                <div className="flex items-start gap-2">
                  <AlertCircle className="h-4 w-4 text-warn-600 dark:text-warn-400 mt-0.5 shrink-0" />
                  <p className="text-xs text-warn-700 dark:text-warn-300">
                    {isEmail
                      ? t("emailChannel.defaultTargetHint", "The default target handles every mail whose plus-tag (invoices+urgent@…) or subject matches no other target's trigger. You can add more targets after creation.")
                      : isWatch
                      ? t("sourceWatch.defaultTargetHint", "The default target handles every delivery that no other target's event type matches. You can add more targets after creation.")
                      : isWebhook
                      ? t("webhook.defaultTargetHint", "The default target handles every event that no other target's event type matches. You can add more targets after creation.")
                      : t("channels.defaultTargetHint", "The default target handles all messages that don't match a trigger keyword. You can add more targets after creation.")}
                  </p>
                </div>
              </div>
              <div className="space-y-1.5">
                <label className="text-sm font-medium text-foreground" htmlFor="create-target-agent">
                  {t("channels.defaultAgentId", "Default Agent ID")}
                </label>
                <Input id="create-target-agent" data-testid="create-target-agent" value={targetAgentId} onChange={(e) => setTargetAgentId(e.target.value)} placeholder={t("channels.agentIdPlaceholder", "Agent ID to handle messages")} autoFocus />
              </div>
            </>
          )}
        </div>

        {/* Footer */}
        <div className="flex justify-between mt-6">
          <Button variant="outline" onClick={handleBack} disabled={isFirst} className={isFirst ? "invisible" : ""}>
            <ChevronLeft className="h-4 w-4 me-1 rtl:rotate-180" /> {t("common.back", "Back")}
          </Button>
          {isLast ? (
            <Button onClick={handleCreate} disabled={!canProceed() || createMutation.isPending} data-testid="create-channel-submit">
              {createMutation.isPending ? t("common.saving", "Creating...") : t("channels.create", "Create Channel")}
            </Button>
          ) : (
            <Button onClick={handleNext} disabled={!canProceed()} data-testid="create-channel-next">
              {t("common.next", "Next")} <ChevronRight className="h-4 w-4 ms-1 rtl:rotate-180" />
            </Button>
          )}
        </div>
      </div>
    </AccessibleDialog>
  );
}