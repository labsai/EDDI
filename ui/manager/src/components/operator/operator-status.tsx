import { useState } from "react";
import { useTranslation } from "react-i18next";
import {
  Power,
  Lock,
  Cpu,
  AlertTriangle,
  CheckCircle2,
  Loader2,
  RefreshCw,
  Trash2,
  PlugZap,
  ShieldCheck,
  ShieldAlert,
  ShieldQuestion,
} from "lucide-react";
import { Button } from "@eddi/ui";
import { Badge } from "@eddi/ui";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import type { OperatorConfig, GateVerificationResult } from "@/lib/api/operator";
import { UnusualEndpointNote } from "@/components/operator/operator-settings-list";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import type { DeploymentStatus } from "@eddi/app-kit/lib/api/agents";

interface OperatorStatusPanelProps {
  config: OperatorConfig;
  status: DeploymentStatus | null | undefined;
  statusLoading: boolean;
  /** Result of re-reading the approval gate off the live agent document. */
  gate: GateVerificationResult | null | undefined;
  gateLoading: boolean;
  onReconfigure: () => void;
  onDeactivate: () => void;
  onReset: () => void;
  /** Re-run the probe read that proves the operator can reach the platform. */
  onRecheck: () => void;
  recheckPending?: boolean;
  busy?: boolean;
  /**
   * Whether the registered agent passed the trust checks (`useOperatorTrust`).
   * When it did not, this panel will not probe, undeploy or delete it:
   * the id in `platform.operator` may name an agent nobody provisioned as an
   * operator (see `operator-trust.ts`), and acting on it from here could destroy
   * somebody's agent. Reconfigure stays (it provisions a new agent and leaves this
   * one in place) and Delete becomes Unregister, which drops the config only.
   */
  verified: boolean;
  /** Not verified only because it was set up before the marker existed; an upgrade replaces it. */
  preMarker?: boolean;
}

export function OperatorStatusPanel({
  config,
  status,
  statusLoading,
  gate,
  gateLoading,
  onReconfigure,
  onDeactivate,
  onReset,
  onRecheck,
  recheckPending = false,
  busy = false,
  verified,
  preMarker = false,
}: OperatorStatusPanelProps) {
  const { t } = useTranslation();
  const [confirmDeactivate, setConfirmDeactivate] = useState(false);
  const [confirmReset, setConfirmReset] = useState(false);

  const state = status?.status;

  return (
    <Card className="h-fit" data-testid="operator-status-card">
      <CardHeader>
        <CardTitle className="text-base">{t("operator.status.title", "Operator")}</CardTitle>
      </CardHeader>
      <CardContent className="space-y-4">
        <div className="flex flex-wrap gap-2">
          <Badge variant="secondary" className="gap-1">
            <Cpu className="h-3 w-3" />
            {config.model}
          </Badge>
          {/* Derived from the CONFIGURED scope, never hardcoded: this panel is
              where an admin answers "what can this thing do right now?", and a
              green padlock on a write-capable operator is the one wrong answer
              that matters. Mirrors the same two-branch chip in the activation
              form so the two surfaces cannot disagree. */}
          {config.scope === "read_write" ? (
            <Badge variant="warning" className="gap-1" data-testid="operator-status-scope-chip">
              <ShieldAlert className="h-3 w-3" />
              {t("operator.readWriteChip", "Read & write")}
            </Badge>
          ) : (
            <Badge variant="success" className="gap-1" data-testid="operator-status-scope-chip">
              <Lock className="h-3 w-3" />
              {t("operator.readOnlyChip", "Read-only")}
            </Badge>
          )}
          <GateBadge gate={gate} loading={gateLoading} />
        </div>

        <div className="space-y-1 text-sm">
          <Row label={t("operator.status.provider", "Provider")} value={config.provider} />
          {/* Where everything the operator reads is sent, and with which key. Neither
              was on this panel, so an address somebody else chose went unnoticed. */}
          <Row
            label={t("operator.activation.llmEndpoint", "Model endpoint")}
            value={
              config.llmBaseUrl?.trim()
                ? showHiddenCharacters(config.llmBaseUrl.trim())
                : t("operator.settings.endpointDefault", "Provider's default")
            }
            testId="operator-status-llm-endpoint"
            mono={Boolean(config.llmBaseUrl?.trim())}
          />
          <UnusualEndpointNote config={config} testId="operator-status-endpoint-unusual" />
          <Row
            label={t("operator.settings.modelKey", "Model key")}
            value={
              config.credentialKey
                ? showHiddenCharacters(config.credentialKey)
                : t("operator.settings.noKey", "None stored")
            }
            testId="operator-status-model-key"
            mono={Boolean(config.credentialKey)}
          />
          <Row label={t("operator.status.environment", "Environment")} value={config.environment} />
          <Row
            label={t("operator.status.authMode", "Authenticates as")}
            value={t(`operator.authMode.${config.authMode}.label`)}
          />
          {config.version != null && (
            <Row label={t("operator.status.version", "Version")} value={String(config.version)} />
          )}
          {/* The agent id, on screen, because a reconfigure REPLACES the agent
              rather than versioning it in place. Two deployed operators once
              existed side by side with nothing here to say which one this panel
              and the chat address — so an engineer repaired the abandoned one and
              the symptom did not move. */}
          {config.agentId && (
            <Row
              label={t("operator.status.agentId", "Agent")}
              value={config.agentId}
              testId="operator-status-agent-id"
              mono
            />
          )}
          {/* The field the operator's tools actually call. Its wrong value (the
              browser's origin) was previously invisible everywhere. */}
          <Row
            label={t("operator.status.platformBaseUrl", "Calls platform at")}
            value={config.apiBaseUrl ?? t("operator.status.platformBaseUrlUnknown", "not recorded")}
            testId="operator-status-platform-base-url"
            mono
          />
        </div>

        <DeploymentBadge state={state} loading={statusLoading} />

        {state === "ERROR" && (
          <div
            className="flex items-start gap-2 rounded-md border border-destructive/40 bg-destructive/10 p-3 text-sm text-destructive"
            data-testid="operator-deployment-error"
          >
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
            <span>{t("operator.status.errorHelp", "The operator agent failed to deploy. Reconfigure it to try again, or check the platform logs for the underlying error.")}</span>
          </div>
        )}

        {/* Nothing depends on this today — read_only never offers a write tool
            regardless — but it is checked and shown on every load so the fact is
            never assumed the one time it starts to matter (read_write scope). */}
        {gate && !gate.verified && (
          <div
            className="flex items-start gap-2 rounded-md border border-destructive/40 bg-destructive/10 p-3 text-sm text-destructive"
            data-testid="operator-gate-unverified"
          >
            <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0" />
            <span>
              {t("operator.status.gateUnverifiedHelp", "The approval gate could not be verified on this agent's document.")}
              {gate.reason ? ` (${gate.reason})` : ""}
            </span>
          </div>
        )}

        <div className="space-y-2 pt-2">
          {!verified && (
            <p
              className="flex items-start gap-2 text-xs text-muted-foreground"
              data-testid="operator-unverified-actions"
            >
              <ShieldAlert className="mt-0.5 h-3.5 w-3.5 shrink-0 text-destructive" aria-hidden="true" />
              <span>
                {preMarker
                  ? t(
                      "operator.status.preMarkerActions",
                      "This operator was set up by a server version before 6.6. Upgrade or Reconfigure replaces it with a new one and removes it.",
                    )
                  : t(
                      "operator.status.unverifiedActions",
                      "This agent could not be verified as an operator the Manager set up, so this screen will not probe, undeploy or delete it. Reconfigure provisions a new operator and leaves this agent in place.",
                    )}
              </span>
            </p>
          )}
          {/* The connection check starts a conversation with the agent — the one
              thing the trust checks exist to withhold from an unverified one. */}
          {verified && (
            <Button
              variant="outline"
              className="w-full gap-2"
              onClick={onRecheck}
              disabled={busy || recheckPending}
              data-testid="operator-connection-check"
            >
              {recheckPending ? (
                <Loader2 className="h-4 w-4 animate-spin" />
              ) : (
                <PlugZap className="h-4 w-4" />
              )}
              {t("operator.status.connectionCheck", "Check connection")}
            </Button>
          )}
          <Button
            variant="outline"
            className="w-full gap-2"
            onClick={onReconfigure}
            disabled={busy}
          >
            <RefreshCw className="h-4 w-4" />
            {t("operator.status.reconfigure", "Reconfigure")}
          </Button>
          {verified && (
            <Button
              variant="destructive"
              className="w-full gap-2"
              onClick={() => setConfirmDeactivate(true)}
              disabled={busy}
              data-testid="operator-kill-switch"
            >
              <Power className="h-4 w-4" />
              {t("operator.status.deactivate", "Deactivate")}
            </Button>
          )}
          <Button
            variant="ghost"
            className="w-full gap-2 text-muted-foreground"
            onClick={() => setConfirmReset(true)}
            disabled={busy}
            data-testid={verified ? "operator-reset" : "operator-unregister"}
          >
            <Trash2 className="h-4 w-4" />
            {verified
              ? t("operator.status.reset", "Delete operator")
              : t("operator.status.unregister", "Unregister operator")}
          </Button>
        </div>
      </CardContent>

      <AlertDialog
        open={confirmDeactivate}
        onOpenChange={setConfirmDeactivate}
        title={t("operator.status.deactivateConfirmTitle", "Deactivate the Platform Operator?")}
        description={t("operator.status.deactivateConfirmBody", "The operator is undeployed and stops responding. Its configuration is kept, so you can turn it back on later.")}
        confirmLabel={t("operator.status.deactivate", "Deactivate")}
        cancelLabel={t("common.cancel", "Cancel")}
        variant="destructive"
        onConfirm={() => {
          setConfirmDeactivate(false);
          onDeactivate();
        }}
      />
      <AlertDialog
        open={confirmReset}
        onOpenChange={setConfirmReset}
        title={
          verified
            ? t("operator.status.resetConfirmTitle", "Delete the Platform Operator?")
            : t("operator.status.unregisterConfirmTitle", "Unregister the Platform Operator?")
        }
        description={
          verified
            ? t("operator.status.resetConfirmBody", "The operator agent and all the resources created for it are permanently deleted, along with its saved configuration. This cannot be undone.")
            : t("operator.status.unregisterConfirmBody", "Only the saved operator configuration is removed. The registered agent could not be verified as one this Manager set up, so it is not deployed, undeployed or deleted — review it on the Agents screen.")
        }
        confirmLabel={
          verified
            ? t("operator.status.reset", "Delete operator")
            : t("operator.status.unregister", "Unregister operator")
        }
        cancelLabel={t("common.cancel", "Cancel")}
        variant="destructive"
        onConfirm={() => {
          setConfirmReset(false);
          onReset();
        }}
      />
    </Card>
  );
}

/**
 * Shows whether the tool-approval gate is currently verified on the live agent
 * document. Independent of the deployment-status badge above: a `READY`
 * deployment says nothing about whether `hitlConfig` survived version skew or
 * was flipped off deployment-wide — this badge is the one thing that does.
 */
function GateBadge({
  gate,
  loading,
}: {
  gate: GateVerificationResult | null | undefined;
  loading: boolean;
}) {
  const { t } = useTranslation();
  if (loading && !gate) {
    return (
      <Badge variant="secondary" className="gap-1" data-testid="operator-gate-checking">
        <Loader2 className="h-3 w-3 animate-spin" />
        {t("operator.status.gateChecking", "Verifying gate…")}
      </Badge>
    );
  }
  if (!gate) {
    return (
      <Badge variant="outline" className="gap-1" data-testid="operator-gate-unknown">
        <ShieldQuestion className="h-3 w-3" />
        {t("operator.status.gateUnknown", "Gate not checked")}
      </Badge>
    );
  }
  if (gate.verified) {
    return (
      <Badge variant="success" className="gap-1" data-testid="operator-gate-verified">
        <ShieldCheck className="h-3 w-3" />
        {t("operator.status.gateVerified", "Gate verified")}
      </Badge>
    );
  }
  return (
    <Badge variant="destructive" className="gap-1" data-testid="operator-gate-badge-unverified">
      <ShieldAlert className="h-3 w-3" />
      {t("operator.status.gateNotVerified", "Gate not verified")}
    </Badge>
  );
}

function Row({
  label,
  value,
  testId,
  mono = false,
}: {
  label: string;
  value: string;
  testId?: string;
  mono?: boolean;
}) {
  return (
    <div className="flex justify-between gap-3">
      <span className="text-muted-foreground">{label}</span>
      <span
        className={mono ? "break-all text-end font-mono text-xs font-medium" : "font-medium"}
        data-testid={testId}
      >
        {value}
      </span>
    </div>
  );
}

function DeploymentBadge({
  state,
  loading,
}: {
  state: DeploymentStatus["status"] | undefined;
  loading: boolean;
}) {
  const { t } = useTranslation();
  if (loading && !state) {
    return (
      <Badge variant="secondary" className="gap-1">
        <Loader2 className="h-3 w-3 animate-spin" />
        {t("operator.status.checking", "Checking…")}
      </Badge>
    );
  }
  switch (state) {
    case "READY":
      return (
        <Badge variant="success" className="gap-1" data-testid="operator-status-ready">
          <CheckCircle2 className="h-3 w-3" />
          {t("operator.status.ready", "Deployed")}
        </Badge>
      );
    case "IN_PROGRESS":
      return (
        <Badge variant="warning" className="gap-1">
          <Loader2 className="h-3 w-3 animate-spin" />
          {t("operator.status.inProgress", "Deploying…")}
        </Badge>
      );
    case "ERROR":
      return (
        <Badge variant="destructive" className="gap-1">
          <AlertTriangle className="h-3 w-3" />
          {t("operator.status.error", "Deployment error")}
        </Badge>
      );
    default:
      return (
        <Badge variant="outline" className="gap-1">
          {t("operator.status.notFound", "Not deployed")}
        </Badge>
      );
  }
}
