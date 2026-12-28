import { useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { AlertTriangle, Bot, Globe, Info, Loader2, Server, X } from "lucide-react";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Badge } from "@eddi/ui";
import { AgentPicker } from "@eddi/app-kit/components/shared/agent-picker";
import { ChipInput } from "@eddi/app-kit/components/shared/chip-input";
import { useAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { useQueryClient } from "@tanstack/react-query";
import {
  secretKeys,
  useSecretGrantImpact,
  useUpdateSecretGrant,
} from "@eddi/app-kit/hooks/use-secrets";
import {
  ALL_AGENTS,
  findSecret,
  grantConflictOf,
  hostsConflictOf,
  grantsAllAgents,
  validateAllowedHost,
  type AllowedHostProblem,
  type SecretMetadata,
} from "@eddi/app-kit/lib/api/secrets";
import { commitPending } from "@eddi/app-kit/lib/chip-values";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";

interface EditGrantDialogProps {
  /** The secret being edited; `null` closes the dialog. */
  secret: SecretMetadata | null;
  onClose: () => void;
}

/** How many agents to pull in just to put names on the IDs in the list. */
const NAME_LOOKUP_LIMIT = 200;

/** The same host allow-list: what it permits, whatever the order. */
function sameHosts(a: readonly string[], b: readonly string[]): boolean {
  const left = new Set(a);
  const right = new Set(b);
  return left.size === right.size && [...left].every((host) => right.has(host));
}

/** The entries of a stored host list that can be shown and saved again. */
function readableHosts(stored: readonly string[]): string[] {
  return stored.filter((host) => typeof host === "string");
}

/**
 * Edit which agents may use a vault secret — the `allowedAgents` grant.
 *
 * ## Why this is not the Add-Secret dialog with a different title
 *
 * Storing a secret needs its plaintext. Editing the grant must *not*: by the time
 * an operator needs to widen a grant the plaintext is gone, which is the entire
 * point of having vaulted it. Before the `/grant` endpoint existed the only way to
 * add one agent to a list was to re-`PUT` the whole secret, so an operator either
 * dug the value out of a backup, rotated the key, or — the path of least
 * resistance, and what actually happened — granted `["*"]` to everything and threw
 * away the only control limiting a secret's blast radius.
 *
 * ## Narrowing is the dangerous direction
 *
 * The grant is checked whenever a secret is resolved, not only when an agent is
 * deployed (EDDI #1179). So removing an agent cuts it off at its next turn that
 * needs the secret, and refuses its next deployment. The backend's dry run names
 * those agents and this dialog refuses to save until the operator has ticked that
 * they have seen them.
 */
export function EditGrantDialog({ secret, onClose }: EditGrantDialogProps) {
  const { t } = useTranslation();

  /* The fields live in a child so they mount only while the dialog is open. The
   * agent-name lookup and the impact dry run are queries; at this level they
   * would run on every visit to the secrets page, for a dialog nobody opened.
   * Keyed on the secret, so opening a different row starts from that row's grant
   * rather than from the previous one's — which is also why the child needs no
   * re-initialising effect. */
  return (
    <AccessibleDialog
      open={secret !== null}
      onClose={onClose}
      maxWidth="max-w-lg"
      testId="edit-grant-dialog"
      title={t("secrets.grantTitle", {
        key: secret?.keyName ?? "",
        defaultValue: `Who may use "${secret?.keyName ?? ""}"`,
      })}
    >
      {secret && (
        <GrantEditor
          key={`${secret.tenantId}/${secret.keyName}`}
          secret={secret}
          onClose={onClose}
        />
      )}
    </AccessibleDialog>
  );
}

/** The dialog's fields. Mounted only while the dialog is open. */
function GrantEditor({
  secret,
  onClose,
}: {
  secret: SecretMetadata;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();

  /* The grant this edit starts from, sent with the save as
   * `expectedAllowedAgents`: the backend then refuses (409) a save made over a
   * grant someone changed meanwhile, instead of putting back an agent they
   * revoked, or dropping one they appended. */
  const [baseline, setBaseline] = useState<string[]>(() => secret.allowedAgents);
  /* The grant as it is stored now, after a save was refused for being stale. */
  const [conflict, setConflict] = useState<string[] | null>(null);
  /* True when the refused grant write came after the host list was already
   * written (the backend writes the hosts first), so the conflict message must
   * not claim that nothing was saved. */
  const [conflictHostsSaved, setConflictHostsSaved] = useState(false);
  /* What the backend adds to that answer: the saved host list is missing from the audit ledger. */
  const [conflictWarning, setConflictWarning] = useState<string | null>(null);

  /* The two halves of one decision: the wildcard, or a specific list. Kept as
   * separate state rather than as `["*"]` inside the list so that switching to
   * "all agents" and back does not discard the list the operator just built. */
  const [allAgents, setAllAgents] = useState(() =>
    grantsAllAgents(secret.allowedAgents),
  );
  const [agents, setAgents] = useState<string[]>(() =>
    grantsAllAgents(secret.allowedAgents)
      ? []
      : secret.allowedAgents.filter((agent) => typeof agent === "string" && agent !== ALL_AGENTS),
  );
  const [description, setDescription] = useState(secret.description ?? "");
  /* Where the secret may be sent. Independent of the agent grant: an agent that
   * may use the key can still be configured to send it anywhere, which is what
   * this list stops. Empty means unrestricted, exactly as on the backend. */
  // As the edit started: a refetched row must not move it under the operator's edit.
  const [storedHosts, setStoredHosts] = useState<string[]>(() => secret.allowedHosts ?? []);
  // Old data can hold an entry that is not text (null). It is left out of what is
  // edited, so a save replaces it, and kept in what the save says it started from.
  const [hosts, setHosts] = useState<string[]>(() => readableHosts(storedHosts));
  /* The hosts as they are stored now, when a save that changes them found
   * them changed since the edit started (see `handleSave`). */
  const [hostConflict, setHostConflict] = useState<string[] | null>(null);
  const [checkingHosts, setCheckingHosts] = useState(false);
  /* Set once the operator cancels or the dialog unmounts, so a save still waiting
   * on the host check (below) does not write after the edit was abandoned. */
  const abandonedRef = useRef(false);
  useEffect(() => {
    abandonedRef.current = false;
    return () => {
      abandonedRef.current = true;
    };
  }, []);
  const [pendingHost, setPendingHost] = useState("");
  const [hostProblem, setHostProblem] = useState<AllowedHostProblem | null>(null);
  const hostErrorId = useId();
  const [hostsAcknowledgedFor, setHostsAcknowledgedFor] = useState<string | null>(null);
  const [anyHostChosen, setAnyHostChosen] = useState(false);
  /* What the operator acknowledged, not merely that they did: the impact it was
   * given for. A different answer — another agent turns up, or the check fails —
   * is a different decision and needs its own tick. */
  const [acknowledgedFor, setAcknowledgedFor] = useState<string | null>(null);

  const updateMut = useUpdateSecretGrant();

  /* Names for the IDs, so a warning reads "Support Bot" rather than
   * 0123456789abcdef01234567. Same query the picker uses, one page deeper. */
  const { data: rawAgents } = useAgentDescriptors(NAME_LOOKUP_LIMIT, 0, "");
  const nameById = useMemo(() => {
    const map = new Map<string, string>();
    for (const agent of groupAgentsByName(rawAgents ?? [])) {
      map.set(agent.id, agent.name);
    }
    return map;
  }, [rawAgents]);

  /**
   * The list that will actually be sent. Memoised so it is stable across renders
   * — it is a dependency of the save handler, and a fresh array on every
   * keystroke in the description field would rebuild that handler each time.
   */
  const proposed = useMemo(
    () => (allAgents ? [ALL_AGENTS] : agents),
    [allAgents, agents],
  );

  /* An empty specific list would be stored as the wildcard — the backend reads
   * "no entries" as "unrestricted" and always has. Refusing to send it is
   * clearer than silently turning "I removed everyone" into "I allowed
   * everyone". */
  const emptyList = !allAgents && agents.length === 0;

  const impactEnabled = !allAgents && !emptyList;
  const impact = useSecretGrantImpact({
    tenantId: secret.tenantId,
    keyName: secret.keyName,
    allowedAgents: proposed,
    enabled: impactEnabled,
  });
  /* "Not answered yet" and "could not answer" are not "nothing breaks". Treating
   * them as such let Save through while the dry run was still in flight, and
   * whenever it failed — the one moment the warning exists for. */
  const impactPending =
    impactEnabled && (impact.isPending || impact.isFetching);
  // A scan the backend could not finish counts as failed, not as "nothing
  // breaks": it answers 200 with a list that may be short.
  const impactIncomplete = impact.data?.agentsLosingAccessComplete === false;
  const impactFailed =
    impactEnabled && !impactPending && (impact.isError || impactIncomplete);
  const losingAccess = impactEnabled
    ? (impact.data?.agentsLosingAccess ?? [])
    : [];
  const needsAcknowledgement = losingAccess.length > 0 || impactFailed;
  /* What the tick was given for, so changing the grant takes it back.
   *
   * The successful branch keys on the agents that would lose access, which is
   * what the warning names — a different proposal that harms different agents
   * asks again. The failed branch has no such list, and keying it on the
   * literal "check-failed" meant every failed check shared one key: acknowledge
   * a failed check, change the grant, have the new check fail too, and the old
   * tick still counted, so Save went through on a proposal nobody had looked
   * at. It carries the proposal itself instead. */
  const impactKey = impactFailed
    ? `check-failed:${proposed.join(",")}`
    : losingAccess
        .map((a) => `${a.environment}/${a.agentId}/${a.agentVersion}`)
        .join(",");
  const acknowledged = acknowledgedFor === impactKey;

  const addAgent = useCallback((agentId: string) => {
    const trimmed = agentId.trim();
    if (!trimmed || trimmed === ALL_AGENTS) return;
    setAgents((current) =>
      current.includes(trimmed) ? current : [...current, trimmed],
    );
  }, []);

  const removeAgent = useCallback((agentId: string) => {
    setAgents((current) => current.filter((existing) => existing !== agentId));
  }, []);

  const label = (agentId: string) => nameById.get(agentId) ?? agentId;

  /* The list as it would be saved: the chips plus a valid host still in the box. */
  const draftHosts = useMemo(
    () =>
      pendingHost.trim() && validateAllowedHost(pendingHost) === null
        ? commitPending(hosts, pendingHost.toLowerCase())
        : hosts,
    [hosts, pendingHost],
  );
  /* Adding a first host or dropping a stored one can stop a deployed agent whose
   * configuration sends the key to a host no longer on the list — refused at
   * use, not at deployment, so the agent-impact dry run above cannot see it.
   * Widening an existing list, or lifting it, cannot break anything. The tick is
   * keyed on the list it was given for, like the agent acknowledgement. */
  const hostsTightened =
    draftHosts.length > 0 &&
    (storedHosts.length === 0 ||
      storedHosts.some((host) => !draftHosts.includes(host)));
  const hostsKey = draftHosts.join(",");
  const hostsAcknowledged = hostsAcknowledgedFor === hostsKey;
  /* Entries that cannot be read were left out. If that leaves nothing, saving
   * would lift the restriction, which has to be chosen, not inherited. The same
   * for a list changed outside EDDI: saving confirms an empty one. */
  const hostsLeftOut = readableHosts(storedHosts).length < storedHosts.length;
  const needsAnyHostChoice =
    (hostsLeftOut || secret.grantUnverified === true) && draftHosts.length === 0;

  const canSave =
    !emptyList &&
    !updateMut.isPending &&
    !impactPending &&
    (!needsAcknowledgement || acknowledged) &&
    (!hostsTightened || hostsAcknowledged) &&
    (!needsAnyHostChoice || anyHostChosen);

  const handleSave = useCallback(async () => {
    if (emptyList) return;
    // Text still in the box counts — a host typed and not yet committed must not
    // be dropped by a click on Save. Refused if it would not pass the backend.
    const pendingProblem = pendingHost.trim() ? validateAllowedHost(pendingHost) : null;
    if (pendingProblem) {
      setHostProblem(pendingProblem);
      return;
    }
    const finalHosts = commitPending(hosts, pendingHost.toLowerCase());
    const hostsChanged = !sameHosts(finalHosts, storedHosts);
    // A secret whose access awaits confirmation: this dialog shows both lists, so
    // saving sends both, and one save settles it. The backend confirms only the
    // lists a request carries.
    const sendHosts = hostsChanged || secret.grantUnverified === true;
    if (sendHosts) {
      // The backend checks the agent list (`expectedAllowedAgents`) but writes
      // the host list whenever it is sent, so the whole list built from what
      // the dialog opened with would put back a host another admin removed
      // meanwhile. Read what is stored now and stop if it moved.
      let current: SecretMetadata | null;
      setCheckingHosts(true);
      try {
        current = await findSecret(secret.tenantId, secret.keyName);
      } catch (err) {
        toast.error(getErrorMessage(err));
        return;
      } finally {
        setCheckingHosts(false);
      }
      // Cancelled (or closed) while the check was running: write nothing.
      if (abandonedRef.current) return;
      const currentHosts = current?.allowedHosts ?? [];
      if (current && !sameHosts(currentHosts, storedHosts)) {
        setHostConflict(currentHosts);
        void queryClient.invalidateQueries({ queryKey: secretKeys.list(secret.tenantId) });
        return;
      }
    }
    updateMut.mutate(
      {
        tenantId: secret.tenantId,
        keyName: secret.keyName,
        allowedAgents: proposed,
        // Only when the operator changed it. Always sending it rewrote a missing
        // description as "" — a write nobody asked for. An edit to "" still
        // clears it, which is why this compares rather than tests truthiness.
        description:
          description !== (secret.description ?? "") ? description : undefined,
        // Only when changed, like the description: the backend writes the list
        // whenever the field is present, and `[]` lifts the restriction.
        allowedHosts: sendHosts ? finalHosts : undefined,
        // The host write is conditional on the list this dialog started from, in
        // the write itself: the read above cannot see a change that lands after it.
        expectedAllowedHosts: sendHosts ? storedHosts : undefined,
        expectedAllowedAgents: baseline,
      },
      {
        onSuccess: (data) => {
          const saved = t("secrets.grantSaved", {
            key: secret.keyName,
            defaultValue: `Access updated for "${secret.keyName}"`,
          });
          if (data?.warning) {
            toast.warning(saved, { description: data.warning, duration: Infinity });
          } else {
            toast.success(saved);
          }
          onClose();
        },
        onError: (err) => {
          const movedHosts = hostsConflictOf(err);
          if (movedHosts) {
            // Nothing was written. Show the host list as it is stored now.
            setHostConflict(movedHosts);
            void queryClient.invalidateQueries({ queryKey: secretKeys.list(secret.tenantId) });
            return;
          }
          const stale = grantConflictOf(err);
          if (stale) {
            // The grant was not written. Show what it is now and let the
            // operator decide again from there, rather than retrying blindly.
            // The backend says whether the host list of the same request is
            // committed already. If it is, adopt it as the stored list so a retry
            // compares against what is really there; if not, the edit stays pending.
            setConflict(stale.allowedAgents);
            setConflictHostsSaved(stale.hostsWritten);
            setConflictWarning(stale.warning ?? null);
            if (stale.hostsWritten) {
              setStoredHosts(finalHosts);
              setHosts(finalHosts);
              setPendingHost("");
            }
            void queryClient.invalidateQueries({ queryKey: secretKeys.list(secret.tenantId) });
            return;
          }
          toast.error(getErrorMessage(err));
        },
      },
    );
  }, [secret, emptyList, proposed, description, hosts, pendingHost, storedHosts, updateMut, onClose, t, baseline, queryClient]);

  /** Start the host list again from what is stored now. */
  const startFromCurrentHosts = useCallback(() => {
    if (!hostConflict) return;
    setStoredHosts(hostConflict);
    setHosts(readableHosts(hostConflict));
    setAnyHostChosen(false);
    setPendingHost("");
    setHostProblem(null);
    setHostConflict(null);
  }, [hostConflict]);

  /** Start the edit again from the grant as it is stored now. */
  const startFromCurrent = useCallback(() => {
    if (!conflict) return;
    setBaseline(conflict);
    setAllAgents(grantsAllAgents(conflict));
    setAgents(grantsAllAgents(conflict) ? [] : conflict.filter((agent) => agent !== ALL_AGENTS));
    setConflict(null);
    setConflictHostsSaved(false);
    setConflictWarning(null);
  }, [conflict]);

  return (
    <div className="space-y-4 p-5">
      {/* No value is involved, so the key itself cannot be broken here. What it
            may reach can be — the warnings below say when. */}
      <div className="flex items-start gap-2 rounded-lg border border-border bg-muted/40 px-3 py-2">
        <Info
          className="mt-0.5 h-4 w-4 shrink-0 text-muted-foreground"
          aria-hidden="true"
        />
        <p className="text-xs text-muted-foreground">
          {t(
            "secrets.grantValueUntouched",
            "The secret value is not changed and does not need to be re-entered. Only who may use it, and where it may be sent, changes.",
          )}
        </p>
      </div>

      {/* Wildcard or a list. Two buttons rather than a checkbox because
            "all agents" is not a modifier of the list, it replaces it. */}
      <div
        role="radiogroup"
        aria-label={t("secrets.allowedAgents", "Allowed Agents")}
        className="grid grid-cols-2 gap-2"
        onKeyDown={(e) => {
          // Arrow keys move the selection, as in a native radio group; Home and
          // End go to the first and last option.
          const target =
            e.key === "Home"
              ? true
              : e.key === "End"
                ? false
                : ["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(
                      e.key,
                    )
                  ? !allAgents
                  : null;
          if (target !== null) {
            e.preventDefault();
            const next = target;
            setAllAgents(next);
            e.currentTarget
              .querySelector<HTMLElement>(
                next
                  ? '[data-testid="grant-mode-all"]'
                  : '[data-testid="grant-mode-specific"]',
              )
              ?.focus();
          }
        }}
      >
        <button
          type="button"
          role="radio"
          aria-checked={allAgents}
          tabIndex={allAgents ? 0 : -1}
          onClick={() => setAllAgents(true)}
          data-testid="grant-mode-all"
          className={`flex items-start gap-2 rounded-lg border px-3 py-2 text-start transition-colors ${
            allAgents
              ? "border-primary bg-primary/10"
              : "border-input hover:bg-secondary/50"
          }`}
        >
          <Globe className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
          <span className="text-xs font-medium">
            {t("secrets.allAgents", "All agents")}
          </span>
        </button>
        <button
          type="button"
          role="radio"
          aria-checked={!allAgents}
          tabIndex={allAgents ? -1 : 0}
          onClick={() => setAllAgents(false)}
          data-testid="grant-mode-specific"
          className={`flex items-start gap-2 rounded-lg border px-3 py-2 text-start transition-colors ${
            !allAgents
              ? "border-primary bg-primary/10"
              : "border-input hover:bg-secondary/50"
          }`}
        >
          <Bot className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
          <span className="text-xs font-medium">
            {t("secrets.grantOnlyTheseAgents", "Only these agents")}
          </span>
        </button>
      </div>

      {allAgents ? (
        <p className="text-xs text-muted-foreground">
          {t(
            "secrets.grantAllHint",
            "Every agent in this tenant may reference this secret. Narrow it to limit what a single leaked configuration can reach.",
          )}
        </p>
      ) : (
        <div className="space-y-2">
          {/* Chosen from a searchable list of existing agents rather than typed from
                memory — an ID typo here produces an agent that cannot deploy
                and a grant list nobody can read. */}
          <div className="flex items-stretch gap-2">
            <AgentPicker
              value=""
              onChange={addAgent}
              placeholder={t("secrets.grantAddAgent", "Add an agent")}
            />
          </div>

          {agents.length > 0 && (
            <div
              className="flex flex-wrap gap-1.5"
              data-testid="grant-agent-list"
            >
              {agents.map((agentId) => (
                <Badge
                  key={agentId}
                  variant="secondary"
                  className="gap-1 text-[11px]"
                  data-testid={`grant-agent-${agentId}`}
                >
                  <Bot className="h-3 w-3" aria-hidden="true" />
                  <span>{label(agentId)}</span>
                  <button
                    type="button"
                    onClick={() => removeAgent(agentId)}
                    className="rounded hover:text-destructive"
                    aria-label={t("common.removeItem", {
                      item: label(agentId),
                      defaultValue: "Remove {{item}}",
                    })}
                    data-testid={`grant-agent-remove-${agentId}`}
                  >
                    <X className="h-3 w-3" />
                  </button>
                </Badge>
              ))}
            </div>
          )}

          {emptyList && (
            <p
              role="alert"
              data-testid="grant-empty-error"
              className="flex items-start gap-1 text-[11px] text-destructive"
            >
              <AlertTriangle
                className="mt-0.5 h-3 w-3 shrink-0"
                aria-hidden="true"
              />
              <span>
                {t(
                  "secrets.grantEmptyError",
                  "Add at least one agent, or choose “All agents”. An empty list is not allowed.",
                )}
              </span>
            </p>
          )}
        </div>
      )}

      {/* The description rides along because it is the only other field on the
            secret that can be edited without its value. */}
      <div className="space-y-1.5">
        <label
          htmlFor="grant-description"
          className="text-xs font-medium text-foreground"
        >
          {t("secrets.descriptionLabel", "Description (optional)")}
        </label>
        <Input
          id="grant-description"
          value={description}
          onChange={(e) => setDescription(e.target.value)}
          placeholder={t(
            "secrets.descriptionPlaceholder",
            "e.g. OpenAI API key for production",
          )}
          data-testid="grant-description-input"
        />
      </div>

      {/* The destination allow-list. Edited here because, like the grant, it
            changes without the value. */}
      <div className="space-y-1.5" data-testid="grant-hosts">
        <span className="text-xs font-medium text-foreground">
          {t("secrets.allowedHosts", "Allowed destinations")}
        </span>
        <ChipInput
          values={hosts}
          onChange={(next) => setHosts(next.map((host) => host.toLowerCase()))}
          pending={pendingHost}
          onPendingChange={setPendingHost}
          validate={validateAllowedHost}
          onInvalid={(code) => setHostProblem(code as AllowedHostProblem | null)}
          placeholder="api.openai.com"
          inputLabel={t("secrets.allowedHostsAdd", "Add an allowed host")}
          itemIcon={Server}
          invalid={hostProblem !== null}
          errorId={hostErrorId}
          testId="grant-hosts-input"
          ltr
        />
        {hostProblem && (
          <p
            id={hostErrorId}
            role="alert"
            data-testid="grant-hosts-error"
            className="text-[11px] text-destructive"
          >
            {hostProblem === "scheme"
              ? t("secrets.allowedHostsScheme", "Enter the host only, without https:// or a path — e.g. api.openai.com or api.openai.com:443.")
              : t("secrets.allowedHostsShape", "Not a host or host:port. Wildcards are not supported.")}
          </p>
        )}
        <p className="text-xs text-muted-foreground" data-testid="grant-hosts-hint">
          {hosts.length === 0
            ? t("secrets.allowedHostsAny", "No restriction: an agent allowed to use this secret may send it to any host. Add hosts to refuse every other destination.")
            : t("secrets.allowedHostsHint", "A request, model, knowledge base or MCP/A2A server that would send this secret to any other host is refused. A host without a port matches every port.")}
        </p>
        {(hostsLeftOut || needsAnyHostChoice) && (
          <div className="space-y-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-xs text-warning">
            {hostsLeftOut && (
              <p data-testid="grant-hosts-left-out">
                {t(
                  "secrets.allowedHostsLeftOut",
                  "Some stored destinations could not be read and were left out. Add the hosts this secret may be sent to.",
                )}
              </p>
            )}
            {needsAnyHostChoice && (
              <label className="flex cursor-pointer items-start gap-2">
                <input
                  type="checkbox"
                  checked={anyHostChosen}
                  onChange={(e) => setAnyHostChosen(e.target.checked)}
                  className="mt-0.5"
                  data-testid="grant-hosts-any-chosen"
                />
                <span>{t("secrets.allowedHostsAnyChosen", "No restriction: this secret may be sent to any host.")}</span>
              </label>
            )}
          </div>
        )}
        {hostsTightened && (
          <div
            className="space-y-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2"
            data-testid="grant-hosts-tightened"
          >
            <p className="flex items-start gap-2 text-xs text-warning">
              <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
              <span>
                {t(
                  "secrets.allowedHostsTightened",
                  "This restricts where the secret may be sent. A deployed agent, knowledge base or MCP/A2A configuration that sends it to any other host stops working at its next call — this is not checked in advance.",
                )}
              </span>
            </p>
            <label className="flex items-start gap-2 ps-5 text-xs text-warning">
              <input
                type="checkbox"
                checked={hostsAcknowledged}
                onChange={(e) =>
                  setHostsAcknowledgedFor(e.target.checked ? hostsKey : null)
                }
                data-testid="grant-hosts-acknowledge"
                className="mt-0.5"
              />
              <span>
                {t(
                  "secrets.allowedHostsAcknowledge",
                  "I have checked that everything using this secret sends it only to these hosts.",
                )}
              </span>
            </label>
          </div>
        )}
      </div>

      {/* Always mounted: a live region that appears together with its text is
          not reliably announced. Only the content comes and goes. */}
      <p
        role="status"
        aria-live="polite"
        className="flex items-center gap-2 text-xs text-muted-foreground empty:hidden"
      >
        {impactPending && (
          <span
            data-testid="grant-checking-impact"
            className="flex items-center gap-2"
          >
            <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
            {t("secrets.grantCheckingImpact", "Checking deployed agents…")}
          </span>
        )}
      </p>

      {needsAcknowledgement && (
        <div
          data-testid="grant-losing-access-warning"
          className="space-y-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2"
        >
          <p
            role="alert"
            className="flex items-start gap-2 text-xs font-medium text-warning"
          >
            <AlertTriangle
              className="mt-0.5 h-4 w-4 shrink-0"
              aria-hidden="true"
            />
            <span>
              {/* Deliberately not an i18next plural: a count in parentheses
                    reads correctly in every locale without a per-language
                    plural-category matrix for one warning line. */}
              {impactFailed
                ? t(
                    "secrets.grantImpactFailed",
                    "Could not check which deployed agents use this secret, so any of them may lose access.",
                  )
                : t("secrets.grantLosingAccessTitle", {
                    count: losingAccess.length,
                    defaultValue:
                      "Deployed agents that use this secret and would lose access ({{count}})",
                  })}
            </span>
          </p>
          <ul className="space-y-1 ps-6 text-xs text-warning">
            {losingAccess.map((agent) => (
              <li
                key={`${agent.environment}-${agent.agentId}-${agent.agentVersion}`}
                data-testid={`grant-losing-${agent.agentId}`}
              >
                {label(agent.agentId)}
                <span className="ms-1 font-mono text-[10px] opacity-80">
                  {agent.environment}
                  {agent.agentVersion !== null
                    ? ` · v${agent.agentVersion}`
                    : ""}
                </span>
              </li>
            ))}
          </ul>
          <p className="ps-6 text-xs text-warning">
            {t(
              "secrets.grantLosingAccessBody",
              "In enforce mode (the default) they lose access — on this server at once, on other cluster nodes as the change reaches them — because the grant is checked whenever a secret is used, not only when an agent is deployed: their next turn that needs it fails, and so does their next deployment. In warn mode this is only logged.",
            )}
          </p>
          <label className="flex items-start gap-2 ps-6 text-xs text-warning">
            <input
              type="checkbox"
              checked={acknowledged}
              onChange={(e) =>
                setAcknowledgedFor(e.target.checked ? impactKey : null)
              }
              data-testid="grant-acknowledge"
              className="mt-0.5"
            />
            <span>
              {impactFailed
                ? t(
                    "secrets.grantAcknowledgeUnchecked",
                    "Save anyway without knowing which deployed agents this affects.",
                  )
                : t(
                    "secrets.grantAcknowledge",
                    "I understand that, with grant enforcement in enforce mode, these agents will not deploy again until they are added back or their configuration stops using this secret.",
                  )}
            </span>
          </label>
        </div>
      )}

      {conflict && (
        <div
          role="alert"
          className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs"
          data-testid="grant-conflict"
        >
          <p>
            {t(conflictHostsSaved ? "secrets.grantConflictHostsSaved" : "secrets.grantConflict", {
              agents: grantsAllAgents(conflict)
                ? t("secrets.grantConflictAllAgents", "every agent")
                : conflict.map(label).join(", "),
              defaultValue: conflictHostsSaved
                ? "Someone changed who may use this key since you opened it. The host list was saved, but the grant was not. It is now granted to: {{agents}}."
                : "Someone changed who may use this key since you opened it, so nothing was saved. It is now granted to: {{agents}}.",
            })}
          </p>
          {conflictWarning && <p data-testid="grant-conflict-warning">{conflictWarning}</p>}
          <Button variant="outline" size="sm" onClick={startFromCurrent} data-testid="grant-conflict-reload">
            {t("secrets.grantConflictReload", "Start again from the current grant")}
          </Button>
        </div>
      )}

      {hostConflict && (
        <div
          role="alert"
          className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs"
          data-testid="grant-hosts-conflict"
        >
          <p>
            {t("secrets.grantHostsConflict", {
              hosts: hostConflict.length ? hostConflict.map((host) => host ?? "?").join(", ") : t("secrets.grantHostsConflictAny", "any host"),
              defaultValue:
                "Someone changed where this key may be sent since you opened it, so nothing was saved. It may now be sent to: {{hosts}}.",
            })}
          </p>
          <Button variant="outline" size="sm" onClick={startFromCurrentHosts} data-testid="grant-hosts-conflict-reload">
            {t("secrets.grantHostsConflictReload", "Start again from the current hosts")}
          </Button>
        </div>
      )}

      <div className="flex justify-end gap-2 pt-1">
        <Button
          variant="ghost"
          onClick={() => {
            abandonedRef.current = true;
            onClose();
          }}
          data-testid="grant-cancel"
        >
          {t("common.cancel", "Cancel")}
        </Button>
        <Button
          variant="primary"
          onClick={() => void handleSave()}
          disabled={!canSave || conflict !== null || hostConflict !== null || checkingHosts}
          data-testid="grant-save"
        >
          {updateMut.isPending && (
            <Loader2 className="me-2 h-4 w-4 animate-spin" />
          )}
          {updateMut.isPending
            ? t("common.saving", "Saving...")
            : t("common.save", "Save")}
        </Button>
      </div>
    </div>
  );
}
