import { useState, useCallback, useMemo, useEffect } from "react";
import { useTranslation } from "react-i18next";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import {
  Sparkles,
  AlertTriangle,
  Loader2,
  PauseCircle,
  RefreshCw,
} from "lucide-react";
import { Button } from "@eddi/ui";
import { EmptyState } from "@/components/shared/empty-state";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { OperatorActivation } from "@/components/operator/operator-activation";
import { OperatorChat } from "@/components/operator/operator-chat";
import { OperatorUntrusted } from "@/components/operator/operator-untrusted";
import { OperatorHistory } from "@/components/operator/operator-history";
import { OperatorStatusPanel } from "@/components/operator/operator-status";
import {
  useOperatorConfig,
  useOperatorStatus,
  useActivateOperator,
  useReactivateOperator,
  useDeactivateOperator,
  useResetOperator,
  useUnregisterOperator,
  useOperatorCanary,
  useVerifyOperatorGate,
  useOperatorTrust,
  useOperatorUpgradeAssessment,
  runPostActivationProbes,
  operatorKeys,
  useOperatorAgentPresence,
  keptAgentAfterFailure,
  type ActivationStage,
  type KeptOperatorAgent,
} from "@/hooks/use-operator";
import { RegisteredOperatorHealth, UnregisteredOperators } from "@/components/operator/unregistered-operators";
import { useOperatorChat } from "@/hooks/use-operator-chat";
import { useApprovalStatus } from "@eddi/app-kit/hooks/use-hitl";
import { shownPauseOf } from "@eddi/app-kit/lib/hitl-pause-binding";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { fetchOpenApiSpec, operatorAgentName, type OperatorConfig } from "@/lib/api/operator";
import { buildOperationIdIndex, reconstructEndpoint } from "@/lib/operator/reconstruct-endpoint";
import { findBlockedCalls } from "@/lib/operator/blocked-calls";
import { RequestPreview } from "@/components/operator/request-preview";
import { OperatorUpgradeNotice } from "@/components/operator/operator-upgrade";
import {
  buildUpgradeRequest,
  instructionsState,
  seedConfig,
  type InstructionsChoice,
} from "@/lib/operator/operator-instructions";
import { defaultOperatorPromptBody } from "@/lib/operator/system-prompt";
import type { PendingToolCallView } from "@eddi/app-kit/lib/api/hitl";

export function OperatorPage() {
  const { t } = useTranslation();
  const {
    data: config,
    isLoading,
    isError,
    error: configError,
    refetch,
  } = useOperatorConfig();

  const [showActivation, setShowActivation] = useState(false);
  const [stage, setStage] = useState<ActivationStage>("idle");
  const [activationError, setActivationError] = useState<string | null>(null);
  /**
   * Set when the operator deployed but could not actually read the platform.
   * Kept separate from `activationError`: the operator exists and is usable to
   * reconfigure, so this is a warning on the operator screen, not a failure
   * that sends the admin back to the form.
   */
  const [canaryWarning, setCanaryWarning] = useState<string | null>(null);
  /**
   * Where the background read canary is, exposed as `data-read-canary` on the
   * page so the operator E2E can wait for its outcome before asserting that no
   * warning appeared. The canary reports a pass silently, so without it the
   * absence of a warning cannot be told apart from a canary still running.
   */
  const [readCanaryStatus, setReadCanaryStatus] = useState<"idle" | "running" | "pass" | "fail">("idle");
  /**
   * Set when a reconfigure could not retire the operator it replaced, so the old
   * agent is probably still deployed. Its own state rather than `activationError`:
   * that one renders inside the activation form, which is already closed by the
   * time this is known.
   */
  const [supersededWarning, setSupersededWarning] = useState<string | null>(null);
  /** Delete is irreversible, so it is confirmed wherever it is offered. */
  const [confirmPausedReset, setConfirmPausedReset] = useState(false);
  /** Chat or History. Local, not a route: switching tabs is not a navigation
   *  anyone wants in their back-button history mid-investigation. */
  const [tab, setTab] = useState<"chat" | "history">("chat");
  /**
   * A failed one-click upgrade. Its own state for the same reason as
   * `supersededWarning`: `activationError` renders inside the activation form,
   * and an upgrade never opens it.
   */
  const [upgradeError, setUpgradeError] = useState<string | null>(null);
  /**
   * The agent an activation kept because its model key was not granted to it.
   * Handed to the next attempt, which reuses it instead of creating a second
   * one. Page state: after a reload the agent is still found by the
   * unregistered-operators listing (it carries the operator marker).
   */
  const [keptAgent, setKeptAgent] = useState<KeptOperatorAgent | null>(null);

  const activate = useActivateOperator();
  const reactivate = useReactivateOperator();
  const deactivate = useDeactivateOperator();
  const reset = useResetOperator();
  const unregister = useUnregisterOperator();
  const canary = useOperatorCanary();

  const queryClient = useQueryClient();
  const status = useOperatorStatus(config);
  const gate = useVerifyOperatorGate(config);
  // The saved id is not taken on trust: chat, history and the conversation
  // restore stay off until the agent it names carries the operator marker and a
  // verified approval gate (see operator-trust.ts). Shares the gate query above.
  // Checked for a paused operator too: the paused view can redeploy, replace or
  // delete the agent, and none of that may happen to one that is not verified.
  const trust = useOperatorTrust(config, true, { includePaused: true });
  const trusted = trust.state === "trusted";
  // Set up before the marker existed: not chatted with, but it may be replaced —
  // which hands its grants to the new agent and retires it, like any upgrade.
  const replaceable = trusted || trust.preMarker === true;
  const chat = useOperatorChat(config);
  const upgrade = useOperatorUpgradeAssessment(config);
  const presence = useOperatorAgentPresence(config);

  // Structured RULE/TOOL_CALL pause detail — the streamed `done` snapshot only
  // carries the generic bookmark fields, not per-call tool names/arguments.
  // Keyed by the pause's identity (decidedPausedAt): a turn may pause several
  // times, and on the conversation id alone the second pause rendered the first
  // pause's cached calls — see useApprovalStatus.
  const approvalStatus = useApprovalStatus(
    chat.conversationId ?? undefined,
    chat.isPaused,
    chat.decidedPausedAt,
    // The stream announces the pause BEFORE the paused memory is stored, and
    // approval-status reads the store: the first read can say "not paused".
    // `data` is withheld until the response describes this pause, and the hook
    // re-polls until it does — see useApprovalStatus.
    { verifyPause: true },
  );

  /**
   * Bring the tab's conversation back on mount.
   *
   * The store is shared with the docked drawer, which hydrates too — `hydrate`
   * is idempotent and no-ops while one is in flight or a transcript is already
   * on screen, so both mounting at once loads it once. Firing on every render
   * where the identity changes is harmless for the same reason.
   */
  const isActiveOperator = Boolean(config?.enabled && config?.agentId);
  const hydrate = chat.hydrate;
  useEffect(() => {
    if (!isActiveOperator || !trusted) return;
    void hydrate();
  }, [isActiveOperator, trusted, hydrate]);

  /**
   * True only while an explicit History pick is loading.
   *
   * Deliberately NOT `chat.isHydrating`, which is also true during the silent
   * mount restore — feeding that to the list disabled every row for a load that
   * had nothing to do with a pick, with no spinner to explain it.
   */
  const [isPicking, setIsPicking] = useState(false);

  const handleSelectConversation = useCallback(
    (conversationId: string) => {
      // Switch first: the load is what the Chat tab renders, and leaving the
      // admin on the list while it happens hides the thing they just asked for.
      setTab("chat");
      setIsPicking(true);
      void chat.selectConversation(conversationId).finally(() => setIsPicking(false));
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [chat.selectConversation],
  );

  // Fetched once a pause needs it, cached for the tab: reconstructing "METHOD
  // /path" for display is the same lookup on every pause, and the spec does
  // not change between them.
  const specQuery = useQuery({
    queryKey: ["operator", "openapi-spec-for-reconstruction"],
    queryFn: fetchOpenApiSpec,
    enabled: chat.isPaused,
    staleTime: Infinity,
  });
  const operationIdIndex = useMemo(
    () => (specQuery.data ? buildOperationIdIndex(specQuery.data) : {}),
    [specQuery.data],
  );
  /**
   * The writes this surface refuses outright rather than merely flagging — a
   * write aimed at the operator's OWN agent document, and an LLM-config write
   * that would set its own approval gate. See `blocked-calls.ts`, which resolves
   * both guards so all three approval surfaces refuse identically. Every other
   * write here is reviewable; these are the two that remove the reviewing.
   */
  const blockedCalls = useMemo(() => {
    const details = chat.isPaused ? approvalStatus.data?.pauseDetails : undefined;
    // Narrowed on the discriminator rather than a `"calls" in` probe: a RULE
    // pause has no per-call requests to target anything with.
    const pending = details?.type === "TOOL_CALL" ? details.calls : undefined;
    return findBlockedCalls(pending, config?.agentId, chat.conversationId, t);
  }, [chat.isPaused, approvalStatus.data, config?.agentId, chat.conversationId, t]);
  /**
   * Resolve the pause. Nothing else.
   *
   * This used to `removeQueries(["approval-status", conversationId])` afterwards
   * — the pre-per-pause-key remedy for the second pause rendering the first
   * pause's cached calls. Once `useApprovalStatus` became keyed by pause
   * identity that removal turned actively harmful: by the time
   * `resolveApproval` returns, the store already points at the NEXT pause and
   * its query is in flight — and `removeQueries` matches by key PREFIX, so it
   * `destroy()`ed that live query out from under its still-mounted observer.
   * The observer then rendered `isLoading` forever with no data: an
   * "Awaiting Human" card stuck on "Loading approval details…" for the second
   * pause, observed live. The per-pause key already guarantees the fresh
   * fetch; there is nothing left for a removal to do.
   */
  // The decision is bound to the pause this card shows (`pauseId`), so a pause
  // resolved in another window — or a turn that paused again on a new batch —
  // is refused by the backend instead of receiving a verdict nobody gave it.
  const { resolveApproval } = chat;
  const approvalData = approvalStatus.data;
  const handleDecide = useCallback<typeof resolveApproval>(
    (verdict, note, toolDecisions) =>
      resolveApproval(verdict, note, toolDecisions, approvalData ? shownPauseOf(approvalData) : undefined),
    [resolveApproval, approvalData],
  );

  const renderCallExtra = useCallback(
    (call: PendingToolCallView) => {
      // The backend's own resolved-request preview is ground truth — prefer it
      // over guessing an endpoint client-side from the tool name's operationId.
      // The client-side reconstruction remains only for a call the backend could
      // not preview (a non-http tool source, or a pre-fix persisted pause).
      if (call.requestPreview) {
        return (
          <RequestPreview preview={call.requestPreview} pinned={call.requestPinned} callId={call.callId} />
        );
      }
      const endpoint = reconstructEndpoint(call.toolName, operationIdIndex);
      if (!endpoint) return null;
      return (
        <p className="mb-1.5 font-mono text-[11px] text-muted-foreground" data-testid={`tool-endpoint-${call.callId}`}>
          {t("operator.approval.reconstructedEndpoint", "{{method}} {{path}} (reconstructed)", {
            method: endpoint.method,
            path: endpoint.path,
          })}
        </p>
      );
    },
    [operationIdIndex, t],
  );

  const handleActivate = useCallback(
    (
      next: OperatorConfig,
      apiKey: string,
      baseUrl?: string,
      /** Where a failure is reported — the form's error slot unless the caller says otherwise. */
      onFailure?: (message: string) => void,
    ) => {
      setActivationError(null);
      activate.mutate(
        {
          agentName: operatorAgentName(),
          config: next,
          apiKey,
          baseUrl,
          onStage: setStage,
          reuseAgent: keptAgent,
          // An agent the trust checks did not pass is left exactly as it is: it
          // may not be an operator at all, and the replacement must not become
          // the way to delete it. The outcome's supersededWarning says so.
          retirePredecessor: replaceable,
        },
        {
          onSuccess: (outcome) => {
            setKeptAgent(null);
            setStage("idle");
            setShowActivation(false);
            // A replacement whose predecessor could not be retired leaves TWO
            // deployed operators. It gets a PERSISTENT banner, not a toast: the
            // admin has to still be able to read it when they start wondering why
            // the operator behaves oddly, and `activationError` is no use here
            // because it renders inside the form this handler just closed.
            setSupersededWarning(outcome.supersededWarning);
            if (outcome.supersededWarning) toast.error(outcome.supersededWarning);
            // The predecessor agent was hard-deleted; its conversation id is dead.
            chat.reset();
            // Activation now ends at the deterministic checks — the operator is
            // live and usable RIGHT NOW. The LLM probes (read canary + live
            // write probe) verify in the background and report as they land.
            setCanaryWarning(null);
            setReadCanaryStatus("running");
            toast.success(
              outcome.config.scope === "read_write" && outcome.policyVerified
                ? t("operator.toast.activatedGateVerified",
                    "Platform Operator activated — approval gate verified. Connection checks are running in the background.")
                : t("operator.toast.activatedChecking",
                    "Platform Operator activated. Connection checks are running in the background."),
            );
            void runPostActivationProbes(outcome, {
              onReadResult: (result) => {
                setReadCanaryStatus(result.ok ? "pass" : "fail");
                if (result.ok) {
                  setCanaryWarning(null);
                } else {
                  setCanaryWarning(
                    result.error ?? t("operator.canary.genericFailure", "The connection check did not succeed."),
                  );
                  toast.warning(
                    t("operator.toast.activatedButUnreachable", "Operator deployed, but it could not read your platform"),
                  );
                }
              },
              onWriteResult: (report) => {
                if (report.result.outcome === "pass") {
                  toast.success(
                    t("operator.toast.writeProbeVerified", "Write access verified — a real gated write paused for approval."),
                  );
                  return;
                }
                if (report.tornDown || report.result.outcome === "fail") {
                  // Proven breach (or a breach whose teardown failed): this is
                  // a failure state, not a warning — surface it where a failed
                  // activation would land and re-read what the server now has.
                  // The toast carries the report's OWN disposition: a failed
                  // teardown says "still deployed — remove it manually", and a
                  // fixed "was removed" here would falsely reassure the admin
                  // (this toast can be the only visible result after
                  // navigation, since the activation form is already closed).
                  const message =
                    report.message ??
                    t("operator.toast.writeProbeFailed", "The approval gate did not hold — the operator was removed.");
                  setActivationError(message);
                  toast.error(message);
                  void queryClient.invalidateQueries({ queryKey: operatorKeys.all });
                  return;
                }
                // Inconclusive with the gate already verified deterministically:
                // the model declining an unexplained write is its hardening
                // working, and a warning toast on every activation trains admins
                // to dismiss operator warnings. Log it for the curious; say
                // nothing on screen.
                if (report.quiet) {
                  console.info("[operator] write probe inconclusive:", report.message);
                  return;
                }
                // Inconclusive AND no deterministic verdict to fall back on —
                // the probe was the only signal there was, so it stays a warning.
                toast.warning(
                  report.message ??
                    t("operator.toast.writeProbeInconclusive", "The live write probe was inconclusive."),
                );
              },
            });
          },
          onError: (err) => {
            setStage("idle");
            // A refused grant keeps the agent for the retry; a failure before
            // the reuse decision leaves the previous one untouched; anything
            // else removed what it had, so there is nothing left to reuse.
            setKeptAgent(keptAgentAfterFailure(err, keptAgent));
            const message = getErrorMessage(err);
            if (onFailure) onFailure(message);
            else setActivationError(message);
          },
        },
      );
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [activate, chat.reset, t, keptAgent, replaceable],
  );

  /**
   * The one-click upgrade: the same activation a Reconfigure runs, with every
   * setting carried over and only the Manager-derived parts rebuilt. When the
   * stored config cannot reproduce the settings (a plaintext key, an unrecorded
   * model-server address), the form opens instead — prefilled, as Reconfigure is.
   */
  const handleUpgrade = useCallback(
    (choice: InstructionsChoice) => {
      if (!config) return;
      const request = buildUpgradeRequest(config, choice);
      if (!request) {
        setShowActivation(true);
        return;
      }
      setUpgradeError(null);
      handleActivate(request.config, request.apiKey, request.baseUrl, (message) => {
        setUpgradeError(message);
        toast.error(message);
      });
    },
    [config, handleActivate],
  );

  const handleReactivate = useCallback(() => {
    if (!config) return;
    reactivate.mutate(config, {
      onSuccess: () => toast.success(t("operator.toast.activated", "Platform Operator activated")),
      onError: (err) => toast.error(getErrorMessage(err)),
    });
  }, [config, reactivate, t]);

  const handleRecheck = useCallback(() => {
    if (!config) return;
    canary.mutate(config, {
      onSuccess: (result) => {
        if (result.ok) {
          setCanaryWarning(null);
          toast.success(t("operator.canary.passed", "The operator can reach your platform."));
        } else {
          setCanaryWarning(result.error ?? t("operator.canary.genericFailure", "The connection check did not succeed."));
        }
      },
      onError: (err) => setCanaryWarning(getErrorMessage(err)),
    });
  }, [config, canary, t]);

  const handleDeactivate = useCallback(() => {
    if (!config) return;
    deactivate.mutate(config, {
      onSuccess: () => {
        chat.reset();
        setCanaryWarning(null);
        toast.success(t("operator.toast.deactivated", "Platform Operator deactivated"));
      },
      onError: (err) => toast.error(getErrorMessage(err)),
    });
    // `chat` is recreated each render; only `chat.reset` is stable and used.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [config, deactivate, chat.reset, t]);

  const handleReset = useCallback(() => {
    if (!config) return;
    const cleared = () => {
      chat.reset();
      setCanaryWarning(null);
      setShowActivation(false);
    };
    if (!trusted) {
      // Not verified as an operator this Manager set up: drop the registration
      // and leave the agent alone. Deleting it here would destroy whatever
      // agent an editor pointed `platform.operator` at, on their say-so.
      unregister.mutate(undefined, {
        onSuccess: () => {
          cleared();
          toast.success(t("operator.toast.unregistered", "Platform Operator unregistered"));
        },
        onError: (err) => toast.error(getErrorMessage(err)),
      });
      return;
    }
    reset.mutate(config, {
      onSuccess: () => {
        cleared();
        toast.success(t("operator.toast.reset", "Platform Operator deleted"));
      },
      onError: (err) => toast.error(getErrorMessage(err)),
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [config, trusted, reset, unregister, chat.reset, t]);

  if (isLoading) {
    return (
      <div
        className="flex items-center justify-center py-24 text-muted-foreground"
        role="status"
        aria-label={t("common.loading", "Loading...")}
      >
        <Loader2 className="h-6 w-6 animate-spin" />
      </div>
    );
  }

  // A failed config read is not the same as "never activated" — an operator may
  // be running while the variable store is briefly unreachable, and offering
  // activation here would invite provisioning a duplicate.
  if (isError) {
    return (
      <div className="mx-auto max-w-lg space-y-4 py-16 text-center">
        <AlertTriangle className="mx-auto h-10 w-10 text-destructive" />
        <p className="font-medium">{t("operator.configError", "Couldn't load the operator configuration")}</p>
        <p className="text-sm text-muted-foreground">{getErrorMessage(configError)}</p>
        <Button onClick={() => refetch()} data-testid="operator-config-retry">
          {t("common.retry", "Retry")}
        </Button>
      </div>
    );
  }

  const isActive = Boolean(config?.enabled && config?.agentId);
  // Configured but switched off: the agent and its resources still exist, so
  // this is a pause to undo, not a setup to redo.
  const isPaused = Boolean(config?.agentId && config.version != null && !config.enabled);

  if (showActivation) {
    return (
      <div className="py-8">
        <OperatorActivation
          initial={seedConfig(config)}
          stage={stage}
          error={activationError}
          onActivate={handleActivate}
          onCancel={() => {
            setShowActivation(false);
            setActivationError(null);
          }}
        />
      </div>
    );
  }

  /** The registered operator exists and is switched on — adopting another would orphan it. */
  const registeredHealthy = Boolean(config?.agentId && config.enabled && presence.data !== "absent");

  if (isPaused) {
    return (
      <div className="mx-auto max-w-lg space-y-4 py-16 text-center">
        {config && <RegisteredOperatorHealth config={config} status={status.data} />}
        <PauseCircle className="mx-auto h-10 w-10 text-muted-foreground/60" />
        <p className="text-lg font-medium">{t("operator.paused.title", "The Platform Operator is paused")}</p>
        <p className="text-sm text-muted-foreground">{t("operator.paused.description", "It is still configured — turning it back on redeploys the same agent. Nothing has been deleted.")}</p>
        {/* A paused agent that fails the checks is not redeployed from here —
            that would put an unverified agent live on an editor's say-so — and
            Delete becomes Unregister, which drops the config and leaves it be. */}
        {trust.state === "untrusted" && (
          <OperatorUntrusted trust={trust} agentId={config!.agentId!} onRecheck={trust.recheck} compact />
        )}
        <div className="flex justify-center gap-2 pt-2">
          {trust.state !== "untrusted" && (
            <Button
              onClick={handleReactivate}
              disabled={reactivate.isPending || !trusted}
              data-testid="operator-reactivate"
            >
              {reactivate.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}
              {t("operator.paused.action", "Turn back on")}
            </Button>
          )}
          {/* The one-click upgrade is only assessed for a live operator, so the
              panel above, which asks for an upgrade, gets its action here: the
              same form, which keeps the settings and replaces the agent. */}
          {trust.preMarker ? (
            <Button onClick={() => setShowActivation(true)} data-testid="operator-paused-upgrade">
              {t("operator.upgrade.hintAction", "Upgrade")}
            </Button>
          ) : (
            <Button variant="outline" onClick={() => setShowActivation(true)}>
              {t("operator.status.reconfigure", "Reconfigure")}
            </Button>
          )}
          <Button
            variant="ghost"
            onClick={() => setConfirmPausedReset(true)}
            disabled={reset.isPending || unregister.isPending}
            data-testid={trusted ? "operator-reset" : "operator-unregister"}
          >
            {trusted
              ? t("operator.status.reset", "Delete operator")
              : t("operator.status.unregister", "Unregister operator")}
          </Button>
        </div>

        <AlertDialog
          open={confirmPausedReset}
          onOpenChange={setConfirmPausedReset}
          title={
            trusted
              ? t("operator.status.resetConfirmTitle", "Delete the Platform Operator?")
              : t("operator.status.unregisterConfirmTitle", "Unregister the Platform Operator?")
          }
          description={
            trusted
              ? t("operator.status.resetConfirmBody", "The operator agent and all the resources created for it are permanently deleted, along with its saved configuration. This cannot be undone.")
              : t("operator.status.unregisterConfirmBody", "Only the saved operator configuration is removed. The registered agent could not be verified as one this Manager set up, so it is not deployed, undeployed or deleted — review it on the Agents screen.")
          }
          confirmLabel={
            trusted
              ? t("operator.status.reset", "Delete operator")
              : t("operator.status.unregister", "Unregister operator")
          }
          cancelLabel={t("common.cancel", "Cancel")}
          variant="destructive"
          onConfirm={() => {
            setConfirmPausedReset(false);
            handleReset();
          }}
        />
        <div className="text-start">
          <UnregisteredOperators config={config} registeredHealthy={registeredHealthy} />
        </div>
      </div>
    );
  }

  if (!isActive) {
    return (
      <div className="space-y-4 py-8">
        {config?.agentId && <RegisteredOperatorHealth config={config} status={status.data} />}
        <UnregisteredOperators config={config} registeredHealthy={registeredHealthy} />
        <EmptyState
          icon={Sparkles}
          title={t("operator.empty.title", "The Platform Operator is off")}
          description={t("operator.empty.description", "Turn it on to chat with an agent that can inspect your agents, workflows, conversations, deployments and logs — and, with your approval of each change, operate them for you.")}
          actionLabel={t("operator.empty.action", "Activate the Platform Operator")}
          onAction={() => setShowActivation(true)}
        />
      </div>
    );
  }

  // Height-locked to the viewport only from lg up, where chat and status sit side
  // by side and the chat scrolls internally. Below lg they stack: locking the
  // height there made them share one viewport, and the chat (min-h-0) was
  // squeezed to nothing, its composer overlapping the status card. So the
  // stacked page grows and <main> scrolls, and the chat panel gets its own
  // height (see operator-tabpanel-chat).
  return (
    <div className="flex flex-col gap-4 py-4 lg:h-full lg:min-h-0" data-testid="operator-page" data-read-canary={readCanaryStatus}>
      <header className="flex items-center gap-3">
        <Sparkles className="h-6 w-6 text-primary" />
        <div>
          <h1 className="text-xl font-semibold">{t("operator.title", "Platform Operator")}</h1>
          <p className="text-sm text-muted-foreground">{t("operator.subtitle", "Ask about this {{productName}} deployment — it looks things up for you.")}</p>
        </div>
      </header>

      {/* Not while an upgrade runs: it undeploys and deletes the very agent the
          cached config still names, and the banner would report that as a fault
          ("not deployed", "no longer exists") with a button to redeploy it. */}
      {!activate.isPending && <RegisteredOperatorHealth config={config!} status={status.data} />}
      <UnregisteredOperators config={config} registeredHealthy={registeredHealthy} />

      {/* No upgrade of an unverified agent: the upgrade is a replacement that
          would carry its stored instructions over and retire it. Reconfigure in
          the status panel is the way forward, and it leaves the agent in place.
          The exception is an operator from before the marker (`preMarker`). */}
      {replaceable && config && upgrade?.needed && (
        <OperatorUpgradeNotice
          config={config}
          assessment={upgrade}
          instructions={instructionsState(config)}
          onUpgrade={handleUpgrade}
          onOpenForm={() => setShowActivation(true)}
          busy={activate.isPending}
          stageLabel={activate.isPending ? t(`operator.stage.${stage}`) : undefined}
          error={upgradeError}
          storedPromptBody={config.promptBody}
          defaultPromptBody={defaultOperatorPromptBody(config.scope)}
        />
      )}

      {/* Two live operators is a correctness problem, not a warning: the panel and
          the chat below address the NEW agent, and anything done to the old one
          has no effect. Destructive tone, and it stays until the page is left. */}
      {supersededWarning && (
        <div
          className="flex flex-wrap items-start gap-3 rounded-md border border-destructive/40 bg-destructive/10 p-3 text-sm text-destructive"
          role="alert"
          data-testid="operator-superseded-warning"
        >
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
          <span className="flex-1">
            <strong className="font-medium">
              {t("operator.superseded.title", "The previous operator agent is still deployed.")}
            </strong>{" "}
            {supersededWarning}
          </span>
          <Button
            size="sm"
            variant="outline"
            onClick={() => setSupersededWarning(null)}
            data-testid="operator-superseded-dismiss"
          >
            {t("common.dismiss", "Dismiss")}
          </Button>
        </div>
      )}

      {/* Deployed is not the same as working. When the probe read failed, say so
          here rather than letting a green status badge imply everything is fine. */}
      {canaryWarning && (
        <div
          className="flex flex-wrap items-start gap-3 rounded-md border border-warn-500/40 bg-warn-500/10 p-3 text-sm text-warn-700 dark:text-warn-400"
          role="alert"
          data-testid="operator-canary-warning"
        >
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
          <span className="flex-1">
            <strong className="font-medium">{t("operator.canary.title", "The operator deployed, but could not read your platform.")}</strong>{" "}
            {canaryWarning}
          </span>
          <Button
            size="sm"
            variant="outline"
            onClick={handleRecheck}
            disabled={canary.isPending}
            data-testid="operator-canary-recheck"
          >
            {canary.isPending ? (
              <Loader2 className="me-2 h-3 w-3 animate-spin" />
            ) : (
              <RefreshCw className="me-2 h-3 w-3" />
            )}
            {t("operator.canary.recheck", "Check again")}
          </Button>
        </div>
      )}

      {/* A real ARIA tablist: roving tabIndex, arrow-key selection, and each tab
          bound to its panel — the pattern `config-editor-layout.tsx` already
          establishes. Declaring role="tab" without them looks correct to a
          checker and leaves keyboard and screen-reader users with two buttons
          that announce as tabs and behave as neither. */}
      {trusted && (
      <div
        role="tablist"
        aria-label={t("operator.tabs.label", "Operator views")}
        className="flex items-center gap-1 border-b border-border"
        onKeyDown={(e) => {
          if (e.key !== "ArrowLeft" && e.key !== "ArrowRight") return;
          e.preventDefault();
          const next = tab === "chat" ? "history" : "chat";
          setTab(next);
          // Focus follows selection, as the APG pattern specifies for
          // automatically-activated tabs.
          requestAnimationFrame(() => document.getElementById(`operator-tab-${next}`)?.focus());
        }}
      >
        {(["chat", "history"] as const).map((value) => (
          <button
            key={value}
            id={`operator-tab-${value}`}
            type="button"
            role="tab"
            aria-selected={tab === value}
            aria-controls={`operator-tabpanel-${value}`}
            tabIndex={tab === value ? 0 : -1}
            onClick={() => setTab(value)}
            className={
              tab === value
                ? "-mb-px border-b-2 border-primary px-3 py-2 text-sm font-medium text-foreground"
                : "-mb-px border-b-2 border-transparent px-3 py-2 text-sm font-medium text-muted-foreground hover:text-foreground"
            }
            data-testid={`operator-tab-${value}`}
          >
            {value === "chat"
              ? t("operator.tabs.chat", "Chat")
              : t("operator.tabs.history", "History")}
          </button>
        ))}
      </div>
      )}

      {/* The status panel stays put across both tabs — deployment state and the
          gate verdict are exactly the context someone reviewing past
          conversations wants, and moving it would make the tabs feel like two
          different screens. Only the left cell swaps. */}
      <div className="grid gap-4 lg:min-h-0 lg:flex-1 lg:grid-cols-[1fr_20rem]">
        {/* Rendered only while showing. `hidden` is display:none, which does NOT
            unmount — the list and one full-transcript read per row fired on
            every operator page load for a tab nobody had opened (measured: 17
            requests). Unlike the chat below there is nothing here worth keeping
            alive: react-query caches the data, so coming back is free. */}
        {!trusted && (
          <OperatorUntrusted trust={trust} agentId={config!.agentId!} onRecheck={trust.recheck} />
        )}
        {trusted && tab === "history" && (
          <div
            id="operator-tabpanel-history"
            role="tabpanel"
            aria-labelledby="operator-tab-history"
            tabIndex={0}
            className="max-h-[70dvh] min-h-0 min-w-0 overflow-y-auto lg:max-h-none"
          >
            <OperatorHistory
              agentId={config!.agentId!}
              activeConversationId={chat.conversationId}
              onSelect={handleSelectConversation}
              isLoading={isPicking}
            />
          </div>
        )}

        {/* Kept MOUNTED while History is showing, not unmounted and rebuilt.
            OperatorChat owns scroll position and composer draft state, and a
            streaming turn keeps running while the admin looks through history —
            a remount would drop the draft and jump the transcript to the top. */}
        {/* min-w-0 belongs on the GRID ITEM, which is now this wrapper rather
            than OperatorChat itself. Without it the track grows to the widest
            unbreakable line inside (an approval card's one-line JSON args) and
            pushes the page into horizontal scroll — the child's own min-w-0 is a
            floor, not a ceiling, so it no longer constrains the track. */}
        {trusted && (
        <div
          id="operator-tabpanel-chat"
          role="tabpanel"
          aria-labelledby="operator-tab-chat"
          className={tab === "chat" ? "flex h-[70dvh] min-h-[24rem] min-w-0 flex-col lg:h-auto lg:min-h-0" : "hidden"}
        >
        <OperatorChat
          messages={chat.messages}
          events={chat.events}
          liveToolCalls={chat.liveToolCalls}
          liveToolsSettled={chat.liveToolsSettled}
          tracesByMessageId={chat.tracesByMessageId}
          isStreaming={chat.isStreaming}
          error={chat.error}
          onSend={(input, attachments) => chat.send(input, undefined, attachments)}
          onStop={chat.stop}
          onReset={chat.reset}
          conversationId={chat.conversationId}
          onEnsureConversation={chat.ensureConversation}
          isPaused={chat.isPaused}
          // approval-status first: the chat hook derives its own pauseReason from
          // getSimpleConversationLog, which does not carry one — so on the 409 and
          // re-pause paths it is always null. This endpoint is the one that has it,
          // along with the timeout fields the countdown needs.
          pauseReason={approvalStatus.data?.pauseReason ?? chat.pauseReason}
          pausedAt={approvalStatus.data?.pausedAt}
          timeoutPolicy={approvalStatus.data?.timeoutPolicy}
          approvalTimeout={approvalStatus.data?.approvalTimeout}
          pauseDetails={chat.isPaused ? approvalStatus.data?.pauseDetails : undefined}
          pauseDetailsPending={chat.isPaused && approvalStatus.detailsPending}
          pauseDetailsError={chat.isPaused && approvalStatus.detailsError}
          onRetryPauseDetails={() => void approvalStatus.retry()}
          pauseKey={chat.decidedPausedAt}
          isResolvingPause={chat.isResolvingPause}
          resolveError={chat.resolveError}
          onDecide={handleDecide}
          blockedCalls={blockedCalls}
          renderCallExtra={renderCallExtra}
          draft={chat.draft}
          onDraftChange={chat.setDraft}
          isVisible={tab === "chat"}
          isRestoring={isPicking}
          isReadOnly={chat.isReadOnly}
        />
        </div>
        )}
        <OperatorStatusPanel
          config={config!}
          status={status.data}
          statusLoading={status.isLoading}
          gate={gate.data}
          gateLoading={gate.isLoading}
          onReconfigure={() => setShowActivation(true)}
          onDeactivate={handleDeactivate}
          onReset={handleReset}
          onRecheck={handleRecheck}
          recheckPending={canary.isPending}
          busy={deactivate.isPending || reset.isPending || unregister.isPending}
          verified={trusted}
          preMarker={trust.preMarker === true}
        />
      </div>
    </div>
  );
}
