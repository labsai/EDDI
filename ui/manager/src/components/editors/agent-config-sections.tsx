import { useState, useRef, useEffect, useMemo, useId, memo } from "react";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { useTranslation } from "react-i18next";
import {
  ShieldCheck,
  Fingerprint,
  KeyRound,
  Brain,
  Moon,
  Plus,
  X,
  Sparkles,
  ShieldBan,
  Cable,
  Hash,
  Copy,
  Check,
  Lightbulb,
  Trash2,
  AlertTriangle,
  Search,
  Hand,
  NotebookPen,
  Gauge,
  Repeat,
} from "lucide-react";
import type { AgentEdit } from "@/lib/agent-draft";
import { useSkills } from "@eddi/app-kit/hooks/use-capabilities";
import {
  DEFAULT_SIGNATURE_ALGORITHM,
  SIGNATURE_ALGORITHMS,
  signatureAlgorithmRank,
  type Agent,
  type AgentPublicKey,
  type ChannelConnector,
  type SignatureAlgorithm,
} from "@eddi/app-kit/lib/api/agents";
import {
  DEFAULT_MAX_REVISIONS_PER_TURN,
  MAX_NOTIFY_RECIPIENTS,
  MAX_PAUSE_REASON_LENGTH,
  MAX_REVISIONS_PER_TURN,
  MIN_REVISIONS_PER_TURN,
  type AgentHitlConfig,
  type HitlRejectionAction,
  type ToolApprovalsConfig,
} from "@eddi/app-kit/lib/api/hitl";
import { hasPauseSettings, withoutPauseSettings } from "@/lib/hitl-oversight-config";
import { mergeNotify, parseNotifyRecipients } from "@eddi/app-kit/lib/hitl-notify";
import { SlackNotifyField } from "@eddi/app-kit/components/hitl/slack-notify-field";
import { parseCostCeiling } from "@/lib/cost-ceiling";
import { MAX_CONTINUATIONS, MAX_CONTINUATION_INPUT_LENGTH, parseMaxContinuations } from "@/lib/continuation";
import { isValidIsoDuration, requiresApprovalTimeout } from "@eddi/app-kit/lib/hitl-config";
import { CONFIDENCE_COLORS } from "@eddi/app-kit/lib/constants";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { ToolApprovalsEditor } from "./tool-approvals-editor";
import { ApprovalContextEditor } from "@eddi/app-kit/components/editors/approval-context-editor";
import { approvalContextHasErrors } from "@eddi/app-kit/lib/hitl-approval-context";
import { DreamDetailFields, DreamScheduleNote, MemoryWriteAccessFields, OwnMemoryRules } from "./user-memory-fields";
import { dreamMinEntriesInvalid, dreamTargetInvalid } from "@/lib/user-memory-config";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { Button } from "@eddi/ui";
import { toast } from "sonner";

/** What every agent-detail section takes from the page. */
interface AgentSectionProps {
  /** The page's draft of the agent document. */
  agent: Agent;
  /** Records an edit in the draft — nothing is saved until the page's Save. */
  onChange: AgentEdit;
  /** True while the page is saving the draft. */
  disabled?: boolean;
  /** Whether this section's fields differ from the saved version. */
  modified?: boolean;
}

// ─── Draft input helpers ─────────────────────────────────────────────────────

/**
 * Text input that writes every keystroke into the page's draft. Edits are local
 * until the page's Save, so there is nothing left to debounce.
 */
function DraftInput({
  value,
  onCommit,
  ...rest
}: Omit<React.InputHTMLAttributes<HTMLInputElement>, "onChange"> & {
  value: string;
  onCommit: (v: string) => void;
}) {
  return <input {...rest} value={value} onChange={(e) => onCommit(e.target.value)} />;
}

/**
 * What a typed string means as a draft value: the number it parses to — 0
 * included, since 0 is a real setting ("0 days" turns pruning off) — or
 * `fallback` when it is empty or half-typed ("", "-", ".") and parses to NaN.
 * `parseFloat(v) || fallback` conflated the two and turned a typed 0 into the
 * fallback on save while the box kept showing 0.
 */
function parseDraftNumber(text: string, fallback: number): number {
  const parsed = parseFloat(text);
  return Number.isNaN(parsed) ? fallback : parsed;
}

/**
 * Number input that keeps what is typed (an empty or half-typed number stays
 * on screen) and writes the parsed value — or `fallback` — into the draft.
 */
function DraftNumberInput({
  value,
  onCommit,
  fallback = 0,
  ...rest
}: Omit<React.InputHTMLAttributes<HTMLInputElement>, "onChange" | "value"> & {
  value: number;
  onCommit: (v: number) => void;
  fallback?: number;
}) {
  const [local, setLocal] = useState(String(value));

  // Follow the draft when it changes underneath (Discard, a save, a version
  // switch) — but not when it merely holds the number this field just parsed.
  useEffect(() => {
    setLocal((prev) => (parseDraftNumber(prev, fallback) === value ? prev : String(value)));
  }, [value, fallback]);

  return (
    <input
      {...rest}
      type="number"
      value={local}
      onChange={(e) => {
        setLocal(e.target.value);
        onCommit(parseDraftNumber(e.target.value, fallback));
      }}
    />
  );
}

// ─── Security & Identity ────────────────────────────────────────────────────

/** The security flags the backend has; `signMcpInvocations` was removed there. */
type SecurityFlag = "signInterAgentMessages" | "requirePeerVerification";

/**
 * The page's signing-key actions: generate, supersede, revoke, and the minimum
 * signature algorithm. Absent hides the buttons: the endpoints are admin-only,
 * since whoever can mint or retire a key decides what signs as the agent.
 */
export interface SigningKeyAction {
  /** Generates a key of `algorithm`. */
  onGenerate: (algorithm: SignatureAlgorithm) => void;
  /** Revokes key `keyVersion` (0 = the legacy `identity.publicKey`). */
  onRevoke: (keyVersion: number) => void;
  /** Supersedes key `keyVersion` (0 = the legacy `identity.publicKey`). Absent hides Supersede. */
  onSupersede?: (keyVersion: number) => void;
  /** Sets the agent's minimum signature algorithm; `"none"` removes it. Absent makes the minimum read-only. */
  onSetMinimumAlgorithm?: (algorithm: SignatureAlgorithm | "none") => void;
  /** True while a key change is in flight. */
  pending: boolean;
  /** Why changing keys is not possible right now; the buttons are disabled while set. */
  disabledReason?: string;
}

/** `AgentPublicKey.MAX_VERSION`: a declared version above it is malformed and never signs. */
const MAX_KEY_VERSION = 1_000_000;

/**
 * The key the agent signs with, as the backend picks it: the highest version
 * from 1 to {@link MAX_KEY_VERSION}, revoked or not. Undefined when there is
 * none, and the legacy `identity.publicKey` signs.
 */
function newestSigningKey(keys: AgentPublicKey[]): AgentPublicKey | undefined {
  let newest: AgentPublicKey | undefined;
  for (const k of keys) {
    const version = k.version ?? 0;
    if (version < 1 || version > MAX_KEY_VERSION) continue;
    // Of a version declared twice, the backend takes a revoked entry if there is
    // one (`AgentIdentity.signingKey()`), else the first.
    const newestVersion = newest?.version ?? 0;
    if (version > newestVersion || (version === newestVersion && k.revoked && !newest?.revoked)) newest = k;
  }
  return newest;
}

/** Whether `k` is in use: declared, neither revoked nor superseded. */
function isCurrentKey(k: AgentPublicKey): boolean {
  return !k.revoked && k.supersededAtMs == null;
}

export const SecurityIdentitySection = memo(function SecurityIdentitySection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  signingKeyAction,
}: AgentSectionProps & { signingKeyAction?: SigningKeyAction }) {
  const { t } = useTranslation();
  const keys = agent.identity?.keys ?? [];
  const legacyKey = agent.identity?.publicKey;
  const hasSigningKey = keys.length > 0 || !!legacyKey;
  // The backend refuses a save with signing on unless the key that would sign is
  // usable. That refusal is certain when there is no such key, or when it is
  // revoked: the agent signs with its newest key and never falls back to an
  // older one (`AgentIdentity.signingKeyVersion()`).
  const signingKey = newestSigningKey(keys);
  const hasUsableKey = signingKey ? !signingKey.revoked : !!legacyKey;
  const signingWithoutKey = !!agent.security?.signInterAgentMessages && !hasUsableKey;
  /** The key the admin asked to revoke, awaiting confirmation. */
  const [revokeVersion, setRevokeVersion] = useState<number | null>(null);
  /** The key the admin asked to supersede, awaiting confirmation. */
  const [supersedeVersion, setSupersedeVersion] = useState<number | null>(null);
  /** The lower floor the admin picked, awaiting confirmation. */
  const [lowerFloorTo, setLowerFloorTo] = useState<SignatureAlgorithm | "none" | null>(null);
  const keyButtonsDisabled = disabled || !!signingKeyAction?.pending || !!signingKeyAction?.disabledReason;
  // The backend refuses a new key weaker than the agent's floor or than its
  // newest key (a legacy-only agent's newest key is Ed25519), so those choices
  // are not offered. A deployment-wide floor is not known here; the backend's
  // refusal names it.
  const floor = agent.security?.minimumSignatureAlgorithm;
  const floorRank = floor ? signatureAlgorithmRank(floor) : -1;
  const weakestAllowedRank = Math.max(0, floorRank, signingKey ? signatureAlgorithmRank(signingKey.algorithm) : 0);
  const [chosenAlgorithm, setChosenAlgorithm] = useState<SignatureAlgorithm>(DEFAULT_SIGNATURE_ALGORITHM);
  const algorithm =
    signatureAlgorithmRank(chosenAlgorithm) >= weakestAllowedRank
      ? chosenAlgorithm
      : (SIGNATURE_ALGORITHMS[Math.min(weakestAllowedRank, SIGNATURE_ALGORITHMS.length - 1)] ?? DEFAULT_SIGNATURE_ALGORITHM);
  // A key can be superseded only while a newer key is current, as the backend checks.
  const newestCurrentVersion = keys.reduce(
    (highest, k) => (isCurrentKey(k) && (k.version ?? 0) > highest ? (k.version ?? 0) : highest),
    0,
  );
  const legacySuperseded = agent.identity?.publicKeySupersededAtMs != null;

  function supersedeButton(keyVersion: number) {
    if (!signingKeyAction?.onSupersede || newestCurrentVersion <= keyVersion) return null;
    return (
      <button
        type="button"
        onClick={() => setSupersedeVersion(keyVersion)}
        disabled={keyButtonsDisabled}
        title={signingKeyAction.disabledReason}
        className="shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium text-foreground transition-colors hover:bg-muted disabled:opacity-50"
        data-testid={`supersede-signing-key-${keyVersion}`}
      >
        {t("agentDetail.supersedeSigningKey", "Supersede")}
      </button>
    );
  }

  function algorithmBadge(name: string | undefined, testId: string) {
    return (
      <span
        className="inline-flex shrink-0 items-center rounded border border-border px-1.5 py-0.5 font-mono text-[9px] text-muted-foreground"
        dir="ltr"
        data-testid={testId}
      >
        {name ?? "Ed25519"}
      </span>
    );
  }

  function supersededBadge(testId: string) {
    return (
      <span className="shrink-0 text-[9px] font-medium text-muted-foreground" data-testid={testId}>
        {t("agentDetail.keySuperseded", "Superseded")}
      </span>
    );
  }

  /** Raising the floor is applied at once; lowering or removing it asks first. */
  function chooseFloor(value: string) {
    if (!signingKeyAction?.onSetMinimumAlgorithm) return;
    const next = value === "none" ? "none" : (value as SignatureAlgorithm);
    const nextRank = next === "none" ? -1 : signatureAlgorithmRank(next);
    if (nextRank === floorRank) return;
    if (nextRank < floorRank) setLowerFloorTo(next);
    else signingKeyAction.onSetMinimumAlgorithm(next);
  }

  function revokeButton(keyVersion: number) {
    if (!signingKeyAction) return null;
    return (
      <button
        type="button"
        onClick={() => setRevokeVersion(keyVersion)}
        disabled={keyButtonsDisabled}
        title={signingKeyAction.disabledReason}
        className="shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium text-destructive transition-colors hover:bg-destructive/10 disabled:opacity-50"
        data-testid={`revoke-signing-key-${keyVersion}`}
      >
        {t("agentDetail.revokeSigningKey", "Revoke")}
      </button>
    );
  }

  function toggle(field: SecurityFlag) {
    onChange({
      ...agent,
      security: { ...agent.security, [field]: !(agent.security?.[field] ?? false) },
    });
  }

  return (
    <EditorSection
      label={t("agentDetail.securityIdentity", "Security & Identity")}
      icon={ShieldCheck}
      accent="text-rose-500"
      variant="card"
      modified={modified}
      defaultOpen={
        !!(agent.security?.signInterAgentMessages || agent.security?.requirePeerVerification || agent.identity?.agentDid) || hasSigningKey
      }
    >
      {/* Identity */}
      <div className="space-y-3" data-testid="identity-section">
        <h3 className="flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
          <Fingerprint className="h-3.5 w-3.5" />
          {t("agentDetail.identity", "Cryptographic Identity")}
        </h3>
        <div className="grid grid-cols-2 gap-3">
          <div>
            <label className="mb-1 block text-xs text-muted-foreground">
              {t("agentDetail.agentDid", "Agent DID")}
            </label>
            {/* Read-only: the identity is engine-owned, and a save keeps the stored one. */}
            <input
              type="text"
              value={agent.identity?.agentDid ?? ""}
              readOnly
              placeholder="did:eddi:agent:..."
              className="h-8 w-full rounded-md border border-input bg-muted/50 px-2 text-xs text-muted-foreground font-mono"
              data-testid="identity-agent-did"
            />
          </div>
          <div>
            <label className="mb-1 block text-xs text-muted-foreground">
              {t("agentDetail.publicKey", "Public Key")}
            </label>
            <input
              type="text"
              value={agent.identity?.publicKey ?? ""}
              readOnly
              placeholder={t("agentDetail.publicKeyHint", "Legacy key; generated keys are listed below")}
              className="h-8 w-full rounded-md border border-input bg-muted/50 px-2 text-xs text-muted-foreground font-mono"
            />
          </div>
        </div>

        {/* The legacy key and the versioned ones side by side: generating a key
            keeps the legacy one, which peers still trust for v0 signatures until
            it is revoked. */}
        {hasSigningKey && (
          <div className="space-y-1.5">
            <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
              {t("agentDetail.publicKeys", "Public Keys")}
            </label>
            <div className="space-y-1">
              {legacyKey && (
                <div
                  className="flex items-center gap-2 rounded-md border border-border bg-muted/30 px-2.5 py-1.5"
                  data-testid="signing-key-legacy"
                >
                  <span className="inline-flex items-center rounded bg-muted px-1.5 py-0.5 text-[10px] font-semibold text-muted-foreground">
                    {t("agentDetail.legacyKey", "Legacy key (v0)")}
                  </span>
                  {algorithmBadge("Ed25519", "signing-key-algorithm-0")}
                  <span className="flex-1 truncate font-mono text-[10px] text-muted-foreground" dir="ltr">
                    {legacyKey.slice(0, 24)}…
                  </span>
                  {legacySuperseded ? supersededBadge("signing-key-superseded-0") : supersedeButton(0)}
                  {revokeButton(0)}
                </div>
              )}
              {keys.map((k, ki) => (
                <div
                  key={ki}
                  className="flex items-center gap-2 rounded-md border border-border bg-muted/30 px-2.5 py-1.5"
                >
                  <span className="inline-flex items-center rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-semibold text-primary">
                    {t("agentDetail.keyVersion", "Key v{{version}}", { version: k.version ?? ki })}
                  </span>
                  {algorithmBadge(k.algorithm, `signing-key-algorithm-${k.version ?? ki}`)}
                  <span className="flex-1 truncate font-mono text-[10px] text-muted-foreground" dir="ltr">
                    {k.publicKeyB64 ? `${k.publicKeyB64.slice(0, 24)}…` : "—"}
                  </span>
                  {k.revoked ? (
                    <>
                      <span className="text-[9px] text-destructive font-medium" data-testid={`signing-key-revoked-${k.version}`}>
                        {t("agentDetail.keyRevoked", "Revoked")}
                      </span>
                      {/* Deleting the private half is best effort: revoking again
                          retries it, as the confirmation dialog says. */}
                      {k.version != null && revokeButton(k.version)}
                    </>
                  ) : (
                    <>
                      {k.supersededAtMs != null
                        ? supersededBadge(`signing-key-superseded-${k.version}`)
                        : k.validUntilMs != null &&
                          k.validUntilMs > 0 &&
                          k.validUntilMs < Date.now() && (
                            <span className="text-[9px] text-destructive font-medium">{t("agentDetail.keyExpired", "Expired")}</span>
                          )}
                      {k.version != null && k.supersededAtMs == null && supersedeButton(k.version)}
                      {k.version != null && revokeButton(k.version)}
                    </>
                  )}
                </div>
              ))}
            </div>
          </div>
        )}

        {signingKeyAction && (
          <div className="flex items-start gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => signingKeyAction.onGenerate(algorithm)}
              disabled={keyButtonsDisabled}
              className="shrink-0 gap-1"
              data-testid="generate-signing-key"
            >
              <KeyRound className="h-3.5 w-3.5" aria-hidden="true" />
              {t("agentDetail.generateSigningKey", "Generate signing key")}
            </Button>
            <select
              value={algorithm}
              onChange={(e) => setChosenAlgorithm(e.target.value as SignatureAlgorithm)}
              disabled={keyButtonsDisabled}
              aria-label={t("agentDetail.keyAlgorithm", "Signature algorithm")}
              className="h-8 shrink-0 rounded-md border border-input bg-background px-2 text-xs"
              dir="ltr"
              data-testid="signing-key-algorithm-select"
            >
              {SIGNATURE_ALGORITHMS.map((name, rank) => (
                <option key={name} value={name} disabled={rank < weakestAllowedRank}>
                  {name}
                </option>
              ))}
            </select>
            <p className="text-[10px] text-muted-foreground" data-testid="generate-signing-key-hint">
              {signingKeyAction.disabledReason ??
                t(
                  "agentDetail.generateSigningKeyHint",
                  "Creates a new key pair of the chosen algorithm and saves it as a new agent version. The private key stays in the secrets vault; the agent signs with the newest key. Ed25519 is classical; ML-DSA-65 and ML-DSA-87 are post-quantum, with signatures of about 4 KB and 6 KB. An algorithm weaker than the agent's newest key or its minimum is not offered. Upgrade every node of a cluster before generating the first ML-DSA key.",
                )}
            </p>
          </div>
        )}
      </div>

      {signingKeyAction && (
        <AlertDialog
          open={revokeVersion !== null}
          onOpenChange={(open) => !open && setRevokeVersion(null)}
          title={t("agentDetail.revokeSigningKeyConfirm", "Revoke signing key v{{version}}?", { version: revokeVersion ?? 0 })}
          description={t(
            "agentDetail.revokeSigningKeyDesc",
            "Peers stop trusting every message signed with this key, whenever it was signed. Its private key is deleted from the vault (best effort: if the delete fails, revoking again retries it). This cannot be undone. Revoking the legacy v0 key removes it; a revoked versioned key stays listed, marked revoked. If it is the newest key, the agent stops signing, and every save with signing on is refused, until you generate a new one or turn signing off.",
          )}
          confirmLabel={t("agentDetail.revokeSigningKey", "Revoke")}
          cancelLabel={t("common.cancel", "Cancel")}
          variant="destructive"
          onConfirm={() => {
            if (revokeVersion !== null) signingKeyAction.onRevoke(revokeVersion);
            setRevokeVersion(null);
          }}
          isPending={signingKeyAction.pending}
        />
      )}

      {signingKeyAction && (
        <AlertDialog
          open={supersedeVersion !== null}
          onOpenChange={(open) => !open && setSupersedeVersion(null)}
          title={t("agentDetail.supersedeSigningKeyConfirm", "Supersede signing key v{{version}}?", { version: supersedeVersion ?? 0 })}
          description={t(
            "agentDetail.supersedeSigningKeyDesc",
            "Use this to retire a key that was not compromised, for example after moving to a stronger algorithm. Audit entries it signed stay verifiable and are reported as signed with a legacy key. In group conversations its signatures are refused after a short grace period, whatever time they claim, so finish running discussions first. Its private key is deleted from the vault once no deployed agent version signs with it. This cannot be undone. If the key may have leaked, revoke it instead.",
          )}
          confirmLabel={t("agentDetail.supersedeSigningKey", "Supersede")}
          cancelLabel={t("common.cancel", "Cancel")}
          onConfirm={() => {
            if (supersedeVersion !== null) signingKeyAction.onSupersede?.(supersedeVersion);
            setSupersedeVersion(null);
          }}
          isPending={signingKeyAction.pending}
        />
      )}

      {signingKeyAction && (
        <AlertDialog
          open={lowerFloorTo !== null}
          onOpenChange={(open) => !open && setLowerFloorTo(null)}
          title={t("agentDetail.lowerMinimumAlgorithmConfirm", "Lower the minimum signature algorithm?")}
          description={t(
            "agentDetail.lowerMinimumAlgorithmDesc",
            "Signatures made with weaker keys of this agent are accepted again, and a weaker key can be generated for it. The change is saved as a new agent version and recorded in the audit ledger.",
          )}
          confirmLabel={t("agentDetail.lowerMinimumAlgorithm", "Lower")}
          cancelLabel={t("common.cancel", "Cancel")}
          variant="destructive"
          onConfirm={() => {
            if (lowerFloorTo !== null) signingKeyAction.onSetMinimumAlgorithm?.(lowerFloorTo);
            setLowerFloorTo(null);
          }}
          isPending={signingKeyAction.pending}
        />
      )}

      {/* Security toggles */}
      <div className="space-y-2 border-t border-border pt-3" data-testid="security-toggles">
        <h3 className="flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
          <ShieldCheck className="h-3.5 w-3.5" />
          {t("agentDetail.securityFlags", "Signing & Verification")}
        </h3>

        {signingWithoutKey && (
          <div
            className="flex items-start gap-2 rounded-lg border border-warn-400/30 bg-warn-50 px-3 py-2.5 dark:bg-warn-900/15 dark:border-warn-700/30"
            data-testid="security-flag-warning"
            role="alert"
          >
            <AlertTriangle className="h-4 w-4 text-warn-600 dark:text-warn-400 mt-0.5 shrink-0" />
            <p className="text-[11px] text-warn-800 dark:text-warn-300 leading-relaxed">
              {t(
                "agentDetail.signingNeedsKey",
                "This agent has no usable signing key (none is declared, or the newest one is revoked), so a save with signing on is refused. An admin can generate one above.",
              )}
            </p>
          </div>
        )}

        {([
          ["signInterAgentMessages", t("agentDetail.signA2A", "Sign group-conversation messages"), t("agentDetail.signA2ADesc", "Sign this agent's group-conversation messages with its newest signing key")],
          ["requirePeerVerification", t("agentDetail.requirePeer", "Require peer verification"), t("agentDetail.requirePeerDesc", "Check the signatures of earlier speakers' messages before this agent replies in a group conversation. Other agents' messages that do not verify are withheld from it. In a group, once any member, the moderator or the facilitator requires verification, votes, negotiation tables and lessons count only signed entries for everyone, so every agent that writes there should sign. A verifying agent gets no artifact tools. In every conversation, 1:1 chats included, it is shown no group- or global-visible memory about the user that another agent wrote")],
        ] as const).map(([field, label, desc]) => (
          <label key={field} className="flex items-start gap-2.5 py-1">
            <input
              type="checkbox"
              checked={agent.security?.[field] ?? false}
              onChange={() => toggle(field)}
              disabled={disabled}
              className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
              data-testid={`security-flag-${field}`}
            />
            <div>
              <span className="text-xs font-medium text-foreground">{label}</span>
              <p className="text-[10px] text-muted-foreground">{desc}</p>
            </div>
          </label>
        ))}

        {/* Not part of the draft: the floor changes through its own admin call,
            which saves a new agent version, like a key change. */}
        <div className="flex items-start gap-2.5 py-1" data-testid="minimum-algorithm">
          <select
            value={floor ?? "none"}
            onChange={(e) => chooseFloor(e.target.value)}
            disabled={!signingKeyAction?.onSetMinimumAlgorithm || keyButtonsDisabled}
            title={signingKeyAction?.disabledReason}
            aria-label={t("agentDetail.minimumAlgorithm", "Minimum signature algorithm")}
            className="h-7 shrink-0 rounded-md border border-input bg-background px-2 text-xs"
            dir="ltr"
            data-testid="minimum-algorithm-select"
          >
            <option value="none">{t("agentDetail.minimumAlgorithmNone", "None")}</option>
            {SIGNATURE_ALGORITHMS.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
            {floor && floorRank < 0 && <option value={floor}>{floor}</option>}
          </select>
          <div>
            <span className="text-xs font-medium text-foreground">{t("agentDetail.minimumAlgorithm", "Minimum signature algorithm")}</span>
            <p className="text-[10px] text-muted-foreground">
              {t(
                "agentDetail.minimumAlgorithmDesc",
                "Signatures of this agent made with a weaker key are refused in group conversations and reported as a legacy key by audit verification, and no weaker key can be generated for it. Changing it saves a new agent version at once (administrators only). An agent that signs needs a key at least this strong first.",
              )}
            </p>
          </div>
        </div>
      </div>
    </EditorSection>
  );
});

// ─── Capabilities ───────────────────────────────────────────────────────────

const confidenceColors = CONFIDENCE_COLORS;

/** Autocomplete input for selecting a skill from the registry or typing a custom one. */
function SkillAutocomplete({
  value,
  onChange,
  onSelect,
  placeholder,
  disabled = false,
}: {
  value: string;
  onChange: (v: string) => void;
  onSelect: (skill: string) => void;
  placeholder?: string;
  disabled?: boolean;
}) {
  const { data: allSkills } = useSkills();
  const [open, setOpen] = useState(false);
  const [highlighted, setHighlighted] = useState(-1);
  const wrapperRef = useRef<HTMLDivElement>(null);

  const suggestions = useMemo(() => {
    if (!allSkills || !value.trim()) return [];
    const q = value.trim().toLowerCase();
    return allSkills.filter((s) => s.toLowerCase().includes(q));
  }, [allSkills, value]);

  // Close on outside click
  useEffect(() => {
    function handleClick(e: MouseEvent) {
      if (wrapperRef.current && !wrapperRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    }
    document.addEventListener("mousedown", handleClick);
    return () => document.removeEventListener("mousedown", handleClick);
  }, []);

  function handleKeyDown(e: React.KeyboardEvent) {
    if (isImeComposing(e)) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      setHighlighted((h) => Math.min(h + 1, suggestions.length - 1));
      setOpen(true);
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      setHighlighted((h) => Math.max(h - 1, 0));
    } else if (e.key === "Enter") {
      e.preventDefault();
      if (highlighted >= 0 && highlighted < suggestions.length) {
        onSelect(suggestions[highlighted]!);
        setOpen(false);
        setHighlighted(-1);
      } else if (value.trim()) {
        onSelect(value.trim());
        setOpen(false);
      }
    } else if (e.key === "Escape") {
      setOpen(false);
    }
  }

  return (
    <div ref={wrapperRef} className="relative flex-1">
      <Search className="absolute start-2 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground pointer-events-none" />
      <input
        type="text"
        value={value}
        disabled={disabled}
        onChange={(e) => { onChange(e.target.value); setOpen(true); setHighlighted(-1); }}
        onFocus={() => { if (value.trim()) setOpen(true); }}
        onKeyDown={handleKeyDown}
        placeholder={placeholder}
        className="h-8 w-full rounded-md border border-input bg-background ps-7 pe-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        data-testid="skill-autocomplete-input"
        autoComplete="off"
      />
      {open && suggestions.length > 0 && (
        <div
          className="absolute z-50 mt-1 max-h-40 w-full overflow-auto rounded-lg border border-border bg-card shadow-lg"
          data-testid="skill-autocomplete-dropdown"
        >
          {suggestions.map((skill, i) => (
            <button
              key={skill}
              type="button"
              onMouseDown={(e) => { e.preventDefault(); onSelect(skill); setOpen(false); }}
              onMouseEnter={() => setHighlighted(i)}
              className={`w-full px-3 py-1.5 text-start text-xs transition-colors ${
                i === highlighted
                  ? "bg-primary/10 text-primary"
                  : "text-foreground hover:bg-secondary"
              }`}
            >
              {skill}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

/** Inline key-value editor for capability attributes. */
function CapabilityAttributesEditor({
  attributes,
  onChange,
  disabled,
}: {
  attributes: Record<string, string>;
  onChange: (attrs: Record<string, string>) => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const entries = Object.entries(attributes);
  const [newKey, setNewKey] = useState("");
  const [newValue, setNewValue] = useState("");

  function addAttribute() {
    if (!newKey.trim()) return;
    onChange({ ...attributes, [newKey.trim()]: newValue.trim() });
    setNewKey("");
    setNewValue("");
  }

  function removeAttribute(key: string) {
    const next = { ...attributes };
    delete next[key];
    onChange(next);
  }

  return (
    <div className="space-y-1.5 ps-3 border-s-2 border-violet-500/20">
      {entries.map(([k, v]) => (
        <AttrRow
          key={k}
          attrKey={k}
          attrValue={v}
          onCommit={(val) => onChange({ ...attributes, [k]: val })}
          onRemove={() => removeAttribute(k)}
          disabled={disabled}
        />
      ))}
      <div className="flex items-center gap-1.5">
        <input
          type="text"
          value={newKey}
          onChange={(e) => setNewKey(e.target.value)}
          onKeyDown={(e) => { if (isImeComposing(e)) return; if (e.key === "Enter") { e.preventDefault(); addAttribute(); } }}
          placeholder={t("agentDetail.attributeKey", "key")}
          disabled={disabled}
          className="h-6 w-20 rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-50"
          data-testid="attribute-key-input"
        />
        <input
          type="text"
          value={newValue}
          onChange={(e) => setNewValue(e.target.value)}
          onKeyDown={(e) => { if (isImeComposing(e)) return; if (e.key === "Enter") { e.preventDefault(); addAttribute(); } }}
          placeholder={t("agentDetail.attributeValue", "value")}
          disabled={disabled}
          className="h-6 flex-1 rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-50"
          data-testid="attribute-value-input"
        />
        <button
          type="button"
          onClick={addAttribute}
          disabled={!newKey.trim() || disabled}
          className="rounded p-0.5 text-muted-foreground hover:text-primary transition-colors disabled:opacity-50"
          title={t("agentDetail.addAttribute", "Add attribute")}
        >
          <Plus className="h-3 w-3" />
        </button>
      </div>
    </div>
  );
}

/** Single attribute row; every keystroke goes into the page's draft. */
function AttrRow({
  attrKey,
  attrValue,
  onCommit,
  onRemove,
  disabled,
}: {
  attrKey: string;
  attrValue: string;
  onCommit: (val: string) => void;
  onRemove: () => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-1.5">
      <span className="shrink-0 rounded bg-violet-500/10 px-1.5 py-0.5 text-[10px] font-medium text-violet-600 dark:text-violet-400">
        {attrKey}
      </span>
      <input
        type="text"
        value={attrValue}
        onChange={(e) => onCommit(e.target.value)}
        disabled={disabled}
        aria-label={attrKey}
        data-testid={`attribute-value-${attrKey}`}
        className="h-6 flex-1 rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-50"
      />
      <button
        aria-label={t("common.removeItem", { item: attrKey, defaultValue: "Remove {{item}}" })}
        type="button"
        onClick={onRemove}
        disabled={disabled}
        data-testid={`attribute-remove-${attrKey}`}
        className="rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors disabled:opacity-50"
      >
        <X className="h-3 w-3" />
      </button>
    </div>
  );
}

export const CapabilitiesSection = memo(function CapabilitiesSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
}: AgentSectionProps) {
  const { t } = useTranslation();
  const [newSkill, setNewSkill] = useState("");
  const [expandedIdx, setExpandedIdx] = useState<number | null>(null);

  const caps = agent.capabilities ?? [];

  function addCapability(skill: string) {
    if (!skill.trim()) return;
    // Avoid duplicates
    if (caps.some((c) => c.skill === skill.trim())) {
      toast.error(t("agentDetail.skillAlreadyExists", "This skill is already declared"));
      return;
    }
    const updated = [...caps, { skill: skill.trim(), confidence: "medium", attributes: {} }];
    onChange({ ...agent, capabilities: updated });
    setNewSkill("");
  }

  function removeCapability(idx: number) {
    const updated = caps.filter((_, i) => i !== idx);
    onChange({ ...agent, capabilities: updated });
    if (expandedIdx === idx) setExpandedIdx(null);
  }

  function updateConfidence(idx: number, confidence: string) {
    const updated = caps.map((c, i) => (i === idx ? { ...c, confidence } : c));
    onChange({ ...agent, capabilities: updated });
  }

  function updateAttributes(idx: number, attributes: Record<string, string>) {
    const updated = caps.map((c, i) => (i === idx ? { ...c, attributes } : c));
    onChange({ ...agent, capabilities: updated });
  }

  return (
    <EditorSection
      label={t("agentDetail.capabilities", "Capabilities")}
      icon={Sparkles}
      accent="text-violet-500"
      variant="card"
      modified={modified}
      defaultOpen={caps.length > 0}
    >
      <div className="space-y-3" data-testid="capabilities-section">
        <p className="text-[10px] text-muted-foreground">
          {t("agentDetail.capabilitiesDesc", "Declared skills for A2A agent card and capability registry. Other agents discover these when choosing delegation targets.")}
        </p>

        {caps.length > 0 && (
          <div className="space-y-2">
            {caps.map((cap, i) => (
              <div
                key={`${cap.skill}-${i}`}
                className="rounded-lg border border-border bg-background overflow-hidden"
                data-testid={`capability-entry-${i}`}
              >
                {/* Capability row */}
                <div className="flex items-center gap-2 p-2.5">
                  <button
                    type="button"
                    onClick={() => setExpandedIdx(expandedIdx === i ? null : i)}
                    className="text-muted-foreground hover:text-foreground transition-colors"
                    title={t("agentDetail.toggleAttributes", "Toggle attributes")}
                  >
                    <Sparkles className="h-3.5 w-3.5 text-violet-500" />
                  </button>
                  <span className="flex-1 text-xs font-medium text-foreground">{cap.skill}</span>
                  {/* Confidence badge */}
                  <select
                    disabled={disabled}
                    value={cap.confidence ?? "medium"}
                    onChange={(e) => updateConfidence(i, e.target.value)}
                    className={`h-7 rounded-full border px-2 text-[10px] font-semibold focus:outline-none focus:ring-1 focus:ring-ring ${confidenceColors[cap.confidence ?? "medium"] ?? ""}`}
                    data-testid={`confidence-select-${i}`}
                  >
                    <option value="low">{t("agentDetail.confidenceLow", "Low")}</option>
                    <option value="medium">{t("agentDetail.confidenceMedium", "Medium")}</option>
                    <option value="high">{t("agentDetail.confidenceHigh", "High")}</option>
                  </select>
                  {/* Attribute count pill */}
                  {cap.attributes && Object.keys(cap.attributes).length > 0 && (
                    <button
                      type="button"
                      onClick={() => setExpandedIdx(expandedIdx === i ? null : i)}
                      data-testid={`capability-attributes-toggle-${i}`}
                      className="rounded-full bg-violet-500/10 px-1.5 py-0.5 text-[9px] font-medium text-violet-600 dark:text-violet-400 hover:bg-violet-500/20 transition-colors"
                    >
                      {Object.keys(cap.attributes).length} {t("agentDetail.attrs", "attrs")}
                    </button>
                  )}
                  <button
                    aria-label={t("common.remove", "Remove")}
                    type="button"
                    onClick={() => removeCapability(i)}
                    disabled={disabled}
                    data-testid={`remove-capability-${i}`}
                    className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                </div>
                {/* Expanded attributes editor */}
                {expandedIdx === i && (
                  <div className="border-t border-border bg-violet-500/[0.02] px-3 py-2.5">
                    <p className="mb-1.5 text-[10px] font-medium text-muted-foreground">
                      {t("agentDetail.attributesLabel", "Attributes")}
                    </p>
                    <CapabilityAttributesEditor
                      attributes={cap.attributes ?? {}}
                      onChange={(attrs) => updateAttributes(i, attrs)}
                      disabled={disabled}
                    />
                  </div>
                )}
              </div>
            ))}
          </div>
        )}

        {/* Add new skill — autocomplete */}
        <div className="flex gap-1.5">
          <SkillAutocomplete
            value={newSkill}
            onChange={setNewSkill}
            onSelect={addCapability}
            disabled={disabled}
            placeholder={t("agentDetail.capabilityPlaceholder", "Search or type a skill name...")}
          />
          <button
            aria-label={t("common.add", "Add")}
            type="button"
            onClick={() => addCapability(newSkill)}
            disabled={!newSkill.trim() || disabled}
            className="inline-flex h-8 items-center gap-1 rounded-md border border-input px-2 text-xs font-medium text-foreground transition-colors hover:bg-secondary disabled:opacity-50"
            data-testid="add-capability-btn"
          >
            <Plus className="h-3 w-3" />
          </button>
        </div>
      </div>
    </EditorSection>
  );
});

// ─── User Memory ────────────────────────────────────────────────────────────

/** `Property.Visibility` in the backend. */
const MEMORY_VISIBILITIES: readonly string[] = ["self", "group", "global"];
/**
 * The recall orders the user-memory stores implement (`IUserMemoryStore`):
 * recency, and `most_accessed`. Anything else is read as recency.
 */
const MEMORY_RECALL_ORDERS: readonly string[] = ["most_recent", "most_accessed"];

export const UserMemorySection = memo(function UserMemorySection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
}: AgentSectionProps & {
  /** Told whether the section holds a value the backend would refuse. */
  onValidityChange?: (invalid: boolean) => void;
}) {
  const { t } = useTranslation();

  const enabled = agent.enableMemoryTools ?? false;
  const cfg = agent.userMemoryConfig ?? {};
  // Everything but the write guardrails applies as soon as the block is declared.
  const declared = agent.userMemoryConfig != null;
  // Switching the rules off and on again must not lose them.
  const lastConfig = useRef(agent.userMemoryConfig);
  if (declared) lastConfig.current = agent.userMemoryConfig;
  // Stored by an earlier version of this select ("most_relevant"), or by hand.
  const recallOrderUnknown = cfg.recallOrder != null && !MEMORY_RECALL_ORDERS.includes(cfg.recallOrder);
  const dream = cfg.dream ?? {};
  const guardrails = cfg.guardrails ?? {};
  const invalid = dreamTargetInvalid(dream) || dreamMinEntriesInvalid(dream);
  useEffect(() => {
    onValidityChange?.(invalid);
    return () => onValidityChange?.(false);
  }, [invalid, onValidityChange]);

  function setOwnRules(on: boolean) {
    if (on) return patch({ userMemoryConfig: lastConfig.current ?? {} });
    const next = { ...agent };
    delete next.userMemoryConfig;
    onChange(next);
  }

  function patch(updates: Partial<Agent>) {
    onChange({ ...agent, ...updates });
  }

  function patchConfig(updates: Record<string, unknown>) {
    patch({ userMemoryConfig: { ...cfg, ...updates } });
  }

  function patchDream(updates: Record<string, unknown>) {
    patchConfig({ dream: { ...dream, ...updates } });
  }

  function patchGuardrails(updates: Record<string, unknown>) {
    patchConfig({ guardrails: { ...guardrails, ...updates } });
  }

  return (
    <EditorSection
      label={t("agentDetail.userMemory", "User Memory")}
      icon={Brain}
      accent="text-teal-500"
      variant="card"
      modified={modified}
      defaultOpen={enabled || declared}
    >
      <div className="space-y-4" data-testid="user-memory-section">
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t("agentDetail.userMemoryDesc", "Persistent per-user memory with LLM tools (remember/recall/forget). Basic longTerm property persistence always works regardless of this toggle.")}
        </p>

        <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={enabled}
            onChange={() => patch({ enableMemoryTools: !enabled })}
            disabled={disabled}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
          />
          <NotebookPen className="h-3.5 w-3.5 text-teal-500" />
          {t("agentDetail.enableMemoryTools", "Enable Memory Tools")}
        </label>

        {!enabled && <OwnMemoryRules checked={declared} onChange={setOwnRules} disabled={disabled} />}

        {(enabled || declared) && (
          <div className="space-y-4 rounded-lg border border-teal-500/20 bg-teal-500/5 p-4">
            {/* Core settings */}
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.defaultVisibility", "Default Visibility")}
                </label>
                <select
                  disabled={disabled}
                  value={cfg.defaultVisibility ?? "self"}
                  onChange={(e) => patchConfig({ defaultVisibility: e.target.value })}
                  className="h-7 w-full rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  data-testid="memory-default-visibility"
                >
                  {/* The backend's Property.Visibility: self, group, global. */}
                  <option value="self">{t("agentDetail.visibilitySelf", "self")}</option>
                  <option value="group">{t("agentDetail.visibilityGroup", "group")}</option>
                  <option value="global">{t("agentDetail.visibilityGlobal", "global")}</option>
                  {/* A stored value that is none of them is shown as what it is:
                      a select with no matching option displays its FIRST one. */}
                  {cfg.defaultVisibility != null && !MEMORY_VISIBILITIES.includes(cfg.defaultVisibility) && (
                    <option value={cfg.defaultVisibility}>
                      {t("agentDetail.storedValueUnknown", "{{value}} (not a known value)", { value: cfg.defaultVisibility })}
                    </option>
                  )}
                </select>
              </div>
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.maxRecallEntries", "Max Recall")}
                </label>
                <DraftNumberInput
                  disabled={disabled}
                  value={cfg.maxRecallEntries ?? 50}
                  onCommit={(v) => patchConfig({ maxRecallEntries: v })}
                  fallback={50}
                  className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              </div>
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.maxEntriesPerUser", "Max per User")}
                </label>
                <DraftNumberInput
                  disabled={disabled}
                  value={cfg.maxEntriesPerUser ?? 500}
                  onCommit={(v) => patchConfig({ maxEntriesPerUser: v })}
                  fallback={500}
                  className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              </div>
            </div>

            <div className="grid grid-cols-2 gap-3">
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.onCapReached", "On Cap Reached")}
                </label>
                <select
                  disabled={disabled}
                  value={cfg.onCapReached ?? "evict_oldest"}
                  onChange={(e) => patchConfig({ onCapReached: e.target.value })}
                  className="h-7 w-full rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                >
                  <option value="evict_oldest">{t("agentDetail.onCapEvict", "Evict Oldest")}</option>
                  <option value="reject">{t("agentDetail.onCapReject", "Reject")}</option>
                </select>
              </div>
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.recallOrder", "Recall Order")}
                </label>
                <select
                  disabled={disabled}
                  value={cfg.recallOrder ?? "most_recent"}
                  onChange={(e) => patchConfig({ recallOrder: e.target.value })}
                  className="h-7 w-full rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  data-testid="memory-recall-order"
                  aria-describedby={recallOrderUnknown ? "memory-recall-order-unknown" : undefined}
                >
                  {/* The two orders the stores implement (IUserMemoryStore);
                      any other value falls back to recency there. */}
                  <option value="most_recent">{t("agentDetail.recallMostRecent", "Most Recent")}</option>
                  <option value="most_accessed">{t("agentDetail.recallMostAccessed", "Most Accessed")}</option>
                  {recallOrderUnknown && (
                    <option value={cfg.recallOrder}>
                      {t("agentDetail.storedValueUnknown", "{{value}} (not a known value)", { value: cfg.recallOrder })}
                    </option>
                  )}
                </select>
                {recallOrderUnknown && (
                  <p id="memory-recall-order-unknown" className="mt-1 text-[10px] text-warn-700 dark:text-warn-400" data-testid="memory-recall-order-unknown">
                    {t(
                      "agentDetail.recallOrderUnknownHint",
                      "The stored recall order is not one {{productName}} knows, so it recalls the most recent entries. Pick one of the two orders.",
                    )}
                  </p>
                )}
              </div>
            </div>

            {/* Guardrails: only the memory tools enforce them */}
            {enabled && (
            <div className="space-y-2 border-t border-teal-500/20 pt-3">
              <h4 className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                {t("agentDetail.guardrails", "Write Guardrails")}
              </h4>
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.maxKeyLength", "Max Key Length")}</label>
                  <DraftNumberInput disabled={disabled} value={guardrails.maxKeyLength ?? 100} onCommit={(v) => patchGuardrails({ maxKeyLength: v })} fallback={100} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                </div>
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.maxValueLength", "Max Value Length")}</label>
                  <DraftNumberInput disabled={disabled} value={guardrails.maxValueLength ?? 1000} onCommit={(v) => patchGuardrails({ maxValueLength: v })} fallback={1000} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                </div>
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.maxWritesPerTurn", "Max Writes/Turn")}</label>
                  <DraftNumberInput disabled={disabled} value={guardrails.maxWritesPerTurn ?? 10} onCommit={(v) => patchGuardrails({ maxWritesPerTurn: v })} fallback={10} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                </div>
              </div>
              <MemoryWriteAccessFields
                guardrails={guardrails}
                defaultVisibility={cfg.defaultVisibility ?? "self"}
                onChange={patchGuardrails}
                disabled={disabled}
              />
            </div>
            )}

            {/* Dream Consolidation */}
            <div className="space-y-2 border-t border-teal-500/20 pt-3">
              <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="checkbox"
                  data-testid="dream-enabled"
                  checked={dream.enabled ?? false}
                  onChange={() => patchDream({ enabled: !(dream.enabled ?? false) })}
                  disabled={disabled}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                />
                <Moon className="h-3.5 w-3.5 text-indigo-400" />
                {t("agentDetail.dreamConsolidation", "Dream Consolidation")}
              </label>
              <p className="text-[10px] text-muted-foreground ps-5">
                {t("agentDetail.dreamDesc", "Background LLM job that resolves contradictions, prunes stale entries, and optionally summarizes interactions.")}
              </p>

              {/* A refused value stays on screen: it still blocks the save. */}
              {(dream.enabled || invalid) && (
                <div className="space-y-3 ps-5">
                  <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
                    <div>
                      <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.dreamSchedule", "Schedule (cron)")}</label>
                      <DraftInput disabled={disabled} type="text" value={dream.schedule ?? "0 3 * * *"} onCommit={(v) => patchDream({ schedule: v })} placeholder="0 3 * * *" className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground font-mono focus:outline-none focus:ring-1 focus:ring-ring" />
                    </div>
                    <div>
                      <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.dreamLlmProvider", "LLM Provider")}</label>
                      <DraftInput disabled={disabled} type="text" value={dream.llmProvider ?? "anthropic"} onCommit={(v) => patchDream({ llmProvider: v })} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                    </div>
                    <div>
                      <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.dreamLlmModel", "LLM Model")}</label>
                      <DraftInput disabled={disabled} type="text" data-testid="dream-model" value={dream.llmModel ?? "claude-sonnet-4-6"} onCommit={(v) => patchDream({ llmModel: v })} placeholder="claude-sonnet-4-6" className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground font-mono focus:outline-none focus:ring-1 focus:ring-ring" />
                    </div>
                  </div>
                  <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
                    <div>
                      <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.dreamMaxCost", "Max Cost/Run ($)")}</label>
                      <DraftNumberInput disabled={disabled} value={dream.maxCostPerRun ?? 0.5} onCommit={(v) => patchDream({ maxCostPerRun: v })} fallback={0.5} step={0.01} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                    </div>
                    <div>
                      <label className="mb-0.5 block text-[10px] text-muted-foreground">{t("agentDetail.dreamPruneDays", "Prune After (days)")}</label>
                      <DraftNumberInput disabled={disabled} value={dream.pruneStaleAfterDays ?? 90} onCommit={(v) => patchDream({ pruneStaleAfterDays: v })} fallback={90} className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
                    </div>
                  </div>
                  <DreamScheduleNote />
                  <div className="flex flex-wrap gap-4">
                    <label className="inline-flex items-center gap-1.5 text-xs text-foreground">
                      <input disabled={disabled} type="checkbox" checked={dream.detectContradictions ?? true} onChange={(e) => patchDream({ detectContradictions: e.target.checked })} className="h-3.5 w-3.5 rounded border-input accent-primary" />
                      {t("agentDetail.detectContradictions", "Detect contradictions")}
                    </label>
                    <label className="inline-flex items-center gap-1.5 text-xs text-foreground">
                      <input disabled={disabled} type="checkbox" data-testid="dream-summarize" checked={dream.summarizeInteractions ?? false} onChange={(e) => patchDream({ summarizeInteractions: e.target.checked })} className="h-3.5 w-3.5 rounded border-input accent-primary" />
                      {t("agentDetail.summarizeInteractions", "Summarize interactions")}
                    </label>
                  </div>
                  <DreamDetailFields dream={dream} onChange={patchDream} disabled={disabled} />
                </div>
              )}
            </div>
          </div>
        )}
      </div>
    </EditorSection>
  );
});

// ─── Memory Policy ──────────────────────────────────────────────────────────

export const MemoryPolicySection = memo(function MemoryPolicySection({
  agent,
  onChange,
  disabled = false,
  modified = false,
}: AgentSectionProps) {
  const { t } = useTranslation();

  const policy = agent.memoryPolicy ?? {};
  const swd = policy.strictWriteDiscipline ?? {};
  const enabled = swd.enabled ?? false;

  function patchSwd(updates: Record<string, unknown>) {
    onChange({
      ...agent,
      memoryPolicy: {
        ...policy,
        strictWriteDiscipline: { ...swd, ...updates },
      },
    });
  }

  return (
    <EditorSection
      label={t("agentDetail.memoryPolicy", "Memory Policy")}
      icon={ShieldBan}
      accent="text-rose-500"
      variant="card"
      modified={modified}
      defaultOpen={enabled}
    >
      <div className="space-y-3" data-testid="memory-policy-section">
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t("agentDetail.memoryPolicyDesc", "Strict Write Discipline governs what happens when property updates fail during a conversation step. Choose how the engine handles partially committed data.")}
        </p>

        <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={enabled}
            onChange={() => patchSwd({ enabled: !enabled })}
            disabled={disabled}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="swd-enable"
          />
          <ShieldBan className="h-3.5 w-3.5 text-rose-500" />
          {t("agentDetail.enableSwd", "Enable Strict Write Discipline")}
        </label>

        {enabled && (
          <div className="space-y-3 rounded-lg border border-rose-500/20 bg-rose-500/5 p-3">
            <div>
              <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                {t("agentDetail.onFailure", "On Failure Strategy")}
              </label>
              <select
                value={swd.onFailure ?? "digest"}
                onChange={(e) => patchSwd({ onFailure: e.target.value })}
                disabled={disabled}
                className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                data-testid="swd-on-failure"
              >
                <option value="digest">{t("agentDetail.onFailureDigest", "Digest — rollback changes, report summary to LLM")}</option>
                <option value="exclude_all">{t("agentDetail.onFailureExclude", "Exclude All — silently drop all property updates")}</option>
                <option value="keep_all">{t("agentDetail.onFailureKeep", "Keep All — keep changes and log warning")}</option>
              </select>
            </div>
          </div>
        )}
      </div>
    </EditorSection>
  );
});

// ─── Limits ─────────────────────────────────────────────────────────────────

/**
 * Spend limits for one conversation. A section of its own rather than a field in
 * an existing one: it bounds the whole agent, whatever the memory, session or
 * approval settings are.
 */
export const LimitsSection = memo(function LimitsSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
}: AgentSectionProps & {
  /**
   * Told whether the amount in the box is unusable. An invalid amount is never
   * written to the draft, so a clear that came just before it would otherwise
   * stay in the draft and be saved while the field shows an error — the page
   * refuses to save while this is true.
   */
  onValidityChange?: (invalid: boolean) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const hintId = `${id}-hint`;
  const ceiling = agent.maxCostPerConversationUsd;

  // The field edits its own text so an empty box stays empty (= unlimited) and a
  // half-typed "-" survives; the draft only ever receives a valid value.
  const [text, setText] = useState(() => (ceiling === undefined ? "" : String(ceiling)));
  // A number input reports half-typed text ("-", "1e") as "" — which would read
  // as "unlimited" while the box still shows the "-" — so it is tracked apart.
  const [badInput, setBadInput] = useState(false);
  const parsed = badInput ? { ok: false as const } : parseCostCeiling(text);
  const invalid = !parsed.ok;
  useEffect(() => {
    onValidityChange?.(invalid);
    return () => onValidityChange?.(false);
  }, [invalid, onValidityChange]);
  useEffect(() => {
    // Follow the draft when it changes underneath (Discard, a save, a version switch).
    setText((prev) => {
      const p = parseCostCeiling(prev);
      if (p.ok && p.value === ceiling) return prev;
      setBadInput(false);
      return ceiling === undefined ? "" : String(ceiling);
    });
  }, [ceiling]);

  function commit(next: string, bad: boolean) {
    setText(next);
    setBadInput(bad);
    const p = bad ? ({ ok: false } as const) : parseCostCeiling(next);
    if (!p.ok) return;
    // Only write the field when it is set: an unset ceiling means unlimited, and
    // a stored `null` or -1 would say something the author never typed.
    const { maxCostPerConversationUsd: _unset, ...rest } = agent;
    void _unset;
    onChange(p.value === undefined ? rest : { ...rest, maxCostPerConversationUsd: p.value });
  }

  return (
    <EditorSection
      label={t("agentDetail.limits", "Limits")}
      icon={Gauge}
      accent="text-sky-500"
      variant="card"
      modified={modified}
      defaultOpen={ceiling !== undefined}
    >
      <div className="space-y-3" data-testid="limits-section">
        <p className="text-[10px] leading-relaxed text-muted-foreground">
          {t(
            "agentDetail.limitsDesc",
            "Caps what a single conversation with this agent may spend. Once the cap is reached the agent stops calling its model and serves its fallback answer.",
          )}
        </p>
        <div>
          <label htmlFor={id} className="mb-1 block text-xs font-medium text-foreground">
            {t("agentDetail.maxCostPerConversation", "Max cost per conversation (USD)")}
          </label>
          <div className="flex items-center gap-2">
            <span className="text-xs text-muted-foreground" aria-hidden="true">$</span>
            <input
              id={id}
              type="number"
              inputMode="decimal"
              min={0}
              step={0.01}
              value={text}
              placeholder={t("agentDetail.unlimited", "Unlimited")}
              disabled={disabled}
              onChange={(e) => commit(e.target.value, e.target.validity?.badInput === true)}
              aria-invalid={!parsed.ok || undefined}
              aria-describedby={hintId}
              className="h-8 w-32 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60 aria-invalid:border-destructive"
              data-testid="max-cost-per-conversation"
            />
          </div>
          {parsed.ok ? (
            <p id={hintId} className="mt-1 text-[10px] text-muted-foreground">
              {t("agentDetail.maxCostHint", "Empty = unlimited. 0 = no priced spend at all.")}
            </p>
          ) : (
            <p id={hintId} className="mt-1 text-[10px] text-destructive" data-testid="max-cost-per-conversation-invalid">
              {t("agentDetail.maxCostInvalid", "Enter an amount of 0 or more, or leave empty for unlimited.")}
            </p>
          )}
        </div>
        <p className="rounded-lg border border-border bg-muted/30 px-3 py-2 text-[10px] leading-relaxed text-muted-foreground">
          {t(
            "agentDetail.maxCostPricedOnly",
            "Only priced models count toward this cap. A model with no input/output price in its LLM configuration adds $0, but is still stopped once other spend has reached the cap.",
          )}
        </p>
      </div>
    </EditorSection>
  );
});

// ─── Self-continuation ──────────────────────────────────────────────────────

/**
 * `maxContinuations` and `continuationInput`: how many turns one conversation
 * may start itself with the reserved `CONTINUE_CONVERSATION` action, and the
 * literal input those turns get. A section of its own beside Limits: it is a
 * bound on the whole agent, and its count is validated apart from the cost box.
 */
export const ContinuationSection = memo(function ContinuationSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
}: AgentSectionProps & {
  /** Told whether the count in the box is unusable; the page refuses to save while it is. */
  onValidityChange?: (invalid: boolean) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const hintId = `${id}-hint`;
  const inputId = `${id}-input`;
  const max = agent.maxContinuations;

  const [text, setText] = useState(() => (max === undefined ? "" : String(max)));
  // A number input reports half-typed text ("5e", "-") as "" — which would read as
  // "off" and silently drop the field while the box still shows the text — so it
  // is tracked apart, as in LimitsSection.
  const [badInput, setBadInput] = useState(false);
  const parsed = badInput ? { ok: false as const } : parseMaxContinuations(text);
  const invalid = !parsed.ok;
  useEffect(() => {
    onValidityChange?.(invalid);
    return () => onValidityChange?.(false);
  }, [invalid, onValidityChange]);
  useEffect(() => {
    // Follow the draft when it changes underneath (Discard, a save, a version switch).
    setText((prev) => {
      const p = parseMaxContinuations(prev);
      if (p.ok && p.value === max) return prev;
      setBadInput(false);
      return max === undefined ? "" : String(max);
    });
  }, [max]);

  function commitMax(next: string, bad: boolean) {
    setText(next);
    setBadInput(bad);
    const p = bad ? ({ ok: false } as const) : parseMaxContinuations(next);
    if (!p.ok) return;
    // Off is the field being absent, never a stored 0 the author did not type.
    const { maxContinuations: _unset, ...rest } = agent;
    void _unset;
    onChange(p.value === undefined ? rest : { ...rest, maxContinuations: p.value });
  }

  function commitInput(next: string) {
    const value = next.slice(0, MAX_CONTINUATION_INPUT_LENGTH);
    const { continuationInput: _unset, ...rest } = agent;
    void _unset;
    onChange(value === "" ? rest : { ...rest, continuationInput: value });
  }

  return (
    <EditorSection
      label={t("agentDetail.continuation", "Self-continuation")}
      icon={Repeat}
      accent="text-sky-500"
      variant="card"
      modified={modified}
      defaultOpen={max !== undefined}
    >
      <div className="space-y-3" data-testid="continuation-section">
        <p className="text-[10px] leading-relaxed text-muted-foreground">
          {t(
            "agentDetail.continuationDesc",
            "Lets a behavior rule start the next turn of the same conversation with the reserved CONTINUE_CONVERSATION action, without user input — a long job runs as many ordinary turns. Each continuation runs under the turn deadline, and the cost cap above bounds all of them together.",
          )}
        </p>
        <div>
          <label htmlFor={id} className="mb-1 block text-xs font-medium text-foreground">
            {t("agentDetail.maxContinuations", "Max continuations per conversation")}
          </label>
          <input
            id={id}
            type="number"
            inputMode="numeric"
            min={0}
            max={MAX_CONTINUATIONS}
            step={1}
            value={text}
            placeholder={t("agentDetail.continuationOff", "Off")}
            disabled={disabled}
            onChange={(e) => commitMax(e.target.value, e.target.validity?.badInput === true)}
            aria-invalid={invalid || undefined}
            aria-describedby={hintId}
            className="h-8 w-32 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60 aria-invalid:border-destructive"
            data-testid="max-continuations"
          />
          {parsed.ok ? (
            <p id={hintId} className="mt-1 text-[10px] text-muted-foreground">
              {t("agentDetail.maxContinuationsHint", "Empty or 0 = off. Counted over the whole conversation.")}
            </p>
          ) : (
            <p id={hintId} className="mt-1 text-[10px] text-destructive" data-testid="max-continuations-invalid">
              {t("agentDetail.maxContinuationsInvalid", "Enter a whole number from 0 to {{max}}, or leave empty for off.", {
                max: MAX_CONTINUATIONS,
              })}
            </p>
          )}
        </div>
        <div>
          <label htmlFor={inputId} className="mb-1 block text-xs font-medium text-foreground">
            {t("agentDetail.continuationInput", "Continuation input")}
          </label>
          <input
            id={inputId}
            type="text"
            value={agent.continuationInput ?? ""}
            maxLength={MAX_CONTINUATION_INPUT_LENGTH}
            placeholder={t("agentDetail.continuationInputPlaceholder", "Empty input")}
            disabled={disabled}
            onChange={(e) => commitInput(e.target.value)}
            className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
            data-testid="continuation-input"
          />
          <p className="mt-1 text-[10px] text-muted-foreground">
            {t(
              "agentDetail.continuationInputHint",
              "The user input of every continuation turn, used as written — not a template. A continuation turn can read its number from {context.selfContinuation.number}.",
            )}
          </p>
        </div>
      </div>
    </EditorSection>
  );
});

// ─── Session Management ────────────────────────────────────────────────────

const SNAPSHOT_TRIGGERS = ["before_tool", "before_action"] as const;

export const HitlConfigSection = memo(function HitlConfigSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
  onTimeoutValidityChange,
  onToolApprovalsValidityChange,
}: AgentSectionProps & {
  /**
   * Told whether the recipients box holds a list that cannot be saved. An
   * invalid list is never written to the draft, so an earlier valid edit would
   * otherwise stay in the draft and be saved while the field shows an error —
   * the page refuses to save while this is true.
   */
  onValidityChange?: (invalid: boolean) => void;
  /**
   * Told whether the approval-timeout box holds text that cannot be saved.
   * Under a finite policy an invalid timeout is never written to the draft
   * either, so a save would store the previous (or the seeded) timeout while
   * the field shows the typed one in red; the page refuses to save meanwhile.
   */
  onTimeoutValidityChange?: (invalid: boolean) => void;
  /**
   * Told whether the tool-approvals editor holds a value that cannot be saved
   * (its timeout has the same shape: an invalid one never reaches the draft).
   */
  onToolApprovalsValidityChange?: (invalid: boolean) => void;
}) {
  const { t } = useTranslation();
  const recipientsId = useId();

  const hitl: AgentHitlConfig = agent.hitlConfig ?? {};
  // Review and oversight have their own section and work without these settings.
  // Switched on next to them, but nothing chosen yet, the config alone does not show it.
  const [switchedOn, setSwitchedOn] = useState(false);
  const enabled = !!agent.hitlConfig && (switchedOn || hasPauseSettings(agent.hitlConfig));

  function patchHitl(updates: Partial<AgentHitlConfig>) {
    onChange({ ...agent, hitlConfig: { ...hitl, ...updates } });
  }

  function setEnabled(on: boolean) {
    setSwitchedOn(on);
    if (on) {
      onChange({
        ...agent,
        hitlConfig: { timeoutPolicy: "WAIT_INDEFINITELY", approvalTimeout: null, ...hitl },
      });
    } else {
      const next = { ...agent };
      const kept = withoutPauseSettings(agent.hitlConfig);
      if (kept) next.hitlConfig = kept;
      else delete next.hitlConfig;
      onChange(next);
    }
  }

  const finite = requiresApprovalTimeout(hitl.timeoutPolicy);
  // Local text so the red border / invalid hint reflect what the user is
  // TYPING — a controlled input bound to the draft can't, since an invalid
  // finite-policy timeout is deliberately never written into it.
  const [timeoutDraft, setTimeoutDraft] = useState(hitl.approvalTimeout ?? "");
  // Resync to the draft's value when it changes OR when the field is re-shown
  // after a policy toggle, so stale typed text can't linger.
  useEffect(() => setTimeoutDraft(hitl.approvalTimeout ?? ""), [hitl.approvalTimeout, finite]);
  const invalid = finite && (!timeoutDraft.trim() || !isValidIsoDuration(timeoutDraft.trim()));

  // Email notifications (hitlConfig.notify.email). Same rule as the timeout: an
  // unsavable recipients list never enters the draft (the backend answers 400),
  // the field shows what is typed and says what is wrong.
  const savedRecipients = hitl.notify?.email?.recipients ?? [];
  const [notifyOn, setNotifyOn] = useState(savedRecipients.length > 0);
  const [recipientsDraft, setRecipientsDraft] = useState(savedRecipients.join(", "));
  const savedRecipientsKey = savedRecipients.join(",");
  // Set when the USER switches notifications off: the stored list is then empty
  // on purpose, and the typed list is kept so switching back on (before saving)
  // restores it instead of coming back empty.
  const switchedOffByUser = useRef(false);
  useEffect(() => {
    if (savedRecipientsKey) switchedOffByUser.current = false;
    // Resync only when the stored list differs from what the draft says — a
    // commit of the user's own typing must not reformat the field under them.
    if (!(switchedOffByUser.current && !savedRecipientsKey)) {
      setRecipientsDraft((draft) =>
        parseNotifyRecipients(draft).recipients.join(",") === savedRecipientsKey
          ? draft
          : savedRecipientsKey.split(",").filter(Boolean).join(", "),
      );
    }
    if (savedRecipientsKey) setNotifyOn(true);
  }, [savedRecipientsKey]);
  const parsedRecipients = parseNotifyRecipients(recipientsDraft);

  function commitRecipients(draft: string) {
    setRecipientsDraft(draft);
    const parsed = parseNotifyRecipients(draft);
    if (parsed.error) return;
    if (parsed.recipients.join(",") !== savedRecipientsKey) {
      patchHitl({ notify: mergeNotify(hitl.notify, { email: { recipients: parsed.recipients } }) });
    }
  }

  function setNotify(on: boolean) {
    setNotifyOn(on);
    if (!on) {
      switchedOffByUser.current = true;
      patchHitl({ notify: mergeNotify(hitl.notify, { email: null }) });
      return;
    }
    const parsed = parseNotifyRecipients(recipientsDraft);
    if (!parsed.error) patchHitl({ notify: mergeNotify(hitl.notify, { email: { recipients: parsed.recipients } }) });
  }

  function recipientsProblem(): string | null {
    const position = (parsedRecipients.index ?? 0) + 1;
    switch (parsedRecipients.error) {
      case "empty":
        return t("agentDetail.hitlNotifyEmpty", "Add at least one address, or switch email notifications off.");
      case "tooMany":
        return t("agentDetail.hitlNotifyTooMany", "At most {{max}} addresses — use a distribution list for more.", {
          max: MAX_NOTIFY_RECIPIENTS,
        });
      case "invalid":
        return t("agentDetail.hitlNotifyInvalid", "Entry {{position}} is not a plain address like name@example.com.", { position });
      case "duplicate":
        return t("agentDetail.hitlNotifyDuplicate", "Entry {{position}} repeats an earlier address.", { position });
      default:
        return null;
    }
  }
  // Only a field the user can see can block the save: switching HITL off hides
  // the recipients (and drops hitlConfig), whatever notifyOn last said.
  const recipientsError = enabled && notifyOn ? recipientsProblem() : null;
  const recipientsInvalid = recipientsError !== null;
  // Same rule for the approval-context blocks: an unsavable block would only be
  // refused by the backend, so the page withholds the save while one is shown.
  const contextInvalid = enabled && approvalContextHasErrors(hitl.approvalContext, "agent");
  // The Slack integration name: an unsavable one is never written either.
  const [slackInvalidState, setSlackInvalid] = useState(false);
  const slackInvalid = enabled && slackInvalidState;
  // The unsavable name being typed, kept here so collapsing the section does not lose it.
  const [slackDraft, setSlackDraft] = useState<string | null>(null);
  useEffect(() => {
    if (!enabled) setSlackDraft(null);
  }, [enabled]);
  useEffect(() => {
    onValidityChange?.(recipientsInvalid || contextInvalid || slackInvalid);
    return () => onValidityChange?.(false);
  }, [recipientsInvalid, contextInvalid, slackInvalid, onValidityChange]);
  // Only while the field is on screen: with HITL off there is no timeout.
  const timeoutInvalid = enabled && invalid;
  useEffect(() => {
    onTimeoutValidityChange?.(timeoutInvalid);
    return () => onTimeoutValidityChange?.(false);
  }, [timeoutInvalid, onTimeoutValidityChange]);

  return (
    <EditorSection
      label={t("agentDetail.hitlConfig", "Human-in-the-Loop")}
      icon={Hand}
      accent="text-warn-500"
      variant="card"
      modified={modified}
      defaultOpen={enabled}
      toggleTestId="hitl-config-toggle"
    >
      <div className="space-y-4" data-testid="hitl-config-section">
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t(
            "agentDetail.hitlConfigDesc",
            "When this agent pauses a conversation for human approval, these settings control how long to wait and what happens if no decision is made in time.",
          )}
        </p>

        <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={enabled}
            onChange={() => setEnabled(!enabled)}
            disabled={disabled}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="hitl-config-enabled"
          />
          {t("agentDetail.hitlEnable", "Configure human-approval timeouts")}
        </label>
        {/* Next to review or oversight, all-default pause settings are stored like none at all. */}
        {enabled && !hasPauseSettings(agent.hitlConfig) && (
          <p className="text-[10px] text-warn-700 dark:text-warn-400" data-testid="hitl-defaults-not-stored">
            {t(
              "agentDetail.hitlDefaultsNotStored",
              "While these settings all hold the server defaults (wait indefinitely, skip on rejection), nothing extra is stored for them, and this switch reads off again once saved.",
            )}
          </p>
        )}

        {enabled && (
          <div className="space-y-3 ps-5">
            {/* Designer-supplied approval reason — shown to approvers in the
                pending-approvals queue and approval-status ("what am I approving?"). */}
            <div>
              <label className="mb-1 block text-[10px] text-muted-foreground">
                {t("agentDetail.hitlPauseReason", "Approval reason (shown to approvers)")}
              </label>
              <DraftInput
                disabled={disabled}
                type="text"
                value={hitl.pauseReason ?? ""}
                onCommit={(v) => patchHitl({ pauseReason: v.trim() ? v : null })}
                maxLength={MAX_PAUSE_REASON_LENGTH}
                placeholder={t("agentDetail.hitlPauseReasonPlaceholder", "e.g. Deletion requires manager sign-off")}
                className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="hitl-pause-reason"
              />
            </div>

            <div>
              <label className="mb-1 block text-[10px] text-muted-foreground">
                {t("agentDetail.hitlTimeoutPolicy", "If no decision in time")}
              </label>
              <select
                value={hitl.timeoutPolicy ?? "WAIT_INDEFINITELY"}
                onChange={(e) => {
                  const policy = e.target.value as AgentHitlConfig["timeoutPolicy"];
                  const updates: Partial<AgentHitlConfig> = { timeoutPolicy: policy };
                  // A finite policy REQUIRES a positive approvalTimeout or the
                  // backend rejects the save (400). Seed a sensible default in the
                  // same patch so switching policy never persists an invalid config.
                  if (
                    requiresApprovalTimeout(policy) &&
                    !(hitl.approvalTimeout && isValidIsoDuration(hitl.approvalTimeout))
                  ) {
                    updates.approvalTimeout = "PT15M";
                  }
                  patchHitl(updates);
                }}
                disabled={disabled}
                className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="hitl-timeout-policy"
              >
                <option value="WAIT_INDEFINITELY">{t("hitl.timeoutWaitIndefinitely", "Wait Indefinitely")}</option>
                <option value="AUTO_APPROVE">{t("hitl.timeoutAutoApprove", "Auto-Approve")}</option>
                <option value="AUTO_REJECT">{t("hitl.timeoutAutoReject", "Auto-Reject")}</option>
                <option value="ABORT">{t("hitl.timeoutAbort", "Abort")}</option>
              </select>
            </div>

            {finite && (
              <div>
                <label className="mb-1 block text-[10px] text-muted-foreground">
                  {t("agentDetail.hitlApprovalTimeout", "Approval timeout (ISO-8601)")}
                </label>
                <input
                  disabled={disabled}
                  type="text"
                  value={timeoutDraft}
                  onChange={(e) => {
                    setTimeoutDraft(e.target.value);
                    const next = e.target.value.trim() || null;
                    // Never put an invalid finite-policy timeout into the draft
                    // (the backend refuses it with a 400); the field shows the
                    // typed value and a red border via `invalid` instead.
                    if (finite && !(next && isValidIsoDuration(next))) return;
                    if (next !== (hitl.approvalTimeout ?? null)) patchHitl({ approvalTimeout: next });
                  }}
                  placeholder="PT15M"
                  className={`h-8 w-full rounded-md border bg-background px-2 text-xs font-mono text-foreground focus:outline-none focus:ring-1 focus:ring-ring ${invalid ? "border-destructive" : "border-input"}`}
                  data-testid="hitl-approval-timeout"
                />
                <p className={`mt-1 text-[10px] ${invalid ? "text-destructive" : "text-muted-foreground"}`}>
                  {invalid
                    ? t("agentDetail.hitlTimeoutInvalid", "A finite policy needs a positive ISO-8601 duration, e.g. PT15M.")
                    : t("agentDetail.hitlTimeoutHint", "e.g. PT30S, PT15M, PT2H.")}
                </p>
              </div>
            )}

            {/* onRejection (E2) — what a rejection with a note does on a rule pause. */}
            <div>
              <label htmlFor="hitl-on-rejection" className="mb-1 block text-[10px] text-muted-foreground">
                {t("agentDetail.hitlOnRejection", "When a reviewer rejects")}
              </label>
              <select
                id="hitl-on-rejection"
                value={hitl.onRejection ?? "SKIP"}
                onChange={(e) => {
                  const onRejection = e.target.value as HitlRejectionAction;
                  // SKIP is the default: store nothing rather than the default, and
                  // drop the bound that only REVISE reads.
                  patchHitl(
                    onRejection === "REVISE"
                      ? { onRejection, maxRevisionsPerTurn: hitl.maxRevisionsPerTurn ?? DEFAULT_MAX_REVISIONS_PER_TURN }
                      : { onRejection: null, maxRevisionsPerTurn: null },
                  );
                }}
                disabled={disabled}
                className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="hitl-on-rejection"
              >
                <option value="SKIP">{t("agentDetail.hitlOnRejectionSkip", "Skip the rest of the turn and show the note")}</option>
                <option value="REVISE">{t("agentDetail.hitlOnRejectionRevise", "Have the model revise its answer with the note")}</option>
              </select>
              <p className="mt-1 text-[10px] text-muted-foreground">
                {t(
                  "agentDetail.hitlOnRejectionHint",
                  "Revise applies to a rule pause after the model answered, and only to a rejection with a note. Rejected tool calls already go back to the model with the note.",
                )}
              </p>
            </div>

            {hitl.onRejection === "REVISE" && (
              <div>
                <label htmlFor="hitl-max-revisions" className="mb-1 block text-[10px] text-muted-foreground">
                  {t("agentDetail.hitlMaxRevisions", "Revisions per turn")}
                </label>
                <input
                  id="hitl-max-revisions"
                  type="number"
                  min={MIN_REVISIONS_PER_TURN}
                  max={MAX_REVISIONS_PER_TURN}
                  step={1}
                  value={hitl.maxRevisionsPerTurn ?? DEFAULT_MAX_REVISIONS_PER_TURN}
                  onChange={(e) => {
                    // min/max bound the spinner, not a pasted value: clamp to what
                    // the backend accepts so the save cannot be refused.
                    const v = e.currentTarget.valueAsNumber;
                    if (!Number.isFinite(v)) return;
                    patchHitl({
                      maxRevisionsPerTurn: Math.min(MAX_REVISIONS_PER_TURN, Math.max(MIN_REVISIONS_PER_TURN, Math.trunc(v))),
                    });
                  }}
                  disabled={disabled}
                  className="h-8 w-24 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  data-testid="hitl-max-revisions"
                />
              </div>
            )}

            <ApprovalContextEditor
              value={hitl.approvalContext}
              scope="agent"
              disabled={disabled}
              onChange={(approvalContext) => patchHitl({ approvalContext })}
            />

            {/* Tool-level approval gating (surface 3) — pause when the model
                invokes a matching tool, before it executes. */}
            <div className="border-t border-border pt-3">
              <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="checkbox"
                  checked={!!hitl.toolApprovals}
                  onChange={(e) => patchHitl({ toolApprovals: e.target.checked ? {} : null })}
                  disabled={disabled}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                  data-testid="hitl-tool-enabled"
                />
                {t("agentDetail.toolApprovalsEnable", "Gate specific tool calls for approval")}
              </label>
              {hitl.toolApprovals && (
                <div className="mt-3">
                  <ToolApprovalsEditor
                    value={hitl.toolApprovals}
                    disabled={disabled}
                    agentTimeoutPolicy={hitl.timeoutPolicy}
                    onValidityChange={enabled ? onToolApprovalsValidityChange : undefined}
                    onChange={(u) =>
                      patchHitl({
                        toolApprovals: { ...(hitl.toolApprovals as ToolApprovalsConfig), ...u },
                      })
                    }
                  />
                </div>
              )}
            </div>

            {/* Email notifications — sent through the deployment's system mailer.
                The mail links to the Approvals page and decides nothing. */}
            <div className="border-t border-border pt-3">
              <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="checkbox"
                  checked={notifyOn}
                  onChange={(e) => setNotify(e.target.checked)}
                  disabled={disabled}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                  data-testid="hitl-notify-email-enabled"
                />
                {t("agentDetail.hitlNotifyEnable", "Email people when this agent waits for approval")}
              </label>
              {notifyOn && (
                <div className="mt-3">
                  <label htmlFor={recipientsId} className="mb-1 block text-[10px] text-muted-foreground">
                    {t("agentDetail.hitlNotifyRecipients", "Recipients (comma or one per line)")}
                  </label>
                  <textarea
                    id={recipientsId}
                    value={recipientsDraft}
                    onChange={(e) => commitRecipients(e.target.value)}
                    disabled={disabled}
                    rows={2}
                    placeholder={t("agentDetail.hitlNotifyPlaceholder", "approvers@example.com, ops-lead@example.com")}
                    className={`w-full rounded-md border bg-background px-2 py-1 text-xs font-mono text-foreground focus:outline-none focus:ring-1 focus:ring-ring ${recipientsError ? "border-destructive" : "border-input"}`}
                    data-testid="hitl-notify-email-recipients"
                  />
                  <p
                    className={`mt-1 text-[10px] leading-relaxed ${recipientsError ? "text-destructive" : "text-muted-foreground"}`}
                    data-testid="hitl-notify-email-hint"
                  >
                    {recipientsError ??
                      t(
                        "agentDetail.hitlNotifyHint",
                        "One email per pause, sent through this deployment's system mailer (eddi.mail.smtp.*, set by the operator), only to domains the operator allows. It links to the Approvals page and cannot approve anything. It carries no user messages or agent replies; for a tool-call pause it lists the pending tools with their arguments redacted and shortened.",
                      )}
                  </p>
                </div>
              )}
            </div>

            {/* Slack approval card for pauses no Slack thread started. */}
            <div className="border-t border-border pt-3">
              <SlackNotifyField
                value={hitl.notify?.slack?.integration ?? null}
                onChange={(integration) =>
                  patchHitl({ notify: mergeNotify(hitl.notify, { slack: integration ? { integration } : null }) })
                }
                onInvalidChange={setSlackInvalid}
                restoreDraft={slackDraft}
                onDraftChange={setSlackDraft}
                disabled={disabled}
                subject="agent"
              />
            </div>
          </div>
        )}
      </div>
    </EditorSection>
  );
});

export const SessionManagementSection = memo(function SessionManagementSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
}: AgentSectionProps) {
  const { t } = useTranslation();

  const sm = agent.sessionManagement ?? {};
  const snap = sm.autoSnapshot ?? {};

  function patchSm(updates: Record<string, unknown>) {
    onChange({
      ...agent,
      sessionManagement: { ...sm, ...updates },
    });
  }

  function patchSnap(updates: Record<string, unknown>) {
    patchSm({ autoSnapshot: { ...snap, ...updates } });
  }

  return (
    <EditorSection
      label={t("agentDetail.sessionManagement", "Session Management")}
      icon={Fingerprint}
      accent="text-teal-500"
      variant="card"
      modified={modified}
      defaultOpen={snap.enabled ?? false}
    >
      <div className="space-y-4" data-testid="session-management-section">
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t(
            "agentDetail.sessionManagementDesc",
            "Memory checkpoints capture conversation state before risky operations, enabling clean rollback on failure."
          )}
        </p>

        {/* Auto-Snapshot */}
        <div className="space-y-3">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
            <input
              type="checkbox"
              checked={snap.enabled ?? false}
              onChange={() => patchSnap({ enabled: !(snap.enabled ?? false) })}
              disabled={disabled}
              className="h-3.5 w-3.5 rounded border-input accent-primary"
              data-testid="auto-snapshot-enabled"
            />
            {t("agentDetail.autoSnapshotEnable", "Enable automatic checkpoints")}
          </label>

          {snap.enabled && (
            <div className="space-y-3 ps-5">
              {/* Trigger events */}
              <div>
                <label className="mb-1.5 block text-[10px] text-muted-foreground">
                  {t("agentDetail.triggerOn", "Trigger On")}
                </label>
                <div className="flex flex-wrap gap-2">
                  {SNAPSHOT_TRIGGERS.map((trigger) => {
                    const active = (snap.triggerOn ?? []).includes(trigger);
                    return (
                      <button
                        key={trigger}
                        type="button"
                        onClick={() => {
                          const current = snap.triggerOn ?? [];
                          const next = active
                            ? current.filter((v) => v !== trigger)
                            : [...current, trigger];
                          patchSnap({ triggerOn: next.length > 0 ? next : undefined });
                        }}
                        disabled={disabled}
                        className={`inline-flex items-center gap-1 rounded-md border px-2.5 py-1 text-[10px] font-medium transition-colors ${
                          active
                            ? "border-primary bg-primary/10 text-primary"
                            : "border-border text-muted-foreground hover:text-foreground hover:border-foreground/30"
                        }`}
                      >
                        {trigger === "before_tool"
                          ? t("agentDetail.triggerBeforeTool", "Before tool execution")
                          : t("agentDetail.triggerBeforeAction", "Before action")}
                      </button>
                    );
                  })}
                </div>
              </div>

              {/* Max checkpoints */}
              <div className="flex items-center gap-2">
                <label className="text-xs text-foreground whitespace-nowrap">
                  {t("agentDetail.maxCheckpoints", "Max Checkpoints")}
                </label>
                <DraftNumberInput
                  disabled={disabled}
                  value={sm.maxCheckpointsPerConversation ?? 10}
                  onCommit={(v) => patchSm({ maxCheckpointsPerConversation: v })}
                  min={1}
                  max={100}
                  className="h-7 w-20 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
                <span className="text-[10px] text-muted-foreground">
                  {t("agentDetail.maxCheckpointsHint", "per conversation")}
                </span>
              </div>
            </div>
          )}
        </div>

        {/* Forking (not yet wired) */}
        <div className="border-t border-border pt-3 space-y-2">
          <label
            className="inline-flex items-center gap-2 text-xs font-medium text-muted-foreground cursor-not-allowed"
            title={t("agentDetail.forkingDisabledTooltip", "Available in a future release")}
          >
            <input
              type="checkbox"
              checked={sm.forkingEnabled ?? false}
              disabled
              className="h-3.5 w-3.5 rounded border-input accent-primary opacity-50"
              data-testid="forking-enabled"
            />
            {t("agentDetail.forkingEnabled", "Session Forking")}
            <span className="text-[9px] font-normal text-muted-foreground/70">
              ({t("agentDetail.comingSoon", "coming soon")})
            </span>
          </label>
          <p className="text-[10px] text-muted-foreground ps-5">
            {t(
              "agentDetail.forkingNote",
              "Session forking endpoint (POST /v6/conversations/:id/fork) is not yet available."
            )}
          </p>
        </div>
      </div>
    </EditorSection>
  );
});

// ─── Channel Connectors ────────────────────────────────────────────────────

/** Webhook URL for Slack Events API — same endpoint for all agents. */
function useWebhookUrl() {
  return typeof window !== "undefined"
    ? `${window.location.origin}/integrations/slack/events`
    : "";
}

/** Collapsible setup guide shown at the top of the channels section. */
function SlackSetupGuide() {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const webhookUrl = useWebhookUrl();
  const [copied, setCopied] = useState(false);

  function copyUrl() {
    navigator.clipboard.writeText(webhookUrl).then(() => {
      setCopied(true);
      toast.success(t("agentDetail.slackWebhookCopied", "Webhook URL copied"));
      setTimeout(() => setCopied(false), 2000);
    }).catch(() => {
      toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
    });
  }

  return (
    <div className="rounded-lg border border-indigo-500/20 bg-indigo-500/5">
      <button
        type="button"
        onClick={() => setOpen(!open)}
        className="flex w-full items-center gap-2 px-4 py-2.5 text-start"
      >
        <Lightbulb className="h-4 w-4 text-indigo-500 shrink-0" />
        <span className="flex-1 text-xs font-semibold text-indigo-600 dark:text-indigo-400">
          {t("agentDetail.slackSetupGuide", "Slack Setup Guide")}
        </span>
        <Cable className={`h-3.5 w-3.5 text-indigo-500/50 transition-transform ${open ? "rotate-180" : ""}`} />
      </button>

      {open && (
        <div className="space-y-4 border-t border-indigo-500/20 px-4 py-3">
          {/* Webhook URL */}
          <div>
            <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
              {t("agentDetail.slackWebhookUrl", "Webhook URL")}
            </label>
            <div className="flex items-center gap-1.5">
              <code className="flex-1 rounded-md border border-input bg-background px-2.5 py-1.5 font-mono text-xs text-foreground break-all">
                {webhookUrl}
              </code>
              <button
                type="button"
                onClick={copyUrl}
                className="shrink-0 rounded-md border border-input p-1.5 text-muted-foreground hover:bg-secondary hover:text-foreground transition-colors"
                title={t("common.copy", "Copy")}
              >
                {copied ? <Check className="h-3.5 w-3.5 text-emerald-500" /> : <Copy className="h-3.5 w-3.5" />}
              </button>
            </div>
          </div>

          {/* Steps */}
          <ol className="space-y-1.5 text-xs text-muted-foreground">
            <li className="flex items-start gap-2">
              <span className="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-indigo-500/10 text-[10px] font-bold text-indigo-500">1</span>
              {t("agentDetail.slackStep1", "Create a Slack App at api.slack.com/apps and install it to your workspace.")}
            </li>
            <li className="flex items-start gap-2">
              <span className="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-indigo-500/10 text-[10px] font-bold text-indigo-500">2</span>
              {t("agentDetail.slackStep2", "Copy the Bot Token (xoxb-…) and Signing Secret into the {{productName}} vault and configure channels below.")}
            </li>
            <li className="flex items-start gap-2">
              <span className="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-indigo-500/10 text-[10px] font-bold text-indigo-500">3</span>
              <span>
                {t("agentDetail.slackStep3", "Then enable Event Subscriptions in your Slack App, paste the Webhook URL above, and subscribe to:")}
                <code className="ms-1 rounded bg-muted px-1 py-0.5 font-mono text-[10px]">app_mention</code>,{" "}
                <code className="rounded bg-muted px-1 py-0.5 font-mono text-[10px]">message.im</code>
              </span>
            </li>
          </ol>

          <p className="text-[10px] text-muted-foreground/70 leading-relaxed">
            {t("agentDetail.slackSetupNote", "Important: Configure the channel below before enabling Event Subscriptions — Slack sends a URL verification challenge that requires the signing secret to be configured in {{productName}}.")}
          </p>

          {/* Required scopes */}
          <div>
            <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
              {t("agentDetail.slackRequiredScopes", "Required Bot Token Scopes")}
            </label>
            <div className="flex flex-wrap gap-1">
              {["app_mentions:read", "chat:write", "channels:history", "groups:history", "im:history", "mpim:history"].map((scope) => (
                <code key={scope} className="rounded bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                  {scope}
                </code>
              ))}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

/** Single Slack channel connector card. */
function SlackChannelCard({
  channel,
  index,
  onUpdate,
  onRemove,
  disabled,
}: {
  channel: ChannelConnector;
  index: number;
  onUpdate: (idx: number, config: Record<string, string>) => void;
  onRemove: (idx: number) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const cfg = useMemo(() => channel.config ?? {}, [channel.config]);

  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  const channelId = cfg.channelId ?? "";

  function setGroupId(v: string) {
    if (!v) {
      // Remove an empty groupId to keep the config clean
      // eslint-disable-next-line @typescript-eslint/no-unused-vars
      const { groupId: _discarded, ...rest } = cfg;
      onUpdate(index, rest);
    } else {
      onUpdate(index, { ...cfg, groupId: v });
    }
  }

  function handleSecretChange(key: "botToken" | "signingSecret", value: string) {
    onUpdate(index, { ...cfg, [key]: value });
  }

  const channelIdValid = !channelId || /^C[A-Z0-9]+$/.test(channelId);

  return (
    <div className="rounded-lg border border-border bg-background" data-testid={`slack-channel-${index}`}>
      {/* Card header */}
      <div className="flex items-center justify-between border-b border-border px-4 py-2.5">
        <div className="flex items-center gap-2">
          <Hash className="h-4 w-4 text-indigo-500" />
          <span className="text-xs font-semibold text-foreground">
            {t("agentDetail.slackChannel", "Slack Channel")}
          </span>
          {channelId && (
            <code className="rounded bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
              {channelId}
            </code>
          )}
        </div>
        <button
          type="button"
          onClick={() => setShowDeleteDialog(true)}
          disabled={disabled}
          className="rounded p-1 text-muted-foreground hover:bg-destructive/10 hover:text-destructive transition-colors disabled:opacity-50"
          title={t("agentDetail.removeChannel", "Remove channel")}
          data-testid={`remove-channel-${index}`}
        >
          <Trash2 className="h-3.5 w-3.5" />
        </button>
      </div>

      {/* Card body */}
      <div className="space-y-3 p-4">
        {/* Channel ID */}
        <div>
          <label className="mb-1 block text-[10px] font-medium text-muted-foreground">
            {t("agentDetail.channelId", "Channel ID")} <span className="text-destructive">*</span>
          </label>
          <input
            type="text"
            value={channelId}
            onChange={(e) => onUpdate(index, { ...cfg, channelId: e.target.value })}
            disabled={disabled}
            placeholder="C0123ABCDEF"
            className={`h-8 w-full rounded-md border bg-background px-2.5 font-mono text-xs text-foreground placeholder:text-muted-foreground/50 focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60 ${
              channelIdValid ? "border-input" : "border-warn-500"
            }`}
            data-testid={`channel-id-${index}`}
          />
          {!channelIdValid && (
            <p className="mt-0.5 text-[10px] text-warn-600 dark:text-warn-400">
              {t("agentDetail.channelIdHint", "Channel IDs start with C followed by uppercase alphanumeric characters")}
            </p>
          )}
        </div>

        {/* Bot Token */}
        <div>
          <label className="mb-1 block text-[10px] font-medium text-muted-foreground">
            {t("agentDetail.botToken", "Bot Token")} <span className="text-destructive">*</span>
          </label>
          <SecretKeyPicker
            value={cfg.botToken ?? ""}
            onChange={(v) => handleSecretChange("botToken", v)}
            readOnly={disabled}
            placeholder={t("agentDetail.botTokenPlaceholder", "xoxb-… or ${vault:slack-bot-token}")}
            usage="channel"
            testId={`bot-token-${index}`}
          />
          <p className="mt-0.5 text-[10px] text-muted-foreground/70">
            {t("agentDetail.botTokenHint", "Slack Bot User OAuth Token. Use a vault reference for security.")}
          </p>
        </div>

        {/* Signing Secret */}
        <div>
          <label className="mb-1 block text-[10px] font-medium text-muted-foreground">
            {t("agentDetail.signingSecret", "Signing Secret")} <span className="text-destructive">*</span>
          </label>
          <SecretKeyPicker
            value={cfg.signingSecret ?? ""}
            onChange={(v) => handleSecretChange("signingSecret", v)}
            readOnly={disabled}
            placeholder={t("agentDetail.signingSecretPlaceholder", "Hex string or ${vault:slack-signing-secret}")}
            usage="signing"
            testId={`signing-secret-${index}`}
          />
          <p className="mt-0.5 text-[10px] text-muted-foreground/70">
            {t("agentDetail.signingSecretHint", "From your Slack App's Basic Information page. Use a vault reference for security.")}
          </p>
        </div>

        {/* Group ID (optional) */}
        <div>
          <label className="mb-1 block text-[10px] font-medium text-muted-foreground">
            {t("agentDetail.groupIdOptional", "Group ID (optional)")}
          </label>
          <input
            type="text"
            value={cfg.groupId ?? ""}
            onChange={(e) => setGroupId(e.target.value)}
            disabled={disabled}
            placeholder={t("agentDetail.groupIdPlaceholder", "Multi-agent group config ID")}
            className="h-8 w-full rounded-md border border-input bg-background px-2.5 font-mono text-xs text-foreground placeholder:text-muted-foreground/50 focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
            data-testid={`group-id-${index}`}
          />
          <p className="mt-0.5 text-[10px] text-muted-foreground/70">
            {t("agentDetail.groupIdHint", "Set this to enable \"group: question\" multi-agent discussions from this Slack channel.")}
          </p>
        </div>
      </div>

      <AlertDialog
        open={showDeleteDialog}
        onOpenChange={setShowDeleteDialog}
        title={t("agentDetail.removeChannelConfirm", "Remove this Slack channel connector?")}
        description={t("agentDetail.removeChannelDesc", "This action will permanently disconnect this channel.")}
        confirmLabel={t("common.delete", "Delete")}
        cancelLabel={t("common.cancel", "Cancel")}
        onConfirm={() => {
          onRemove(index);
          setShowDeleteDialog(false);
        }}
        isPending={disabled}
      />
    </div>
  );
}

export const ChannelsSection = memo(function ChannelsSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
}: AgentSectionProps) {
  const { t } = useTranslation();

  const channels: ChannelConnector[] = agent.channels ?? [];
  const slackChannels = channels.filter((c) => c.type === "slack");
  const hasChannels = slackChannels.length > 0;

  function addSlackChannel() {
    const newChannel: ChannelConnector = {
      type: "slack",
      config: { channelId: "", botToken: "", signingSecret: "" },
    };
    onChange({ ...agent, channels: [...channels, newChannel] });
  }

  function updateChannel(idx: number, config: Record<string, string>) {
    // idx is relative to slackChannels — map back to the full channels array
    let slackIdx = 0;
    const updated = channels.map((c) => {
      if (c.type === "slack") {
        if (slackIdx === idx) {
          slackIdx++;
          return { ...c, config };
        }
        slackIdx++;
      }
      return c;
    });
    onChange({ ...agent, channels: updated });
  }

  function removeChannel(idx: number) {
    let slackIdx = 0;
    const updated = channels.filter((c) => {
      if (c.type === "slack") {
        if (slackIdx === idx) {
          slackIdx++;
          return false;
        }
        slackIdx++;
      }
      return true;
    });
    onChange({ ...agent, channels: updated });
  }

  return (
    <EditorSection
      label={t("agentDetail.channels", "Channel Connectors")}
      icon={Cable}
      accent="text-indigo-500"
      variant="card"
      modified={modified}
      defaultOpen={hasChannels}
    >
      <div className="space-y-4" data-testid="channels-section">
        {/* Setup guide */}
        <SlackSetupGuide />

        {/* Channel description */}
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t("agentDetail.channelsDesc", "Connect this agent to Slack channels. Each channel connector is independently configured with its own credentials, supporting multi-workspace setups.")}
        </p>

        {/* Empty state */}
        {!hasChannels && (
          <div className="flex flex-col items-center justify-center rounded-lg border border-dashed border-border py-8 text-center">
            <Cable className="h-8 w-8 text-muted-foreground/30" />
            <p className="mt-2 text-sm font-medium text-muted-foreground">
              {t("agentDetail.noChannels", "No channels configured")}
            </p>
            <p className="mt-0.5 max-w-xs text-xs text-muted-foreground/70">
              {t("agentDetail.noChannelsDesc", "Add a Slack channel to let users interact with this agent from Slack.")}
            </p>
          </div>
        )}

        {/* Channel cards */}
        {slackChannels.map((channel, idx) => (
          <SlackChannelCard
            key={`slack-chan-${idx}`}
            channel={channel}
            index={idx}
            onUpdate={updateChannel}
            onRemove={removeChannel}
            disabled={disabled}
          />
        ))}

        {/* Add channel button */}
        <button
          type="button"
          onClick={addSlackChannel}
          disabled={disabled}
          className="inline-flex w-full items-center justify-center gap-1.5 rounded-lg border border-dashed border-indigo-500/30 bg-indigo-500/5 px-4 py-2.5 text-xs font-medium text-indigo-600 transition-colors hover:bg-indigo-500/10 hover:border-indigo-500/50 disabled:opacity-50 dark:text-indigo-400"
          data-testid="add-slack-channel-btn"
        >
          <Plus className="h-3.5 w-3.5" />
          {t("agentDetail.addSlackChannel", "Add Slack Channel")}
        </button>
      </div>
    </EditorSection>
  );
});
