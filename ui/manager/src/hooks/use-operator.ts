import { useCallback, useEffect, useMemo } from "react";
import { getWorkspaceInfo } from "@/lib/api/workspaces";
import { setResourceVisibility } from "@/lib/api/sharing";
import { useQuery, useMutation, useQueryClient } from "@tanstack/react-query";
import {
  readOperatorConfig,
  assertProvisioned,
  runOperatorCanary,
  reactivateOperator,
  type CanaryResult,
  writeOperatorConfig,
  readOperatorStatus,
  deactivateOperator,
  resetOperator,
  clearOperatorConfig,
  retireOperatorAgent,
  provisionOperator,
  resolveAgentVersion,
  fetchOpenApiSpec,
  findMissingEndpoints,
  findUnusableEndpoints,
  apiAuthForMode,
  unusableEndpointsFromResult,
  unusableEndpointsMessage,
  verifyGateInstalled,
  reportOperatorGateStatus,
  fetchPlatformSelfUrl,
  resolveOperatorApiBaseUrl,
  isNotFound,
  type PlatformSelfUrl,
  type GateVerificationResult,
  type OperatorConfig,
  type FetchedSpec,
} from "@/lib/api/operator";
import { getAgentCurrentVersion } from "@eddi/app-kit/lib/api/agents";
import { getDescriptor } from "@eddi/app-kit/lib/api/descriptors";
import { hasOperatorMarker } from "@/lib/api/operator-marker";
import { ApiClientError, getErrorMessage } from "@eddi/app-kit/lib/api-client";
import {
  adoptOperatorAgent,
  findUnregisteredOperators,
  isPreMarkerOperator,
  removeOperatorAgent,
  reviewOperatorAdoption,
  type DiscoveredOperator,
  type OperatorAdoptionReview,
} from "@/lib/api/operator-discovery";
import {
  runDeployWithGrants,
  isGrantFailure,
  type DeployWithGrantsOutcome,
} from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { endpointsForScope } from "@/lib/operator/tool-scopes";
import { carryOverVaultGrants } from "@/lib/operator/carry-grants";
import { assessOperatorTrust, type OperatorTrust } from "@/lib/operator/operator-trust";
import {
  OPERATOR_REVISION,
  assessOperatorUpgrade,
  logOutdatedOnce,
  type OperatorUpgradeAssessment,
} from "@/lib/operator/operator-revision";
import {
  enforceGateDryRun,
  runBackgroundWriteProbe,
  type WriteProbeReport,
} from "@/lib/operator/write-canary";

/* ─── Query Keys ─── */

export const operatorKeys = {
  all: ["operator"] as const,
  config: ["operator", "config"] as const,
  status: (agentId: string, version: number) =>
    ["operator", "status", agentId, version] as const,
  gate: (agentId: string) => ["operator", "gate", agentId] as const,
  marker: (agentId: string) => ["operator", "marker", agentId] as const,
  selfUrl: ["operator", "self-url"] as const,
  unregistered: (registeredAgentId: string | null) => ["operator", "unregistered", registeredAgentId] as const,
  presence: (agentId: string) => ["operator", "presence", agentId] as const,
};

/* ─── Config ─── */

/**
 * The operator config blob. `null` means "never activated".
 *
 * `enabled` exists for callers that mount somewhere this read is not
 * guaranteed to be permitted. The config lives in the global variable store,
 * which is `@RolesAllowed({"eddi-admin", "eddi-editor"})` on the backend — so
 * for any other role (`eddi-approver`, most notably) this 403s rather than
 * 404s, and `readOperatorConfig` rethrows anything that is not a 404. A caller
 * mounted on every page would turn that into a failed request on every
 * navigation for every non-admin. Defaults to `true`: the operator screen and
 * the dashboard card are admin surfaces already, and an admin who genuinely
 * cannot read it needs the error, not silence.
 */
export function useOperatorConfig(enabled = true) {
  return useQuery({
    queryKey: operatorKeys.config,
    queryFn: readOperatorConfig,
    staleTime: 30_000,
    enabled,
  });
}

/**
 * Deployment status of the operator agent.
 *
 * Only polls while the operator is enabled and fully provisioned — an agent id
 * without a version cannot be queried, since the endpoint requires one.
 */
export function useOperatorStatus(config: OperatorConfig | null | undefined) {
  const agentId = config?.agentId ?? "";
  const version = config?.version ?? 0;
  const ready = Boolean(config?.enabled && agentId && version > 0);
  return useQuery({
    queryKey: operatorKeys.status(agentId, version),
    queryFn: () => readOperatorStatus(config!),
    enabled: ready,
    refetchInterval: (query) =>
      query.state.data?.status === "IN_PROGRESS" ? 2_000 : 15_000,
  });
}

/**
 * The address EDDI reports it can reach itself at.
 *
 * Read so the activation form can PREFILL the platform base URL rather than
 * leaving an admin to guess it — and so the form can say whether the deployment
 * chose the address (`eddi.self.base-url`) or it was derived from the HTTP port.
 *
 * `null` is a meaningful answer: the backend predates the endpoint. The form
 * treats that as "you may have to fill this in yourself" instead of an error.
 * `staleTime: Infinity` because this is deployment configuration — it cannot
 * change without a restart, which ends this session anyway.
 */
export function usePlatformSelfUrl(enabled = true) {
  return useQuery<PlatformSelfUrl | null>({
    queryKey: operatorKeys.selfUrl,
    queryFn: fetchPlatformSelfUrl,
    enabled,
    staleTime: Infinity,
    // A failure here is an answer the form has to show (a 403, a 500), not a
    // blip worth ~7 s of backoff with the field stuck on "…".
    retry: false,
  });
}

/* ─── Activation ─── */

/** Progress stages surfaced while activation runs. */
export type ActivationStage =
  | "idle"
  | "validating"
  | "provisioning"
  | "resolving-version"
  | "deploying"
  | "saving"
  | "verifying-gate"
  | "done";

/**
 * What activation returns: the saved config plus the DETERMINISTIC check
 * outcomes. The LLM probes (read canary, live write probe) no longer block
 * activation — run them afterwards via {@link runPostActivationProbes}, which
 * needs the `spec` carried here.
 */
export interface ActivationOutcome {
  config: OperatorConfig;
  gate: GateVerificationResult;
  /**
   * Whether gate-dry-run deterministically verified the stored policy gates
   * the probe's target write. `null` for read_only (nothing to verify);
   * `false` means the backend predates gate-dry-run — NOT that the gate is
   * broken (a proven-broken policy throws and rolls back instead).
   */
  policyVerified: boolean | null;
  /** The spec activation provisioned against, for the background probes. */
  spec: FetchedSpec;
  /**
   * Set when the operator this activation replaced could not be retired, so it
   * is probably STILL DEPLOYED alongside the new one.
   *
   * This used to be a bare `catch {}`. The consequence was not cosmetic: a
   * reconfigure that changed only the model left two `READY` operators on the
   * instance, the UI silently addressed the new one, and an engineer debugging a
   * broken operator repaired the agent that was no longer in use — the fix
   * changed nothing and the real cause stayed hidden. A failure here has to
   * reach the screen.
   */
  supersededWarning: string | null;
}

export interface ActivateParams {
  agentName: string;
  config: OperatorConfig;
  apiKey: string;
  baseUrl?: string;
  onStage?: (stage: ActivationStage) => void;
  /**
   * The agent a previous attempt kept because its vault grant was refused
   * (`OperatorGrantPendingError.kept`). Reused when it still exists and was
   * provisioned from the same settings, so a retry never creates a second one.
   */
  reuseAgent?: KeptOperatorAgent | null;
  /**
   * Whether the agent this activation replaces may be retired — undeployed and
   * permanently deleted — once the replacement has passed every check. `true`
   * unless the caller says otherwise. The operator page passes `false` when the
   * registered agent did not pass the trust checks (`useOperatorTrust`) and is not
   * an operator from before the marker either:
   * the id in `platform.operator` may then name an agent
   * nobody provisioned as an operator, and the Manager then leaves it exactly as
   * it found it and says so in `supersededWarning` rather than destroying it.
   */
  retirePredecessor?: boolean;
}

/** An operator agent a failed activation kept on purpose, for the retry to reuse. */
export interface KeptOperatorAgent {
  agentId: string;
  version: number;
  /** What it was provisioned from — a retry with different settings must not reuse it. */
  fingerprint: string;
}

/**
 * Activation stopped because the operator's vault key is not granted to the
 * agent it created — the admin cancelled the grant, or is not allowed to make
 * it. The agent is KEPT (not deployed, not registered), named here, and shown on
 * the operator screen; activating again reuses it.
 */
export class OperatorGrantPendingError extends Error {
  constructor(
    readonly kept: KeptOperatorAgent,
    /** The backend's refusal, when the deploy got as far as being refused. */
    readonly reason: string | null,
  ) {
    super(
      `The operator agent (${kept.agentId}) was created but not deployed, because its model key is not granted to it.` +
        (reason ? ` ${reason}` : "") +
        " Activate again to grant the key and reuse this agent, or remove it from the list below.",
    );
    this.name = "OperatorGrantPendingError";
  }
}

/**
 * Activation failed before it touched any agent — the endpoint check, the
 * address resolution, or anything else ahead of the reuse decision. Carries the
 * original message (and the original error as `cause`), so it reads the same.
 *
 * It exists so the page can tell this apart from a failure AFTER the reuse
 * decision: there, a kept agent was either reused (and is cleaned up by the
 * failure path that follows) or removed. Here, a kept agent is still exactly
 * where it was, and forgetting it would make the next attempt create a second
 * one — the leak the kept agent exists to prevent.
 */
export class OperatorActivationNotStartedError extends Error {
  constructor(cause: unknown) {
    super(cause instanceof Error ? cause.message : String(cause), { cause });
    this.name = "OperatorActivationNotStartedError";
  }
}

/**
 * Which kept agent the page should remember after a failed activation.
 *
 * A refused grant names the agent it kept; a failure before the reuse decision
 * leaves the previous one untouched; any other failure removed what it had, so
 * there is nothing left to reuse.
 */
export function keptAgentAfterFailure(err: unknown, previous: KeptOperatorAgent | null): KeptOperatorAgent | null {
  if (err instanceof OperatorGrantPendingError) return err.kept;
  if (err instanceof OperatorActivationNotStartedError) return previous;
  return null;
}

/**
 * Everything that went into provisioning, as one string — the operator's own
 * agent name, the prompt, the model, the key, the addresses and the scope. Two
 * activations with the same fingerprint would build the same agent.
 */
function provisioningFingerprint(params: ActivateParams, config: OperatorConfig): string {
  // Hashed, because the inputs include the API key — which may be a pasted
  // plaintext key, and must not sit in page state as long as the kept agent does.
  return fnv1a(
    JSON.stringify([
      params.agentName,
      params.apiKey,
      params.baseUrl ?? "",
      config.provider,
      config.model,
      config.scope,
      config.authMode,
      config.promptBody,
      config.apiBaseUrl ?? "",
      config.environment,
    ]),
  );
}

/** 32-bit FNV-1a, hex — an equality check, not a security boundary. */
function fnv1a(text: string): string {
  let hash = 0x811c9dc5;
  for (let i = 0; i < text.length; i++) {
    hash ^= text.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return hash.toString(16).padStart(8, "0");
}

/**
 * Provision the operator from scratch and persist the config.
 *
 * `setup-api` always builds a new agent, so a re-provision retires the one it
 * replaced instead of leaving it deployed. Merely re-enabling a disabled
 * operator should go through `useReactivateOperator`, which redeploys the
 * existing agent rather than rebuilding it.
 *
 * Ordering matters: the config is written only once the agent is confirmed
 * deployed and its version resolved, so a half-provisioned operator is never
 * recorded as enabled.
 */
export function useActivateOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (params: ActivateParams) => {
      const { agentName, config, apiKey, baseUrl, onStage, retirePredecessor = true } = params;

      // Everything up to the reuse decision touches no agent. A failure here is
      // wrapped so the page keeps any agent a previous attempt kept — see
      // OperatorActivationNotStartedError.
      let spec: Awaited<ReturnType<typeof fetchOpenApiSpec>>;
      let effectiveConfig: OperatorConfig;
      let previous: Awaited<ReturnType<typeof readOperatorConfig>> | null;
      let fingerprint: string;
      try {
        // Fail before creating anything if the deployment's spec doesn't actually
        // expose the endpoints we intend to bind — otherwise the operator would
        // come up "READY" with silently missing tools.
        onStage?.("validating");
        spec = await fetchOpenApiSpec();
        const missing = findMissingEndpoints(spec, endpointsForScope(config.scope));
        if (missing.length > 0) {
          throw new Error(
            `This deployment does not expose ${missing.length} endpoint(s) the operator needs: ${missing.join(", ")}`,
          );
        }
        // Present in the spec is not the same as usable: an endpoint whose request
        // body is of a type the tool generator cannot send (the text/plain
        // updateResourceUri once was) yields a tool that can only fail after the
        // admin has approved it. Refused here, by name, like a missing endpoint —
        // before any agent exists, so a kept one from an earlier attempt survives.
        const unusable = findUnusableEndpoints(
          spec,
          endpointsForScope(config.scope),
          apiAuthForMode(config.authMode),
        );
        if (unusable.length > 0) {
          throw new Error(unusableEndpointsMessage(unusable));
        }

        // The address the generated tools will target. Resolved HERE, before
        // anything is created, because it is the single field that decides whether
        // the operator can function at all — and because the resolved value is then
        // persisted on the config, so the operator screen can show it and a later
        // reconfigure reuses the admin's choice instead of re-deriving it.
        const apiBaseUrl = await resolveOperatorApiBaseUrl(config);
        // On demand: the prompt text is not part of the first load. Inside this
        // `try`, so a failed load counts as "not started" and touches no agent.
        const { defaultOperatorPromptBody } = await import("@/lib/operator/system-prompt");
        effectiveConfig = {
          ...config,
          apiBaseUrl,
          // Stamped on EVERY activation path — the form, Reconfigure, and the
          // one-click upgrade — so what is recorded is always what was actually
          // provisioned. These four fields are what a later upgrade reads.
          provisionedRevision: OPERATOR_REVISION,
          provisionedEndpoints: [...endpointsForScope(config.scope)],
          promptBodyIsDefault: config.promptBody === defaultOperatorPromptBody(config.scope),
          llmBaseUrl: baseUrl?.trim() || null,
        };

        // The stored config this activation replaces, captured BEFORE anything is
        // written, so a replacement that fails verification can hand the deployment
        // back to it. Best-effort: without it, a failed reconfigure still rolls the
        // new agent back, it just cannot re-point the config at the old one.
        previous = config.agentId ? await readOperatorConfig().catch(() => null) : null;

        // A retry after a refused grant reuses the agent the failed attempt
        // kept, instead of creating another one that is just as ungranted — but
        // only when nothing that went into provisioning it has changed since, and
        // only while it still exists. A kept agent built from different settings
        // is removed first, so a retry never leaves two behind.
        fingerprint = provisioningFingerprint(params, effectiveConfig);
      } catch (notStarted) {
        throw new OperatorActivationNotStartedError(notStarted);
      }
      const kept = params.reuseAgent ?? null;
      let agentId: string;
      let version: number;
      if (kept && kept.fingerprint === fingerprint && (await agentPresence(kept.agentId)) === "present") {
        agentId = kept.agentId;
        version = kept.version;
      } else {
        if (kept) await removeAgentQuietly({ ...effectiveConfig, agentId: kept.agentId, version: kept.version });
        onStage?.("provisioning");
        // Created WITHOUT deploying (see provisionOperator), so a restricted
        // model key can be granted to THIS agent before its first deploy.
        const result = await provisionOperator({ agentName, config: effectiveConfig, apiKey, baseUrl, spec });
        // The id can come back as "unknown"; nothing can be cleaned up without it.
        assertProvisioned(result);
        agentId = result.agentId;
        try {
          onStage?.("resolving-version");
          version = await resolveAgentVersion(result);
        } catch (versionError) {
          // `version` is unresolved — 1 is the version provisionOperator creates.
          await removeAgentQuietly({ ...effectiveConfig, agentId, version: 1 });
          throw versionError;
        }

        // The backend's own report of operations it skipped because their tool
        // could not send a required input. The spec pre-flight above normally
        // catches the same set first; this is the authority when the two disagree
        // (a body type the backend learns to refuse before the Manager does). An
        // older backend reports nothing, and the pre-flight stands alone. The agent
        // exists but is not deployed yet, so it is simply removed.
        const reportedUnusable = unusableEndpointsFromResult(result);
        if (reportedUnusable.length > 0) {
          let leftover = "";
          try {
            await removeSupersededAgent({ ...effectiveConfig, agentId, version });
          } catch {
            // The refusal below is still the headline, but it must say the new
            // agent is still there: an admin told only "unusable endpoints" has no
            // reason to look for a second operator.
            leftover = ` The new agent (${agentId}) could not be removed and still exists — remove it from the Agents screen.`;
          }
          throw new Error(unusableEndpointsMessage(reportedUnusable) + leftover);
        }
      }
      const keptAgent: KeptOperatorAgent = { agentId, version, fingerprint };

      // A replacement (upgrade, reconfigure) is the same operator under a new id:
      // it inherits the vault grants its predecessor held, before its first
      // deploy, so the grant dialog below does not interrupt every upgrade — and
      // never offers "allow every agent" as the way out. Only for a predecessor
      // that passed the trust checks: the id may name an agent nobody provisioned
      // as an operator, and copying that agent's grants would hand them out.
      if (config.agentId && config.agentId !== agentId && retirePredecessor) {
        onStage?.("deploying");
        await carryOverVaultGrants({
          fromAgentId: config.agentId,
          toAgentId: agentId,
          version,
          environment: effectiveConfig.environment,
        });
      }

      // Deploy through the grant flow: preflight, and — when the model key is
      // restricted — the grant dialog for THIS agent, then a waited deploy.
      onStage?.("deploying");
      let outcome: DeployWithGrantsOutcome;
      try {
        outcome = await runDeployWithGrants({
          agentId,
          version,
          environment: effectiveConfig.environment,
          agentName,
          // The operator's key is meant for the operator. Widening it to every
          // agent to get past this dialog is never the right fix here.
          offerAllowAll: false,
        });
      } catch (deployError) {
        await removeAgentQuietly({ ...effectiveConfig, agentId, version });
        throw deployError;
      }
      if (outcome.kind === "cancelled" || (outcome.kind === "failed" && isGrantFailure(outcome.failure))) {
        // Kept, not removed: the agent is fine, only its grant is missing, and
        // the next attempt reuses it (`reuseAgent`) rather than creating a
        // second one. It shows on the operator screen meanwhile, with a fix.
        throw new OperatorGrantPendingError(
          keptAgent,
          outcome.kind === "failed" ? outcome.message : (outcome.failure?.message ?? null),
        );
      }
      if (outcome.kind === "failed") {
        // Any other failure: nothing to keep — the leak this used to be.
        await removeAgentQuietly({ ...effectiveConfig, agentId, version });
        const status = outcome.result.status;
        throw new Error(
          outcome.message
            ? `The operator agent was created but failed to deploy: ${outcome.message} It has been removed.`
            : `The operator agent was created but failed to deploy (status: ${status}). It has been removed.`,
        );
      }
      // Everything from here to the config write is rolled back on failure, as
      // is everything above. A throw used to leave a live agent bound to the
      // whole admin-API surface and running as the caller's identity — while
      // the operator screen still said "off", because the config variable it
      // reads was never written. It was invisible, unmanaged, and a retry made a
      // second one.
      let next: OperatorConfig;
      try {
        onStage?.("saving");
        next = {
          ...effectiveConfig,
          enabled: true,
          agentId,
          version,
        };
        await writeOperatorConfig(next);
      } catch (provisioningError) {
        await removeAgentQuietly({ ...effectiveConfig, agentId, version });
        throw provisioningError;
      }

      // Read the gate back from the document we just created — never trust that
      // sending hitlConfig means it landed. This is what actually proves
      // isWriteScopeAvailable's "backend accepts hitlConfig" fact.
      //
      // For read_only this stays REPORTED, not enforced: a caught exception or a
      // negative result means an operator that can only read is also unverified,
      // which is useless rather than dangerous.
      //
      // For read_write it is ENFORCED, and that distinction is load-bearing.
      // `isWriteScopeAvailable` no longer demands a gate verified on a PREVIOUS
      // operator, on the stated grounds that activation proves the gate about the
      // agent it actually creates — so this read-back has to be a gate rather
      // than a status line, or that justification is false. Reporting it and
      // proceeding would leave exactly the hole the old two-step bootstrap
      // existed to close.
      //
      // The gate dry-run below is NOT a substitute for this check. It
      // classifies one endpoint (`PATCH /descriptorstore/descriptors/{id}`),
      // so it proves the patch pattern is gated and says nothing about
      // `http.post:*`, `http.put:*` or `http.delete:*`. A document whose gate
      // covers only some write methods passes the dry-run while leaving the
      // rest ungated; `gateLooksInstalled` is what inspects the whole pattern
      // set. The two are complementary: this one checks the pattern set is
      // complete, the dry-run checks the classifier actually gates the target.
      onStage?.("verifying-gate");
      let gate: GateVerificationResult;
      let policyVerified: boolean | null;
      try {
        gate = await verifyGateInstalled(agentId);
        await reportOperatorGateStatus(gate.verified);
        if (next.scope === "read_write" && !gate.verified) {
          await rollBackUnsafeOperator(
            next,
            `The approval gate could not be verified on the operator's own agent document${gate.reason ? ` (${gate.reason})` : ""}.`,
          );
        }

        // The deterministic half of write verification (backend gate-dry-run):
        // classifies the probe's target write against the STORED policy — pure
        // function of policy + call address, cannot flake, writes nothing. A
        // proven-ungated policy (or a failed verification) rolls back fail-closed
        // inside. This is the ONLY write check activation still waits on.
        //
        // The LLM probes — read canary and live write probe — deliberately do
        // NOT run here anymore. Each drives a real model conversation and was
        // the bulk of the activation wait (a minute of "connection check" after
        // the operator was already deployed and usable), and an inconclusive
        // outcome proved nothing anyway. They run in the background via
        // runPostActivationProbes once the admin is already in the chat; the
        // write probe still tears the operator down on a PROVEN gate breach.
        //
        // `next`, NOT `config`: the check has to run against the agent that was
        // just provisioned. `config` still carries the PREVIOUS agentId, which on
        // a reconfigure is still deployed at this point — retired only below, once
        // the replacement has passed every check that can roll it back.
        policyVerified = await enforceGateDryRun(next, spec);
      } catch (verificationError) {
        await handBackToPredecessor(verificationError, previous, config, agentId);
        throw verificationError;
      }

      // Make the operator reachable by everybody signed in. It is provisioned by
      // whoever activates it, so under workspace enforcement it lands in THAT
      // person's space and every other user got 403 opening the drawer — the
      // docs told administrators to publish it by hand with curl. "internal"
      // lets every signed-in user chat with it without disclosing its prompt
      // and tools, and without admitting anonymous callers. Best-effort: the
      // operator works for its activator either way, and an administrator can
      // still widen it from the share dialog.
      await shareOperatorWithEveryoneSignedIn(agentId);

      // Retire the agent this activation replaced, so repeated reconfiguration
      // doesn't accumulate deployed operators.
      //
      // Only NOW, after the gate read-back and the dry-run: either can roll the
      // replacement back, and retiring the predecessor before them left a
      // deployment with no operator at all whenever they did.
      //
      // Reported, not swallowed. `setup-api` always builds a NEW agent id, so a
      // reconfigure is a replacement, and a replacement whose retirement quietly
      // failed is the worst of both worlds: two deployed operators, both READY,
      // with nothing on screen saying which one the UI is talking to. That is not
      // a hypothetical — it happened on a reconfigure that changed only the model,
      // and the ensuing debugging session repaired the abandoned agent.
      let supersededWarning: string | null = null;
      if (config.agentId && config.agentId !== agentId && !retirePredecessor) {
        // The registered agent failed the trust checks, so it may not be an
        // operator at all — an editor can point `platform.operator` at any agent.
        // Retiring it here would permanently delete that agent and its resources
        // on the editor's say-so. Leave it, and say so: the admin decides on the
        // Agents screen, where the agent is shown for what it is.
        supersededWarning =
          `The new operator agent (${agentId}) is live. The agent registered before it (${config.agentId}) ` +
          "could not be verified as an operator this Manager set up, so it was left exactly as it was — " +
          "it may still be deployed and answering. Review it on the Agents screen, and note that this screen " +
          "now talks to the NEW agent.";
      } else if (config.agentId && config.agentId !== agentId && config.version == null) {
        // A config that recorded the agent but not its version (written before
        // version tracking) cannot be undeployed or deleted — both endpoints need
        // the version. removeSupersededAgent would return silently and leave two
        // operators running, which is exactly the state this exists to report.
        supersededWarning =
          `The new operator agent (${agentId}) is live, but the one it replaced (${config.agentId}) ` +
          "has no recorded version, so it could not be removed automatically. It may still be deployed and answering. " +
          "Delete it from the Agents screen — and note that this screen now talks to the NEW agent, " +
          "so changes made to the old one will have no effect.";
      } else if (config.agentId && config.agentId !== agentId) {
        try {
          await removeSupersededAgent(config);
        } catch (removalError) {
          // A 409's body is just the agent's current URI, which read as the reason
          // itself ("could not be removed (eddi://…?version=2)"). Say what it means.
          const detail =
            removalError instanceof ApiClientError && removalError.status === 409
              ? "it kept changing to a newer version while being removed — HTTP 409"
              : getErrorMessage(removalError);
          supersededWarning =
            `The new operator agent (${agentId}) is live, but the one it replaced (${config.agentId}) ` +
            `could not be removed (${detail}). It may still be deployed and answering. ` +
            "Delete it from the Agents screen — and note that this screen now talks to the NEW agent, " +
            "so changes made to the old one will have no effect.";
        }
      }

      onStage?.("done");
      return { config: next, gate, policyVerified, spec, supersededWarning };
    },
    onSuccess: (outcome) => {
      // Point every reader at the new agent NOW, before the refetch below. The
      // invalidation alone left the cache naming the predecessor until the
      // config read came back, and the predecessor's status and presence — just
      // undeployed and deleted by this very activation — were refetched in
      // parallel: whichever answered first decided what the page showed, and it
      // was often "switched on, but its agent is not deployed" (or "no longer
      // exists") about an operator that had been replaced on purpose, until a
      // reload. The written config IS what the server holds; the refetch only
      // confirms it.
      qc.setQueryData(operatorKeys.config, outcome.config);
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
    // A failed activation mutates server state as surely as a successful one:
    // the provisioning rollback above and `enforceGateDryRun`'s
    // `resetOperator` both DELETE agents and clear the config variable before
    // throwing. Without this the cache still holds the pre-activation config,
    // so cancelling out of the form lands on a page reporting an active
    // operator, with Check-connection / Deactivate / Delete all pointed at an
    // agent id that no longer exists — every one of them a 404. Invalidating on
    // both outcomes is the only version of this that matches what the server
    // actually did.
    onError: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/** Callbacks through which the background probes report — see runPostActivationProbes. */
export interface PostActivationProbeCallbacks {
  /** The read canary's outcome (one real read through a real conversation). */
  onReadResult: (result: CanaryResult) => void;
  /**
   * The live write probe's outcome (read_write only). `report.tornDown` means
   * the probe PROVED the gate broken and the operator was already removed —
   * the UI must re-read the config, not just show a warning.
   */
  onWriteResult?: (report: WriteProbeReport) => void;
}

/**
 * The LLM probes that used to block activation, now run AFTER it: one real
 * read (the canary) and — for read_write — one real gated write that must
 * pause. Fire-and-forget from the activation success handler; each result is
 * delivered through the callbacks as it arrives, in parallel.
 *
 * Deliberately NOT a mutation hook: nothing here belongs to a component's
 * lifecycle. The probes must keep running (and the write probe must keep its
 * power to tear down a provably-ungated operator) even if the admin navigates
 * away from the operator page mid-probe.
 */
export async function runPostActivationProbes(
  outcome: ActivationOutcome,
  callbacks: PostActivationProbeCallbacks,
): Promise<void> {
  const { config, spec, policyVerified } = outcome;
  await Promise.all([
    runOperatorCanary(config)
      .catch(
        (error: unknown): CanaryResult => ({
          ok: false,
          toolCalls: 0,
          error: error instanceof Error ? error.message : String(error),
        }),
      )
      .then((result) => callbacks.onReadResult(result)),
    config.scope === "read_write"
      ? runBackgroundWriteProbe(config, spec, policyVerified === true).then((report) => {
          if (report) callbacks.onWriteResult?.(report);
        })
      : Promise.resolve(),
  ]);
}

/**
 * Tear down an operator that is already DEPLOYED but failed a safety check, and
 * throw with the reason.
 *
 * Shares `enforceWriteCanaryGate`'s contract deliberately, because the situation
 * is identical: provisioning deploys before any check runs, so by the time a
 * check fails there are live write tools reachable right now. Reporting and
 * moving on would leave them reachable. `resetOperator` (undeploy, delete, clear
 * the config variable) rather than discarding the local object, because the
 * caller already persisted the config — anything less leaves it pointing at an
 * agent this just deleted.
 *
 * A failed rollback is called out explicitly rather than surfacing as a bare
 * transport error, for the same reason as there: "Failed to fetch" reads as a
 * retryable blip, and the admin would never learn a write-capable operator is
 * still live.
 */
async function rollBackUnsafeOperator(config: OperatorConfig, failure: string): Promise<never> {
  try {
    await resetOperator(config);
  } catch (rollbackError) {
    const detail = rollbackError instanceof Error ? rollbackError.message : String(rollbackError);
    throw new Error(
      `${failure} Rolling it back ALSO failed (${detail}). The operator is still deployed with ` +
        "write tools and an unverified gate — remove it manually from the operator screen now.",
      { cause: rollbackError },
    );
  }
  throw new Error(
    `${failure} The operator has been deactivated and removed rather than left deployed ` +
      "with write tools behind a gate that could not be verified.",
  );
}

/**
 * After a replacement failed verification, decide what happens to the operator
 * it was replacing — which, because retirement waits for verification, is
 * still deployed.
 *
 * The predecessor is NEVER retired on this path. Activation failed, so the one
 * operator known to work is the last thing to destroy; the worst outcome here
 * is two deployed operators and an error that names both, never zero.
 *
 * What happens to the config depends on whether the replacement still EXISTS,
 * asked of the agent store directly rather than inferred from the config
 * variable: `resetOperator` deletes the agent before it clears the variable, so
 * a failed clear leaves a config naming an agent that is already gone.
 *
 * - Replacement gone: write the predecessor's stored config back, so the screen
 *   and the deployment agree the old operator is the active one.
 * - Replacement still there (its rollback failed, or a check threw without
 *   rolling back): leave both, and say so.
 * - Cannot tell: change nothing, and say that.
 *
 * Never throws: the verification failure is what the admin needs to see, so
 * this only ever appends to its message.
 */
async function handBackToPredecessor(
  verificationError: unknown,
  previous: OperatorConfig | null,
  config: OperatorConfig,
  newAgentId: string,
): Promise<void> {
  if (!config.agentId || config.agentId === newAgentId) return;
  const append = (note: string) => {
    if (verificationError instanceof Error) verificationError.message = `${verificationError.message} ${note}`;
  };
  const replacement = await agentPresence(newAgentId);
  if (replacement === "unknown") {
    append(
      `Whether the new agent (${newAgentId}) was removed could not be confirmed. The operator it was replacing (${config.agentId}) was left deployed — check the Agents screen before reconfiguring.`,
    );
    return;
  }
  if (replacement === "present") {
    append(
      `The new agent (${newAgentId}) is still present, and the operator it was replacing (${config.agentId}) was left deployed as well — remove the one you do not want from the Agents screen.`,
    );
    return;
  }
  if (previous?.agentId !== config.agentId) {
    append(
      `The operator it was replacing (${config.agentId}) was left deployed, but its configuration could not be restored — reconfigure the operator to manage it again.`,
    );
    return;
  }
  try {
    await writeOperatorConfig(previous);
    append(`The operator it was replacing (${config.agentId}) was left in place and is still the active one.`);
  } catch {
    append(
      `The operator it was replacing (${config.agentId}) was left deployed, but restoring its configuration failed — reconfigure the operator to manage it again.`,
    );
  }
}

/**
 * Whether an agent still exists, via `/currentversion`: 200 is "present", 404
 * "absent", anything else "unknown". Not the version-less
 * `GET /agentstore/agents/{id}` — that answers 400 for an existing agent and an
 * unknown id alike, so every answer would have been "unknown".
 */
async function agentPresence(agentId: string): Promise<"present" | "absent" | "unknown"> {
  try {
    await getAgentCurrentVersion(agentId);
    return "present";
  } catch (error) {
    return isNotFound(error) ? "absent" : "unknown";
  }
}

/**
 * Remove a superseded operator agent without touching the config variable — by
 * this point the variable already points at the replacement.
 */
async function removeSupersededAgent(config: OperatorConfig): Promise<void> {
  if (!config.agentId || config.version == null) return;
  // At the version the agent lives at NOW, not the recorded one — an in-place
  // edit after activation moves it on, and the delete then 409s. Ends active
  // conversations too: the superseded operator's is almost always the admin's
  // own chat, on the very screen the Reconfigure button lives on.
  await retireOperatorAgent(config.environment, config.agentId, config.version);
}

/**
 * Remove an agent activation created and cannot use. Never throws: the failure
 * that made it necessary is what the admin needs to see, and a cleanup that
 * itself fails must not replace it.
 */
async function removeAgentQuietly(config: OperatorConfig): Promise<void> {
  try {
    await removeSupersededAgent(config);
  } catch {
    // Left behind; the operator screen lists it (it carries the marker).
  }
}

/** Re-enable a configured-but-disabled operator by redeploying its agent. */
export function useReactivateOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (config: OperatorConfig) => reactivateOperator(config),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/** Re-run the probe read on demand, from the operator screen. */
export function useOperatorCanary() {
  return useMutation({
    mutationFn: (config: OperatorConfig) => runOperatorCanary(config),
  });
}

/**
 * Continuously re-verifies the tool-approval gate on the live agent document.
 *
 * Verification is continuous, not one-time: `eddi.hitl.tool.enabled=false` (or
 * any other deployment-level change) can be flipped after activation and
 * nothing else would report it. `staleTime: 0` makes every mount — i.e. every
 * time the operator page is opened — re-check rather than serve a cached
 * "verified" from a stale mount. This is a MONITORING surface (the status
 * panel's gate badge, plus the metrics gauge the docs' alert watches) — it no
 * longer gates offering write scope, which activation itself enforces via the
 * gate read-back and the write canary's rollback.
 */
export function useVerifyOperatorGate(
  config: OperatorConfig | null | undefined,
  options: {
    /**
     * Check a paused operator too (`enabled: false`). The operator page needs the
     * verdict for its paused view, because the buttons there redeploy, retire or
     * delete the agent and must not act on one the checks would refuse.
     */
    evenIfDisabled?: boolean;
  } = {},
) {
  const agentId = config?.agentId ?? "";
  const ready = Boolean(agentId && (config?.enabled || options.evenIfDisabled));
  return useQuery({
    queryKey: operatorKeys.gate(agentId),
    queryFn: async () => {
      const result = await verifyGateInstalled(agentId);
      // Piggybacks on traffic that already has to happen for the status
      // panel, rather than opening a separate poll: every time an admin looks
      // at this page, the gauge that "the alert is on it dropping to 0"
      // refers to (docs/hitl.md, EDDI backend repo) gets refreshed too.
      await reportOperatorGateStatus(result.verified);
      return result;
    },
    enabled: ready,
    staleTime: 0,
  });
}

/* ─── Trust ─── */

/**
 * Whether the agent `platform.operator` names may be chatted with.
 *
 * Only an admin can write the variable, but the agent it names can still be
 * another than the one provisioned, so the Manager checks two things it can read
 * back from the agent store itself — the descriptor marker provisioning stamps,
 * and the verified approval gate — before any surface opens a conversation. See
 * `operator-trust.ts` for the reasoning, and for why a check that cannot finish
 * counts against the operator.
 *
 * `enabled` lets an always-mounted surface (the header drawer) defer the checks
 * until the admin actually opens it, instead of re-reading every version of the
 * agent document on each page load. The gate query is the one the operator page
 * already runs, so the two share a cache entry rather than asking twice.
 *
 * `includePaused` runs the checks for a paused operator as well (chat is off
 * there anyway). The operator page needs that, because its paused view offers
 * to redeploy, replace or delete the registered agent, and none of those may
 * act on an agent the checks would refuse.
 */
export function useOperatorTrust(
  config: OperatorConfig | null | undefined,
  enabled = true,
  options: { includePaused?: boolean } = {},
): OperatorTrust & {
  /** Run both checks again, e.g. after a transient failure. */
  recheck: () => void;
} {
  const agentId = config?.agentId ?? "";
  const live = Boolean(enabled && agentId && (config?.enabled || options.includePaused));
  const gate = useVerifyOperatorGate(live ? config : null, { evenIfDisabled: options.includePaused });
  const marker = useQuery({
    queryKey: operatorKeys.marker(agentId),
    queryFn: async () => {
      // At the version the store reports, never at `config.version`: that number
      // lives in the same variable as the agent id, so whoever
      // wrote the id also chose which version's descriptor would be inspected.
      // The current version is the one a new conversation is served by, and the
      // backend carries the descriptor forward on every edit of the agent
      // (DocumentDescriptorFilter), so the marker stamped at activation is on it.
      const version = await getAgentCurrentVersion(agentId);
      if (version == null) throw new Error("the agent has no current version");
      const descriptor = await getDescriptor(agentId, version);
      return hasOperatorMarker(descriptor.description);
    },
    enabled: live,
    staleTime: 30_000,
    retry: false,
  });
  // An operator from before the marker existed fails the check above through no
  // fault of its own. Asked only then: it reads the agent's workflows and tools.
  const askPreMarker = live && marker.data === false && gate.data?.verified === true;
  const recordedRevision = config?.provisionedRevision;
  const preMarker = useQuery({
    queryKey: [...operatorKeys.marker(agentId), "pre-marker", recordedRevision ?? 0],
    queryFn: () => isPreMarkerOperator({ agentId, provisionedRevision: recordedRevision }),
    enabled: askPreMarker,
    staleTime: 30_000,
    retry: false,
  });
  const { refetch: refetchGate } = gate;
  const { refetch: refetchMarker } = marker;
  const { refetch: refetchPreMarker } = preMarker;

  const trust = useMemo(
    () =>
      assessOperatorTrust({
        live,
        marker: marker.isError
          ? { status: "error", error: marker.error }
          : marker.data === undefined
            ? { status: "pending" }
            : { status: "success", value: marker.data },
        gate: gate.isError
          ? { status: "error", error: gate.error }
          : gate.data === undefined
            ? { status: "pending" }
            : { status: "success", value: gate.data },
        preMarker: !askPreMarker
          ? undefined
          : preMarker.isError
            ? { status: "error", error: preMarker.error }
            : preMarker.data === undefined
              ? { status: "pending" }
              : { status: "success", value: preMarker.data },
      }),
    [
      live,
      marker.isError,
      marker.error,
      marker.data,
      gate.isError,
      gate.error,
      gate.data,
      askPreMarker,
      preMarker.isError,
      preMarker.error,
      preMarker.data,
    ],
  );
  const recheck = useCallback(() => {
    void refetchMarker();
    void refetchGate();
    // Only where it was asked: refetch() runs even a disabled query.
    if (askPreMarker) void refetchPreMarker();
  }, [refetchMarker, refetchGate, refetchPreMarker, askPreMarker]);
  return { ...trust, recheck };
}

/* ─── Operators the config does not point at ─── */

/**
 * Operator agents on this deployment that `platform.operator` does not point
 * at — see `findUnregisteredOperators` for how they are recognised. One listing
 * per load, plus a few reads for each agent it finds (normally none), so it runs
 * on every visit to the operator screen.
 */
export function useUnregisteredOperators(config: OperatorConfig | null | undefined, enabled = true) {
  return useQuery({
    queryKey: operatorKeys.unregistered(config?.agentId ?? null),
    queryFn: () => findUnregisteredOperators(config),
    enabled,
    staleTime: 30_000,
    retry: false,
  });
}

/**
 * What adopting this agent would store, for the dialog that asks. Read anew each
 * time the dialog opens and then left alone, so the values cannot change between
 * being read by the administrator and being confirmed.
 */
export function useOperatorAdoptionReview(candidate: DiscoveredOperator | null, environment: string) {
  return useQuery({
    queryKey: [...operatorKeys.all, "adoption-review", candidate?.agentId, candidate?.version, environment],
    queryFn: () => reviewOperatorAdoption(candidate!, environment),
    enabled: candidate !== null,
    staleTime: Infinity,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    retry: false,
  });
}

/** Register a reviewed agent as THE operator (writes `platform.operator`). */
export function useAdoptOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ review, authEnabled }: { review: OperatorAdoptionReview; authEnabled: boolean }) =>
      adoptOperatorAgent(review, authEnabled),
    onSettled: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/** Undeploy and delete an operator agent the config does not own. */
export function useRemoveOperatorAgent() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ candidate, environment }: { candidate: DiscoveredOperator; environment?: string }) =>
      removeOperatorAgent(candidate, environment),
    onSettled: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/**
 * Whether the agent the config points at still exists — the inverse of the
 * listing above: a config left pointing at a deleted agent made every action on
 * the operator screen a 404.
 */
export function useOperatorAgentPresence(config: OperatorConfig | null | undefined) {
  const agentId = config?.agentId ?? "";
  return useQuery({
    queryKey: operatorKeys.presence(agentId),
    queryFn: () => agentPresence(agentId),
    enabled: Boolean(agentId),
    staleTime: 30_000,
  });
}

/* ─── Kill switch ─── */

/** Undeploy the operator and mark it disabled. Reversible by re-activating. */
export function useDeactivateOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (config: OperatorConfig) => deactivateOperator(config),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/** Delete the operator agent and its config entirely. */
export function useResetOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (config: OperatorConfig) => resetOperator(config),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/**
 * Drop the operator config and nothing else.
 *
 * For an agent the trust checks did not pass (`useOperatorTrust`). The id in
 * `platform.operator` may then name an agent nobody provisioned as an operator,
 * and undeploying or deleting it from here would act on somebody else's agent
 * on an editor's say-so. The agent is left exactly as it is; the Agents screen
 * is where to look at it.
 */
export function useUnregisterOperator() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => clearOperatorConfig(),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: operatorKeys.all });
    },
  });
}

/* ─── Upgrade ─── */

/**
 * Whether the live operator predates this Manager, and what an upgrade changes.
 *
 * Derived from the config the caller already holds rather than fetched: every
 * surface that shows the notice (the operator page, the drawer, the dashboard)
 * already reads the config, so this costs no request. Logs once per page load
 * to the browser console as well — see `logOutdatedOnce`.
 */
export function useOperatorUpgradeAssessment(
  config: OperatorConfig | null | undefined,
): OperatorUpgradeAssessment | null {
  const assessment = useMemo(() => assessOperatorUpgrade(config), [config]);
  useEffect(() => {
    logOutdatedOnce(assessment);
  }, [assessment]);
  return assessment;
}

/* ─── Helpers ─── */

/**
 * Sets a freshly provisioned operator to `internal` visibility when workspaces
 * are enforced. Never throws: a failure is logged and the activation carries on.
 */
async function shareOperatorWithEveryoneSignedIn(agentId: string): Promise<void> {
  try {
    const info = await getWorkspaceInfo();
    if (!info.enabled) return;
    await setResourceVisibility(agentId, "internal");
  } catch (e) {
    console.warn("[operator] Could not make the operator available to everyone signed in:", e);
  }
}
