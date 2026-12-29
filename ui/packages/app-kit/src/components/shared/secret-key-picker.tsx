import { useState, useCallback, useMemo, useRef, useEffect, useId } from "react";
import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";
import { useTranslation } from "react-i18next";
import {
  KeyRound,
  Eye,
  EyeOff,
  AlertTriangle,
  Plus,
  Plug,
  X,
  Loader2,
  Search,
  ChevronDown,
  Lock,
} from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { useSecretKeys, useSecrets, useStoreSecret, useVaultHealth } from "../../hooks/use-secrets";
import { useCan, useHasRole } from "../../hooks/use-auth";
import { groupAgentsByName } from "../../hooks/use-agents";
import { getAgentDescriptors } from "../../lib/api/agents";
import { agentKeys } from "../../lib/query-keys";
import {
  SecretsError,
  VAULT_NOT_CONFIGURED,
  type SecretKeyUsage,
  SECRET_EXISTS,
  grantsAllAgents,
  ALL_AGENTS,
  allowedHostsMissing,
  hostFromUrl,
  newAllowedHostsDraft,
  resolveAllowedHostsDraft,
  type AllowedHostsDraft,
  type SecretKeyState,
} from "../../lib/api/secrets";
import { AllowedHostsField } from "../secrets/allowed-hosts-field";
import { SecretValueField } from "./secret-value-field";
import { toast } from "sonner";
import { createPortal } from "react-dom";
import {
  canonicalizeReference,
  hasConnectionPrefix,
  hasReferencePrefix,
  isSecretReference,
  isVaultScheme,
  parseConnectionReference,
  referenceLabel,
} from "../../lib/secret-reference";
import { ConnectionReferenceButton } from "./connection-reference-picker";
import { copyToClipboard } from "../../lib/copy-to-clipboard";

// ─── Types ───────────────────────────────────────────────────────────────────

interface SecretKeyPickerProps {
  /** Current value — plain text or `vault:<keyName>` */
  value: string;
  /** Callback when value changes */
  onChange: (value: string) => void;
  /** Whether the field is read-only */
  readOnly?: boolean;
  /** Vault tenant ID (default: "default") */
  tenantId?: string;
  /** Placeholder text for the plain-text input */
  placeholder?: string;
  /** data-testid attribute */
  testId?: string;
  /**
   * Forwarded to the control the user actually focuses, so a caller's
   * `<label htmlFor>` resolves. Without it the label pointed at nothing and
   * a required marker or error message was announced to nobody.
   */
  id?: string;
  /** Forwarded alongside `id`, so the field itself carries its error state. */
  "aria-invalid"?: boolean;
  /** Id(s) of the element(s) describing this field — typically its error text. */
  "aria-describedby"?: string;
  /**
   * Names the control directly, for a caller whose visible label belongs to a
   * composite group rather than to this one input (see `HeaderValueField`).
   */
  ariaLabel?: string;
  /**
   * Refuse a literal: the field may hold only a `${vault:…}` / `${vars:…}`
   * reference.
   *
   * Added for connections, whose backend rejects a plaintext secret in
   * `oauth.clientSecret` and `staticAuth.passwordRef` outright — a literal
   * there would sit outside the vault, outside export scrubbing and outside
   * deploy-time grant enforcement at once. Without this mode the picker
   * cheerfully accepts a pasted key and the failure arrives as a 400 on save,
   * naming a field the user can no longer see.
   *
   * Three things change, and nothing changes for callers that leave it off:
   *
   *  - the plain-text branch stops being a password box (there is no secret to
   *    mask — only a reference is admissible) and says so when the value is not
   *    one yet;
   *  - a pasted `vault:key` is normalised to the braced `${vault:key}` the
   *    backend's anchored pattern actually accepts. The unbraced spellings are
   *    recognised here for reading, and would have been saved verbatim and
   *    refused;
   *  - `${vars:…}` counts as a reference, because the backend accepts it.
   */
  referenceOnly?: boolean;
  /**
   * Offer `${connection:name}` beside the vault, from the deployment's
   * connection list.
   *
   * Opt-in per field, because the backend resolves a connection reference in
   * exactly three places — an httpcall header, an MCP server's `apiKey`, an
   * A2A agent's `apiKey` — and refuses it everywhere else a secret goes. A
   * picker that offered it in a language-model parameter would be offering a
   * value that fails at build time. Ignored in `referenceOnly` mode, where a
   * connection reference is never admissible.
   */
  connections?: boolean;
  /**
   * The agent this field belongs to, when the caller knows it. Opt-in: with it,
   * a restricted key this agent is not on gets a note saying the deploy will
   * ask for the grant (or, for a non-admin, that an administrator must). Without
   * it the picker still badges restricted keys, it just cannot say whether this
   * agent is one of the allowed ones.
   */
  agentId?: string;
  /**
   * What the key is for. A channel's credentials and signing secrets follow other
   * rules than an agent's keys, and so does a knowledge base. Only changes which
   * keys are locked for someone who does not manage the vault.
   */
  usage?: SecretKeyUsage;
  /**
   * The URL the secret in this field will be sent to, when the caller knows it
   * (an MCP server, an A2A agent, a model's base URL). Opt-in: its host
   * prefills the destination of a secret created from here, which a create must
   * name (`allowedHosts`). Without it the user types the host or picks "any
   * host".
   */
  destinationUrl?: string;
}

/** How many agents to pull in to put names on a grant's ids. Shared with the grant dialogs. */
const NAME_LOOKUP_LIMIT = 200;

/** A vault key as the picker lists it. */
interface PickerSecret {
  keyName: string;
  description: string | null;
  /** The grant; `["*"]` / empty / absent mean every agent. */
  allowedAgents?: string[];
  /**
   * Set for someone who does not manage the vault, when the key needs an
   * administrator first. They are not told the grant or the hosts, only this.
   */
  lock?: Exclude<SecretKeyState, "AVAILABLE">;
}

/** The restricted part of a grant, or null for a key every agent may use. */
function restrictedTo(secret: PickerSecret | undefined): string[] | null {
  if (!secret || grantsAllAgents(secret.allowedAgents)) return null;
  return secret.allowedAgents ?? null;
}

// ─── Helpers ─────────────────────────────────────────────────────────────────

/**
 * Whether a value is heading towards a reference — braced or not, finished or
 * not.
 *
 * Delegates to the shared grammar so the scheme list has exactly one owner;
 * before that, this component's copy was missing `vars` and refused a
 * reference the backend accepts.
 */
function isVaultRef(value: string): boolean {
  return hasReferencePrefix(value);
}

/**
 * Extract just the bare key name, stripping any tenant prefix.
 * `"openaiKey"` → `"openaiKey"`, `"myTenant/openaiKey"` → `"openaiKey"`.
 * Used to match against the vault key list (which stores bare key names).
 */
function bareKeyName(vaultKey: string): string {
  const slashIdx = vaultKey.indexOf("/");
  return slashIdx >= 0 ? vaultKey.slice(slashIdx + 1) : vaultKey;
}

/**
 * Extract the tenant portion from a vault key, if present.
 * `"myTenant/openaiKey"` → `"myTenant"`, `"openaiKey"` → `undefined`.
 */
function extractTenantFromKey(vaultKey: string): string | undefined {
  const slashIdx = vaultKey.indexOf("/");
  return slashIdx >= 0 ? vaultKey.slice(0, slashIdx) : undefined;
}

/** Whether `value` has the shape of a pasted credential rather than a reference or a placeholder. */
function looksLikeLiteral(value: string): boolean {
  const v = value.trim();
  if (v.length < 8 || /\s/.test(v)) return false;
  return !hasReferencePrefix(v) && !v.includes("${");
}

/** Create a vault reference string in the canonical `${vault:...}` format */
function toVaultRef(keyName: string): string {
  return `\${vault:${keyName}}`;
}

// ─── CreateSecretModal ───────────────────────────────────────────────────────

function CreateSecretModal({
  onClose,
  tenantId,
  agentId,
  initialHost,
  initialValue,
  onSuccess,
}: {
  onClose: () => void;
  tenantId: string;
  /** A literal the user already typed into the field, offered for vaulting. */
  initialValue?: string;
  /** The agent the new secret is granted to; absent, it is granted to every agent. */
  agentId?: string;
  /** Prefills the destination list; absent, it starts empty. */
  initialHost?: string;
  onSuccess: (keyName: string) => void;
}) {
  const { t } = useTranslation();
  const [newKeyName, setNewKeyName] = useState("");
  const [newValue, setNewValue] = useState(initialValue ?? "");
  const [newDescription, setNewDescription] = useState("");
  /* The name a create was refused for because it is already in the vault. */
  const [existingKey, setExistingKey] = useState<string | null>(null);
  /* Where the new secret may be sent — required on a create, see AllowedHostsField. */
  const [hosts, setHosts] = useState<AllowedHostsDraft>(() => newAllowedHostsDraft(initialHost));
  const storeMut = useStoreSecret();

  // Reset form state whenever the modal closes (security: clear secret value from memory)
  const resetForm = useCallback(() => {
    setNewKeyName("");
    setNewValue("");
    setNewDescription("");
    setExistingKey(null);
    setHosts(newAllowedHostsDraft(initialHost));
  }, [initialHost]);

  const handleClose = useCallback(() => {
    resetForm();
    onClose();
  }, [resetForm, onClose]);

  const handleCreate = () => {
    if (!newKeyName.trim() || !newValue.trim()) return;
    const savedKey = newKeyName.trim();
    const resolved = resolveAllowedHostsDraft(hosts);
    if ("problem" in resolved) {
      const problem = resolved.problem;
      if (problem !== "missing") setHosts((d) => ({ ...d, problem }));
      return;
    }
    setExistingKey(null);
    storeMut.mutate(
      {
        tenantId,
        keyName: savedKey,
        // Sent as typed: trimming changed the credential being stored.
        value: newValue,
        description: newDescription.trim() || undefined,
        // Granted to the agent this picker edits when it is known, otherwise to
        // every agent — said explicitly, because under grant-enforcement=enforce
        // the backend refuses a create that leaves the grant to a default.
        allowedAgents: agentId ? [agentId] : [ALL_AGENTS],
        // Required on a create for the same reason: hosts, or the explicit ["*"].
        allowedHosts: resolved.allowedHosts,
        // This dialog makes a NEW secret for the field it was opened from. The
        // store endpoint is an upsert, so typing an existing name here used to
        // replace that secret's value — and, on a backend before the
        // vault-key-safety fix, open it to every agent.
        createOnly: true,
      },
      {
        onSuccess: () => {
          toast.success(
            t("secrets.storeSuccess", {
              key: savedKey,
              defaultValue: `Secret "${savedKey}" stored`,
            })
          );
          resetForm();
          onSuccess(savedKey);
          onClose();
        },
        onError: (err) => {
          if (err instanceof SecretsError && err.code === SECRET_EXISTS) {
            setExistingKey(savedKey);
            return;
          }
          toast.error(err instanceof Error ? err.message : String(err));
        },
      }
    );
  };

  const modalContent = (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4"
      onClick={handleClose}
      onKeyDown={(e) => {
        // preventDefault marks it handled: this modal is portalled, but React
        // still bubbles the key to the dialog that hosts the picker, which
        // must not close as well.
        if (e.key === "Escape") {
          e.preventDefault();
          handleClose();
        }
      }}
    >
      <div
        className="w-full max-w-md rounded-xl border border-border bg-card p-6 shadow-2xl max-h-[calc(100dvh-2rem)] overflow-y-auto"
        onClick={(e) => e.stopPropagation()}
        role="dialog"
        aria-modal="true"
      >
        <div className="flex items-center justify-between">
          <h2 className="text-lg font-semibold text-foreground">
            {t("secrets.createTitle", "Add Secret")}
          </h2>
          <button
            type="button"
            onClick={handleClose}
            aria-label={t("common.close", "Close")}
            className="rounded-lg p-1.5 text-muted-foreground hover:bg-muted transition-colors"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="mt-4 space-y-4">
          <div>
            <label className="mb-1.5 block text-xs font-medium text-muted-foreground">
              {t("secrets.keyNameLabel", "Key Name")}
            </label>
            <input
              type="text"
              value={newKeyName}
              onChange={(e) => {
                setNewKeyName(e.target.value);
                setExistingKey(null);
              }}
              placeholder={t("secrets.keyNamePlaceholder", "e.g. openaiKey")}
              className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
              autoFocus
              autoComplete="off"
              aria-invalid={existingKey !== null}
              data-testid="create-secret-modal-key"
            />
            {existingKey !== null && (
              <p
                role="alert"
                className="mt-1.5 text-xs text-destructive"
                data-testid="create-secret-modal-exists"
              >
                {t("secrets.keyExistsPicker", {
                  key: existingKey,
                  defaultValue: `A secret named "${existingKey}" already exists. Pick it from the vault list, or choose another name.`,
                })}
              </p>
            )}
          </div>
          <div>
            <label className="mb-1.5 block text-xs font-medium text-muted-foreground">
              {t("secrets.valueLabel", "Secret Value")}
            </label>
            <SecretValueField
              value={newValue}
              onChange={setNewValue}
              placeholder={t("secrets.valuePlaceholder", "Enter secret value…")}
              ariaLabel={t("secrets.valueLabel", "Secret Value")}
              testId="create-secret-modal-value"
            />
          </div>
          <div>
            <label className="mb-1.5 block text-xs font-medium text-muted-foreground">
              {t("secrets.descriptionLabel", "Description (optional)")}
            </label>
            <input
              type="text"
              value={newDescription}
              onChange={(e) => setNewDescription(e.target.value)}
              className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
              autoComplete="off"
            />
          </div>
          <AllowedHostsField draft={hosts} onChange={setHosts} testId="create-secret-modal-hosts" />
          {!agentId && (
            <p className="text-[11px] text-muted-foreground" data-testid="create-secret-modal-all-agents">
              {t(
                "secretPicker.createAllAgents",
                "This field does not know which agent it belongs to, so the secret is created for every agent. Narrow it under Secrets afterwards.",
              )}
            </p>
          )}
        </div>

        <div className="mt-6 flex justify-end gap-2">
          <button
            onClick={handleClose}
            className="rounded-lg px-4 py-2 text-sm font-medium text-muted-foreground transition-colors hover:bg-muted"
          >
            {t("common.cancel", "Cancel")}
          </button>
          <button
            onClick={handleCreate}
            disabled={!newKeyName.trim() || !newValue.trim() || allowedHostsMissing(hosts) || storeMut.isPending}
            data-testid="create-secret-modal-submit"
            className="inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50"
          >
            {storeMut.isPending ? <Loader2 className="h-4 w-4 animate-spin" /> : null}
            {t("secrets.store", "Store Secret")}
          </button>
        </div>
      </div>
    </div>
  );

  return createPortal(modalContent, document.body);
}

// ─── RestrictedBadge ─────────────────────────────────────────────────────────

/**
 * "Restricted to N agents", on a key whose grant is narrowed. Its tooltip names
 * the agents. Nothing for a key every agent may use.
 *
 * Shown BEFORE anything is saved or deployed: a narrowed key only bites at
 * deploy time, and an agent that is not on the list is refused then.
 */
function RestrictedBadge({
  allowed,
  agentName,
  testId,
}: {
  allowed: string[] | null;
  agentName: (agentId: string) => string;
  testId: string;
}) {
  const { t } = useTranslation();
  if (!allowed) return null;
  const names = allowed.map(agentName).join(", ");
  return (
    <span
      className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-warning/15 px-1.5 py-px text-[10px] font-medium text-warning"
      title={t("secretPicker.restrictedTooltip", {
        agents: names,
        defaultValue: "Allowed for: {{agents}}",
      })}
      data-testid={testId}
    >
      <Lock className="h-2.5 w-2.5" aria-hidden="true" />
      {t("secretPicker.restricted", {
        count: allowed.length,
        defaultValue: "Restricted to {{count}} agents",
      })}
    </span>
  );
}

/**
 * What a locked key needs, with the request to send to an administrator. The
 * copied text names the key and the agent, and never carries a credential.
 *
 * Mounted while no locked key is picked too: a live region that appears together
 * with its text is often not announced.
 */
function LockedKeyNote({
  secret,
  agentId,
  usage,
  testId,
  copyingRef,
}: {
  secret?: PickerSecret;
  agentId?: string;
  usage: SecretKeyUsage;
  testId: string;
  /** Set while copying: the fallback for plain http moves the focus for a moment. */
  copyingRef: React.RefObject<boolean>;
}) {
  const { t } = useTranslation();
  /** The request that could not be copied, shown so it can be selected by hand. */
  const [failedRequest, setFailedRequest] = useState<string | null>(null);
  if (!secret?.lock) {
    // The same elements as below, so that React keeps the live region.
    return (
      <div>
        <div role="status" />
      </div>
    );
  }

  const key = secret.keyName;
  let reason: string;
  let request: string;
  if (secret.lock === "NO_HOST_LIMIT") {
    reason = t("secretPicker.lockedNoHostLimit", {
      key,
      defaultValue: '"{{key}}" could be sent to any server. An administrator has to limit its hosts first.',
    });
    request = t("secretPicker.requestHostLimit", {
      key,
      defaultValue: 'Please limit the hosts the vault key "{{key}}" may be sent to, so that I can use it.',
    });
  } else if (usage === "knowledge-base") {
    reason = t("secretPicker.lockedKnowledgeBase", {
      key,
      defaultValue: '"{{key}}" is reserved for certain agents. A knowledge base needs a key that every agent may use.',
    });
    request = t("secretPicker.requestKnowledgeBase", {
      key,
      defaultValue:
        'I need a vault key for a knowledge base. "{{key}}" is reserved for certain agents, but a knowledge base needs a key that every agent may use.',
    });
  } else {
    reason = t("secretPicker.lockedNotGranted", {
      key,
      defaultValue: '"{{key}}" is reserved for certain agents. Ask an administrator for access.',
    });
    request = agentId
      ? t("secretPicker.requestGrant", {
          key,
          agent: agentId,
          defaultValue: 'Please allow the agent {{agent}} to use the vault key "{{key}}".',
        })
      : t("secretPicker.requestGrantAnyAgent", {
          key,
          defaultValue: 'I would like to use the vault key "{{key}}" for an agent. Can you allow that?',
        });
  }

  const copy = async () => {
    copyingRef.current = true;
    const copied = await copyToClipboard(request);
    copyingRef.current = false;
    setFailedRequest(copied ? null : request);
    if (copied) toast.success(t("secretPicker.requestCopied", "Request copied"));
    else toast.error(t("secretPicker.requestCopyFailed", "Could not copy the request"));
  };
  return (
    <div className="border-t border-border bg-muted/40 px-3 py-2 text-xs [overflow-wrap:anywhere]" data-testid={testId}>
      <div role="status" className="text-foreground">
        {reason}
      </div>
      <button
        type="button"
        onClick={copy}
        className="mt-1.5 rounded-md border border-input px-2 py-1 font-medium text-foreground hover:bg-muted"
        data-testid={`${testId}-copy`}
      >
        {t("secretPicker.copyRequest", "Copy request for an administrator")}
      </button>
      {failedRequest === request && (
        <p className="mt-1.5 select-text text-muted-foreground" data-testid={`${testId}-request`}>
          {request}
        </p>
      )}
    </div>
  );
}

// ─── VaultPopup ──────────────────────────────────────────────────────────────

interface VaultPopupProps {
  /** The locked key the user last picked; its note explains what to ask for. */
  lockedSecret?: PickerSecret;
  agentId?: string;
  usage: SecretKeyUsage;
  copyingRef: React.RefObject<boolean>;
  /** Members can store keys of their own in a workspace. */
  ownKeysPossible: boolean;
  /** Some keys were left out of the list, so an empty one is not an empty vault. */
  incomplete: boolean;
  /**
   * The keys to show, already filtered — by the parent, which also owns
   * `highlightedIndex`.
   *
   * Passed in rather than filtered here again. Both sides used to apply the
   * same predicate to the same list independently, and `highlightedIndex` is
   * an index *into* that list: two copies of the filtering meant the number
   * and the array it indexes were derived in different places, which is what
   * let the keyboard handling drift apart from what was on screen.
   */
  filtered: PickerSecret[];
  /** Agent names for a grant's ids; ids are shown when a name is unknown. */
  agentName: (agentId: string) => string;
  secretsLoading: boolean;
  vaultAvailable: boolean;
  filter: string;
  onFilterChange: (v: string) => void;
  highlightedIndex: number;
  /** The parent's key handler — it owns the highlight, so it must see the keys. */
  onKeyDown: (e: React.KeyboardEvent) => void;
  onSelect: (keyName: string) => void;
  onCreate?: () => void;
  vaultError?: string;
  /** The popup's root, so the parent can tell focus moving INTO the popup from focus leaving the field. */
  popupRef: React.RefObject<HTMLDivElement | null>;
  /** Focus left an element inside the popup; the parent decides whether that left the field. */
  onFocusLeave: (e: React.FocusEvent) => void;
}

function VaultPopup({
  filtered,
  agentName,
  secretsLoading,
  vaultAvailable,
  filter,
  onFilterChange,
  highlightedIndex,
  onKeyDown,
  onSelect,
  onCreate,
  vaultError,
  popupRef,
  onFocusLeave,
  lockedSecret,
  agentId,
  usage,
  copyingRef,
  ownKeysPossible,
  incomplete,
}: VaultPopupProps) {
  const { t } = useTranslation();
  const filterRef = useRef<HTMLInputElement>(null);
  const listRef = useRef<HTMLDivElement>(null);

  /*
   * Ids for the listbox relationship, generated rather than spelled out.
   *
   * Keyed by position, not by key name: nothing validates a vault key name —
   * the create dialog only trims it — so a key called `my key` is reachable
   * from this very UI, and an id with a space in it is one that
   * `aria-activedescendant` can never resolve. A generated base also keeps
   * two pickers on the same page from claiming the same id.
   */
  const baseId = useId();
  const listId = `${baseId}-list`;
  const optionId = (index: number) => `${baseId}-option-${index}`;

  // Auto-focus the filter input on open
  useEffect(() => {
    // Small delay so the popup renders before focusing
    const timer = setTimeout(() => filterRef.current?.focus(), 50);
    return () => clearTimeout(timer);
  }, []);

  // Scroll highlighted item into view
  useEffect(() => {
    if (highlightedIndex < 0 || !listRef.current) return;
    const items = listRef.current.querySelectorAll("[data-vault-item]");
    const item = items[highlightedIndex];
    // Feature-detected because `scrollIntoView` is not implemented everywhere
    // — jsdom being the case that matters here. This line could not throw
    // while the arrows were being swallowed, since nothing ever moved the
    // highlight; making them work is what put it on a live path.
    if (typeof item?.scrollIntoView === "function") {
      item.scrollIntoView({ block: "nearest" });
    }
  }, [highlightedIndex]);

  return (
    <div
      ref={popupRef}
      onBlur={onFocusLeave}
      className="absolute inset-x-0 top-full z-50 mt-1 overflow-hidden rounded-lg border border-border bg-popover shadow-xl animate-in fade-in-0 zoom-in-95 slide-in-from-top-2 duration-150"
      /*
       * The parent's handler, not one of our own.
       *
       * Opening the popup moves focus into the filter input below, so the main
       * input's `onKeyDown` — which owns `highlightedIndex` — stops receiving
       * anything, and the popup is a sibling of that input rather than a child,
       * so nothing reaches it by bubbling either. What lived here instead
       * called `preventDefault()` on both arrows and left a comment saying the
       * parent would handle them. Nothing did: the arrows were swallowed, the
       * highlight never moved, and the list could only be used with a mouse.
       *
       * Scoped, because this container also sees every key bubbling from the
       * option buttons and the create button. Passing those to the parent
       * handler swallows their own Enter — it calls `preventDefault()` and then
       * acts on the *highlight* instead — so tabbing to "Create new secret" and
       * pressing Enter opened nothing and could select a key the user was not
       * on. Same defect as the one the cards had.
       *
       * Escape is the exception on purpose: it means "close this popup" from
       * anywhere inside it, including from a button.
       */
      onKeyDown={(e) => {
        if (e.key === "Escape") {
          onKeyDown(e);
          return;
        }
        // Navigation belongs to the combobox alone. That is also what
        // `aria-activedescendant` describes: a highlight that only means
        // anything while focus is in the filter.
        if (e.target !== filterRef.current) return;
        onKeyDown(e);
      }}
      data-testid="vault-popup"
    >
      {/* Search filter */}
      <div className="flex items-center gap-2 border-b border-border px-3 py-2">
        <Search className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
        <input
          ref={filterRef}
          type="text"
          value={filter}
          onChange={(e) => onFilterChange(e.target.value)}
          placeholder={t("secretPicker.filterPlaceholder", "Search vault keys…")}
          className="h-6 flex-1 border-none bg-transparent text-xs text-foreground placeholder:text-muted-foreground/60 focus:outline-none"
          autoComplete="off"
          /*
           * The highlight is a background colour, which is nothing at all to a
           * screen reader. `aria-activedescendant` is what makes the arrows
           * announce anything: focus stays in this input while the referenced
           * option is reported as the current one.
           */
          role="combobox"
          aria-expanded
          aria-controls={listId}
          aria-activedescendant={
            highlightedIndex >= 0 && highlightedIndex < filtered.length
              ? optionId(highlightedIndex)
              : undefined
          }
          data-testid="vault-popup-filter"
        />
      </div>

      {/* Key list */}
      <div
        ref={listRef}
        id={listId}
        role="listbox"
        className="max-h-48 overflow-y-auto"
      >
        {!vaultAvailable ? (
          <div className="flex items-center gap-2 px-3 py-3 text-xs text-muted-foreground">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-warn-500" />
            <span>
              {vaultError ||
                t(
                  "secretPicker.vaultDown",
                  "Vault is not configured — set up a secret provider in the {{productName}} backend",
                )}
            </span>
          </div>
        ) : secretsLoading ? (
          <div className="flex items-center justify-center gap-2 py-4 text-xs text-muted-foreground">
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
            {t("secretPicker.loading", "Loading keys…")}
          </div>
        ) : filtered.length === 0 ? (
          <div className="px-3 py-3 text-center text-xs text-muted-foreground">
            {filter.trim()
              ? t("secretPicker.noMatch", 'No keys matching "{{filter}}"', {
                  filter,
                })
              : incomplete
                ? t("secretPicker.noneAvailable", "No keys are shared with you yet. Ask an administrator.")
                : t("secretPicker.emptyVault", "No secrets stored yet")}
            {ownKeysPossible && !filter.trim() && (
              <span className="mt-1 block">
                {t("secretPicker.ownKeyHint", "You can also store a key of your own on the Workspaces page and enter its reference here.")}
              </span>
            )}
          </div>
        ) : (
          filtered.map((secret, idx) => (
            <button
              key={secret.keyName}
              type="button"
              data-vault-item
              id={optionId(idx)}
              role="option"
              aria-selected={idx === highlightedIndex}
              aria-disabled={secret.lock ? true : undefined}
              onClick={() => onSelect(secret.keyName)}
              className={`flex w-full items-start gap-2 px-3 py-2 text-start text-xs transition-colors ${
                idx === highlightedIndex
                  ? "bg-primary/10 text-foreground"
                  : "text-foreground hover:bg-secondary/50"
              }`}
              data-testid={`vault-key-${secret.keyName}`}
            >
              {secret.lock ? (
                <Lock className="mt-0.5 h-3 w-3 shrink-0 text-muted-foreground" aria-hidden="true" />
              ) : (
                <KeyRound className="mt-0.5 h-3 w-3 shrink-0 text-warn-500" />
              )}
              <div className="min-w-0 flex-1">
                <span className="block truncate font-mono font-medium" title={secret.keyName}>
                  {secret.keyName}
                </span>
                {secret.description && (
                  <span className="block truncate text-[10px] text-muted-foreground">
                    {secret.description}
                  </span>
                )}
                {secret.lock && (
                  <span className="block text-[10px] text-muted-foreground" data-testid={`vault-key-locked-${secret.keyName}`}>
                    {t("secretPicker.askAdmin", "Ask an administrator")}
                  </span>
                )}
              </div>
              <RestrictedBadge
                allowed={restrictedTo(secret)}
                agentName={agentName}
                testId={`vault-key-restricted-${secret.keyName}`}
              />
            </button>
          ))
        )}
      </div>

      <LockedKeyNote
        secret={lockedSecret}
        agentId={agentId}
        usage={usage}
        copyingRef={copyingRef}
        testId="vault-popup-locked"
      />

      {/* Create button — only for whoever may write to the vault */}
      {vaultAvailable && onCreate && (
        <div className="border-t border-border">
          <button
            type="button"
            onClick={onCreate}
            className="flex w-full items-center gap-2 px-3 py-2 text-xs text-muted-foreground transition-colors hover:bg-secondary/50 hover:text-foreground"
            data-testid="vault-popup-create"
          >
            <Plus className="h-3 w-3" />
            {t("secretPicker.createNew", "Create new secret")}
          </button>
        </div>
      )}
    </div>
  );
}

// ─── SecretKeyPicker (main component) ────────────────────────────────────────

/**
 * Unified combobox for API keys & vault secrets.
 *
 * - **Direct value**: password input with show/hide toggle
 * - **Vault reference**: amber chip showing the resolved key name
 * - **Vault picker popup**: searchable list of existing vault keys with descriptions,
 *   keyboard navigation, and inline secret creation
 *
 * When a vault key is selected → value becomes `${vault:<keyName>}`.
 * When a value starts with `vault:` or `${vault:` (or legacy `eddivault:`) → auto-shows vault chip.
 */
export function SecretKeyPicker({
  value,
  onChange,
  readOnly,
  tenantId = "default",
  placeholder,
  testId = "secret-key-picker",
  id,
  "aria-invalid": ariaInvalid,
  "aria-describedby": ariaDescribedBy,
  ariaLabel,
  referenceOnly = false,
  connections = false,
  agentId,
  usage = "agent",
  destinationUrl,
}: SecretKeyPickerProps) {
  const { t } = useTranslation();
  const offerConnections = connections && !referenceOnly;
  const isAdmin = useHasRole("eddi-admin");

  // UI state
  const [showPassword, setShowPassword] = useState(false);
  const [popupOpen, setPopupOpen] = useState(false);
  const [filter, setFilter] = useState("");
  const [highlightedIndex, setHighlightedIndex] = useState(-1);
  const [showCreateDialog, setShowCreateDialog] = useState(false);
  /**
   * The literal the user chose to keep as plain text. Bound to that value: a
   * different credential typed or loaded into the same picker is asked about again.
   */
  const [acceptedLiteral, setAcceptedLiteral] = useState<string | null>(null);
  const literalAccepted = acceptedLiteral !== null && acceptedLiteral === value;
  /** A typed literal handed to the create dialog, so the user does not retype it. */
  const [vaultifyValue, setVaultifyValue] = useState<string | undefined>(undefined);
  /**
   * The raw text last typed or pasted into this field. The value on screen
   * counts as "edited here" only while it still equals that — so a value the
   * parent swaps in (another channel loaded into the same page) is treated as
   * loaded again, not as something the operator just typed.
   */
  const [typedValue, setTypedValue] = useState<string | null>(null);

  // Refs
  const containerRef = useRef<HTMLDivElement>(null);
  const popupRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const copyingRef = useRef(false);
  /** Set by the create dialog's success path, so closing it does not re-normalise over the new key. */
  const createdFromDialogRef = useRef(false);

  // Vault data
  //
  // Two sources. Whoever manages the vault reads the store itself. Everyone else
  // gets key names with a state from a separate endpoint: asking the store
  // answered 403, and the picker then vanished without a word. A token without
  // any EDDI role is offered everything (see `rolesAreKnown`), so for that one
  // the store's own refusal decides.
  const mayManage = useCan("secrets.manage");
  const { data: vaultHealth } = useVaultHealth({ enabled: mayManage });
  const authorView = !mayManage || vaultHealth?.forbidden === true;
  const { data: secrets, isLoading: storeLoading } = useSecrets(tenantId, { enabled: !authorView });
  const {
    data: keyAnswer,
    isLoading: keysLoading,
    error: keysError,
  } = useSecretKeys(agentId, { enabled: authorView, usage });
  // A refusal drops the names; any other failed refresh keeps the list it had.
  const keysRefused = keyAnswer === null;
  const keyListing = keyAnswer ?? undefined;
  const keysFailed = keysRefused || (keysError !== null && !keyListing);
  const ownKeysPossible = authorView && keyListing?.workspacesEnforced === true;
  const secretsLoading = authorView ? keysLoading : storeLoading;

  const vaultAvailable = authorView ? !keysFailed : vaultHealth?.available !== false;
  /** The locked key last picked in the popup, whose note is showing. */
  const [lockedKey, setLockedKey] = useState<string | null>(null);
  const vaultError = vaultHealth?.reason || vaultHealth?.error;

  const secretList = useMemo(
    () =>
      (authorView
        ? (keyListing?.keys ?? []).map((k): PickerSecret => ({
            keyName: k.keyName,
            description: k.description ?? null,
            lock: k.state === "AVAILABLE" ? undefined : k.state,
          }))
        : (secrets ?? []).map((s): PickerSecret => ({
            keyName: s.keyName,
            description: s.description,
            allowedAgents: s.allowedAgents,
          }))
      ).sort((a, b) => a.keyName.localeCompare(b.keyName)),
    [authorView, keyListing, secrets],
  );

  const secretKeyNames = useMemo(
    () => new Set(secretList.map((s) => s.keyName)),
    [secretList],
  );

  // Derived state
  //
  // In reference-only mode the chip stands for "this value will resolve", so it
  // may only appear for the braced form the backend's anchored pattern accepts.
  // Showing it for `vault:key` would tell the user the field is fine and then
  // fail the save.
  const isCanonicalRef = isSecretReference(value);
  /**
   * A connection reference is a reference, but not a vault one: there is no
   * key to look up, no secret to mask, and nothing to offer storing. It gets
   * its own chip below. In reference-only mode it is not admissible at all
   * and falls through to the literal warning like any other non-secret.
   *
   * The chip is for a *finished* reference only. Keying it off the prefix
   * swapped the input for a chip the moment `${connection:` was typed, so the
   * name and the closing brace could never be typed after it. An unfinished or
   * malformed one (`${connection:bad name}`) stays an editable input, unmasked.
   */
  const connectionPrefix = !referenceOnly && hasConnectionPrefix(value);
  const connection = connectionPrefix ? parseConnectionReference(value) : null;
  const connectionRef = connection !== null;
  const connectionInProgress = connectionPrefix && !connectionRef;
  const connectionName = connection?.name ?? "";
  // `hasReferencePrefix` also matches the connection prefix, so an unfinished
  // connection reference must be excluded here or it lands in the vault chip.
  //
  // The vault chip too is for a FINISHED (braced) reference only. The backend
  // resolves only `${vault:…}`, so an unbraced `vault:key` is not a reference
  // and must not look like one; and keyed off the prefix, typing `${vault:` by
  // hand would turn the field into an empty chip before the key could be typed.
  // An unbraced spelling is put into the braced form when the field is left.
  const hasVaultRef = isCanonicalRef && !connectionPrefix;
  /** Heading towards a reference that is not finished yet: shown as typed, unmasked. */
  const referenceInProgress = !referenceOnly && !hasVaultRef && isVaultRef(value);
  const currentVaultKey = hasVaultRef ? referenceLabel(value) : "";
  /** A non-empty value that is not (yet) an admissible reference. */
  const literalRejected = referenceOnly && value.trim() !== "" && !isCanonicalRef;
  /**
   * A value in an ordinary (non reference-only) field that is not a reference of
   * any kind and has the shape of a credential: one token, no whitespace, long
   * enough not to be a placeholder. Never blocks — see the nudge below.
   */
  const looksLikeLiteralSecret =
    !referenceOnly && vaultAvailable && looksLikeLiteral(value) && !connectionPrefix;
  /**
   * A literal this field was LOADED with — a credential stored in plaintext
   * before the field became reference-only (a channel's bot token, say).
   * Reference-only mode renders as plain text, which put that live secret on
   * screen for anyone looking; it stays masked until the operator types over
   * it. Something typed or pasted here stays visible, as before.
   */
  const editedHere = typedValue !== null && typedValue === value;
  const maskStoredLiteral = literalRejected && !editedHere && !hasReferencePrefix(value);
  /** Appended to the texts that send someone to an administrator. */
  const ownKeyHint = ownKeysPossible
    ? ` ${t("secretPicker.ownKeyHint", "You can also store a key of your own on the Workspaces page and enter its reference here.")}`
    : "";
  /**
   * The warning's own id, appended to `aria-describedby` when it is showing.
   *
   * Without it the input announces "invalid" and nothing else: the sentence
   * explaining that only a reference is admissible was a sibling paragraph
   * unreachable from the field it describes.
   */
  const literalWarningId = `${testId}-literal-warning`;
  const describedBy =
    [ariaDescribedBy, literalRejected ? literalWarningId : null]
      .filter(Boolean)
      .join(" ") || undefined;
  // Only strip the tenant prefix when it matches this picker's tenantId;
  // otherwise a reference like ${vault:tenantA/key} would incorrectly
  // resolve against the current tenant's key list.
  const refTenant = extractTenantFromKey(currentVaultKey);
  const currentBareKey =
    refTenant === undefined || refTenant === tenantId
      ? bareKeyName(currentVaultKey)
      : currentVaultKey; // keep as-is so the lookup correctly fails
  // A `${vars:…}` reference resolves against the global variable store, which
  // this picker cannot see. Checking it against the vault key list would flag
  // every one of them as missing.
  const pointsAtVault = isVaultScheme(value);
  //
  // The author's list can leave keys out, covers the shared tenant only, and may
  // not have loaded: only a complete one can say that a key is missing.
  const listIsComplete = !authorView || (keyListing?.incomplete === false && refTenant === undefined);
  const currentKeyExists = !pointsAtVault || !listIsComplete || secretKeyNames.has(currentBareKey);
  const currentSecret =
    hasVaultRef && pointsAtVault
      ? secretList.find((s) => s.keyName === currentBareKey)
      : undefined;
  const currentDescription = currentSecret?.description ?? null;
  /** The grant of the picked key when it is narrowed; null when every agent may use it. */
  const currentRestriction = restrictedTo(currentSecret);
  /**
   * The picked key is restricted and this field's agent is not on its grant —
   * so the agent's next deploy is refused until someone adds it. Only knowable
   * when the caller said which agent this is.
   */
  const agentNotGranted =
    Boolean(agentId) &&
    (authorView
      ? usage === "agent" && currentSecret?.lock === "AGENT_NOT_GRANTED"
      : currentRestriction !== null && !currentRestriction.includes(agentId!));

  /* Names for a grant's ids. Fetched only once a restricted key is on screen,
   * under the same key the grant dialogs use, so they share one request. */
  const anyRestrictedShown =
    currentRestriction !== null || (popupOpen && secretList.some((s) => restrictedTo(s) !== null));
  const { data: rawAgents } = useQuery({
    queryKey: agentKeys.descriptors(NAME_LOOKUP_LIMIT, 0, ""),
    queryFn: () => getAgentDescriptors(NAME_LOOKUP_LIMIT, 0, ""),
    enabled: anyRestrictedShown,
    staleTime: 30_000,
  });
  const agentName = useMemo(() => {
    const map = new Map<string, string>();
    for (const agent of groupAgentsByName(Array.isArray(rawAgents) ? rawAgents : [])) map.set(agent.id, agent.name);
    return (id: string) => map.get(id) ?? id;
  }, [rawAgents]);

  // Filtered list for keyboard nav count
  const filteredForNav = useMemo(() => {
    if (!filter.trim()) return secretList;
    const q = filter.toLowerCase();
    return secretList.filter(
      (s) =>
        s.keyName.toLowerCase().includes(q) ||
        (s.description ?? "").toLowerCase().includes(q),
    );
  }, [secretList, filter]);

  // ─── Handlers ──────────────────────────────────────────────────────────────

  const openPopup = useCallback(() => {
    if (readOnly) return;
    setFilter("");
    setHighlightedIndex(-1);
    setLockedKey(null);
    setPopupOpen(true);
  }, [readOnly]);

  const closePopup = useCallback(() => {
    setPopupOpen(false);
    setFilter("");
    setHighlightedIndex(-1);
  }, []);

  const handleSelectKey = useCallback(
    (keyName: string) => {
      // A locked key is not inserted: the agent would fail to deploy, or worse,
      // carry a key that can be sent anywhere. The popup says what to ask for.
      if (secretList.some((s) => s.keyName === keyName && s.lock)) {
        setLockedKey(keyName);
        return;
      }
      onChange(toVaultRef(keyName));
      closePopup();
    },
    [onChange, closePopup, secretList],
  );

  const handleClearVault = useCallback(() => {
    if (readOnly) return;
    onChange("");
  }, [readOnly, onChange]);

  // Set by the input's paste event and read by the change event that follows it
  // in the same task; cleared on the next tick in case no change follows.
  const pasteRef = useRef(false);
  const handleInputPaste = useCallback(() => {
    pasteRef.current = true;
    window.setTimeout(() => {
      pasteRef.current = false;
    }, 0);
  }, []);

  const handleDirectChange = useCallback(
    (newValue: string) => {
      setTypedValue(newValue);
      // Auto-detect a pasted reference and normalise it to the canonical form.
      // Emitting the raw paste instead would send a trailing newline along with
      // the reference as the api key — which the backend has to trim on its side
      // to recognise, and which the chip below would render with the stray
      // whitespace baked in.
      //
      // Keyed off isVaultRef alone, deliberately. Gating on endsWith("}") too
      // covered only the braced form, so the unbraced spellings isVaultRef also
      // accepts ("vault:key", legacy "eddivault:key") fell through untrimmed: the
      // chip rendered from the trimmed value while the parent kept — and
      // submitted — the raw paste.
      // Trimmed for every reference spelling, braced or not. Keyed off the
      // shared prefix test rather than a local list, so `${vars:…}` pasted with
      // a trailing newline is normalised like every other scheme instead of
      // being stored with the whitespace and refused by the backend's anchored
      // pattern.
      //
      // Only a PASTE is trimmed, detected from the paste event itself. A keystroke
      // must keep a space typed inside a key name (`${vault:my key}` would become
      // `${vault:mykey}`, a different secret), and a length comparison cannot tell
      // the two apart: a paste that replaces the value with a text one character
      // longer looks like a keystroke.
      const pasted = pasteRef.current;
      pasteRef.current = false;
      if (isVaultRef(newValue) || isSecretReference(newValue)) {
        onChange(pasted ? newValue.trim() : newValue);
        closePopup();
        return;
      }
      onChange(newValue);
    },
    [onChange, closePopup],
  );

  /**
   * Put an unbraced reference into the braced form on the way out of the field.
   *
   * The backend resolves only the braced form, and reference-only fields are
   * saved against an *anchored* `${…}` pattern, so the unbraced spellings this
   * component accepts for reading (`vault:key`, legacy `eddivault:key`) would be
   * stored verbatim: refused with a 400 naming a field the user can no longer
   * see, or, in a default-mode field, sent to the provider as the literal key.
   *
   * On blur, deliberately, and not on every keystroke: rewriting the value
   * while somebody is typing it destroys the half-typed reference — `${vault:`
   * canonicalises to `${vault:}` and the rest of the word lands after the
   * closing brace. Nothing is normalised until they are done.
   */
  const canonicalizeValue = useCallback(() => {
    // `readOnly` guarded like every other mutating handler here. A read-only
    // input is still focusable, so without this a viewer could rewrite the
    // value — and dirty the parent's form — just by tabbing through it.
    if (readOnly) return;
    const canonical = canonicalizeReference(value);
    if (canonical) onChange(canonical);
  }, [readOnly, value, onChange]);

  /**
   * The input lost focus: normalise, unless focus only moved into this
   * picker's own popup.
   *
   * That is not the user leaving the field. The popup focuses its filter 50 ms
   * after opening; canonicalising on that blur swapped the input for a chip,
   * and the chip state renders no popup — so the popup the user had just opened
   * vanished again. Scoped to the popup: tabbing on to the vault button IS
   * leaving the field. Deferring here makes every way OUT of the popup
   * responsible for the normalisation instead — see `dismissPopup` and
   * `handlePopupFocusLeave`.
   */
  const handleBlur = useCallback(
    (e: React.FocusEvent<HTMLInputElement>) => {
      if (e.relatedTarget instanceof Node && popupRef.current?.contains(e.relatedTarget)) {
        return;
      }
      canonicalizeValue();
    },
    [canonicalizeValue],
  );

  /**
   * Close the popup from inside the field (Escape, or the opener button) and,
   * if focus was in the popup, hand it back to the input — the combobox pattern.
   * The input's own blur then normalises the value when the user moves on, so
   * nothing is rewritten while they are still in the field.
   */
  const dismissPopup = useCallback(() => {
    const focusWasInPopup = popupRef.current?.contains(document.activeElement) ?? false;
    closePopup();
    if (focusWasInPopup) inputRef.current?.focus();
  }, [closePopup]);

  // The key list could not be read. Without this the picker simply was not
  // there, and nobody could tell why.
  const keysUnavailableNote = authorView && keysFailed && !readOnly && (
    <p className="mt-1 text-[11px] text-muted-foreground" data-testid={`${testId}-keys-unavailable`}>
      {keysError instanceof SecretsError && keysError.code === VAULT_NOT_CONFIGURED
        ? t("secretPicker.noVault", "No API keys can be stored on this system yet. Ask an administrator to set up the vault.")
        : keysRefused || (keysError instanceof SecretsError && (keysError.status ?? 500) < 500)
          ? t("secretPicker.keysUnavailable", {
              example: "${vault:key-name}",
              defaultValue:
                "The list of stored keys is not available to you. Ask an administrator for the key's name and type {{example}}.",
            })
          : t("secretPicker.keysLoadFailed", "The stored keys could not be loaded. Reload the page to try again.")}
    </p>
  );

  // The reason a list never came is written under the field, where the popup
  // would cover it, and the button to close the popup is gone by then.
  const listUnavailable = authorView && keysFailed;
  useEffect(() => {
    if (popupOpen && listUnavailable) dismissPopup();
  }, [popupOpen, listUnavailable, dismissPopup]);

  /**
   * Focus left something inside the popup. Tabbing out of it (anywhere but back
   * to the input) leaves the field, so close the popup and normalise — the
   * input's blur was deferred when focus went in, and will not fire again.
   *
   * A blur with no `relatedTarget` is ignored on purpose: that is what picking
   * a key looks like (the option unmounts), and normalising the stale value
   * there would overwrite the key just picked. Clicking outside also blurs
   * with no target; the mousedown handler below covers that case.
   */
  const handlePopupFocusLeave = useCallback(
    (e: React.FocusEvent) => {
      const next = e.relatedTarget;
      if (!(next instanceof Node) || copyingRef.current) return;
      if (popupRef.current?.contains(next) || next === inputRef.current) return;
      closePopup();
      canonicalizeValue();
    },
    [closePopup, canonicalizeValue],
  );

  const handleInputKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (!popupOpen) {
        // Open popup on ArrowDown when closed
        if (e.key === "ArrowDown" && vaultAvailable) {
          e.preventDefault();
          openPopup();
        }
        return;
      }

      if (e.key === "Escape") {
        e.preventDefault();
        dismissPopup();
      } else if (e.key === "ArrowDown") {
        e.preventDefault();
        setHighlightedIndex((prev) =>
          prev < filteredForNav.length - 1 ? prev + 1 : 0,
        );
      } else if (e.key === "ArrowUp") {
        e.preventDefault();
        setHighlightedIndex((prev) =>
          prev > 0 ? prev - 1 : filteredForNav.length - 1,
        );
      } else if (e.key === "Enter") {
        e.preventDefault();
        if (
          highlightedIndex >= 0 &&
          highlightedIndex < filteredForNav.length
        ) {
          handleSelectKey(filteredForNav[highlightedIndex]!.keyName);
        }
      }
    },
    [
      popupOpen,
      vaultAvailable,
      openPopup,
      dismissPopup,
      filteredForNav,
      highlightedIndex,
      handleSelectKey,
    ],
  );

  // Click outside to close
  useEffect(() => {
    if (!popupOpen) return;
    const handleMouseDown = (e: MouseEvent) => {
      if (
        containerRef.current &&
        !containerRef.current.contains(e.target as Node)
      ) {
        // Clicking away from the popup leaves the field. If focus was inside
        // the popup, the input's blur was deferred and will not come again, so
        // normalise here. (With focus still in the input, its own blur does it.)
        const focusWasInPopup = popupRef.current?.contains(document.activeElement) ?? false;
        closePopup();
        if (focusWasInPopup) canonicalizeValue();
      }
    };
    document.addEventListener("mousedown", handleMouseDown);
    return () => document.removeEventListener("mousedown", handleMouseDown);
  }, [popupOpen, closePopup, canonicalizeValue]);

  // ─── Render ────────────────────────────────────────────────────────────────

  // State B′: a connection reference — a pointer to a connection document,
  // resolved to a credential per request. Its own chip, not the vault's: "not
  // found in the vault" would be wrong, and so would masking it.
  if (connectionRef) {
    return (
      <div ref={containerRef} className="relative" data-testid={testId}>
        <div
          id={id}
          role="group"
          aria-label={ariaLabel}
          aria-invalid={ariaInvalid}
          aria-describedby={describedBy}
          className={`flex h-7 items-center gap-1.5 rounded-md border px-2 ${
            readOnly ? "border-primary/30 bg-primary/5" : "border-primary/50 bg-primary/10"
          }`}
          title={t(
            "secretPicker.connectionChipTitle",
            "A connection reference — {{productName}} resolves it to the credential on every request",
          )}
          data-testid={`${testId}-connection-chip`}
        >
          <Plug className="h-3 w-3 shrink-0 text-primary" aria-hidden="true" />
          <span className="shrink-0 text-[10px] font-medium uppercase tracking-wide text-primary/80">
            {t("secretPicker.connectionChip", "Connection")}
          </span>
          <span className="flex-1 truncate font-mono text-xs font-medium text-foreground">
            {connectionName}
          </span>
          {!readOnly && (
            <button
              type="button"
              onClick={handleClearVault}
              className="rounded p-0.5 text-primary/70 transition-colors hover:text-primary"
              aria-label={t("secretPicker.clearConnection", "Clear connection reference")}
              data-testid={`${testId}-clear`}
            >
              <X className="h-3 w-3" />
            </button>
          )}
        </div>
      </div>
    );
  }

  // State B: Vault reference selected — show chip
  if (hasVaultRef) {
    return (
      <div ref={containerRef} className="relative" data-testid={testId}>
        <div
          id={id}
          role="group"
          aria-label={ariaLabel}
          aria-invalid={ariaInvalid}
          aria-describedby={describedBy}
          className={`flex h-7 items-center gap-1.5 rounded-md border px-2 ${
            readOnly
              ? "border-warn-500/30 bg-warn-500/5"
              : "border-warn-500/50 bg-warn-500/10"
          }`}
          title={
            currentDescription
              ? `${currentVaultKey} — ${currentDescription}`
              : currentVaultKey
          }
        >
          <KeyRound className="h-3 w-3 shrink-0 text-warn-600 dark:text-warn-400" />
          <span className="flex-1 truncate font-mono text-xs font-medium text-warn-700 dark:text-warn-300">
            {currentVaultKey}
          </span>
          <RestrictedBadge
            allowed={currentRestriction}
            agentName={agentName}
            testId={`${testId}-restricted`}
          />
          {/* Warning if key not found in vault */}
          {!secretsLoading && !currentKeyExists && currentVaultKey && (
            <span
              data-testid={`${testId}-key-missing`}
              title={t(
                "secretPicker.keyNotFound",
                "This key was not found in the vault",
              )}
            >
              <AlertTriangle className="h-3 w-3 shrink-0 text-warn-500" />
            </span>
          )}
          {/* Clear button */}
          {!readOnly && (
            <button
              type="button"
              onClick={handleClearVault}
              className="rounded p-0.5 text-warn-600/70 transition-colors hover:text-warn-700 dark:text-warn-400/70 dark:hover:text-warn-300"
              aria-label={t("secretPicker.clearVault", "Clear vault reference")}
              data-testid={`${testId}-clear`}
            >
              <X className="h-3 w-3" />
            </button>
          )}
        </div>
        {authorView && usage === "knowledge-base" && currentSecret?.lock === "AGENT_NOT_GRANTED" && (
          <p className="mt-1 text-[11px] text-warning" data-testid={`${testId}-knowledge-base-locked`}>
            {t("secretPicker.lockedKnowledgeBase", {
              key: currentSecret.keyName,
              defaultValue: '"{{key}}" is reserved for certain agents. A knowledge base needs a key that every agent may use.',
            })}
          </p>
        )}
        {agentNotGranted && (
          <p
            className="mt-1 flex items-start gap-1 text-[11px] text-warning"
            data-testid={`${testId}-grant-note`}
          >
            <Lock className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
            <span>
              {isAdmin
                ? t(
                    "secretPicker.notGrantedAdmin",
                    "This agent isn't granted this key yet. You'll be asked to add it on deploy.",
                  )
                : t(
                    "secretPicker.notGrantedNonAdmin",
                    "This agent isn't granted this key yet. Ask an administrator to grant it before deploying.",
                  )}
            </span>
          </p>
        )}
        {keysUnavailableNote}
      </div>
    );
  }

  // State A: Empty or direct value — show input with vault opener
  return (
    <div ref={containerRef} className="relative" data-testid={testId}>
      <div className="flex items-stretch">
        {/* Password input */}
        <div className="relative flex-1">
          <input
            ref={inputRef}
            id={id}
            // Nothing to mask: in reference-only mode the only admissible value
            // is a pointer, and masking it hides the one thing worth reading.
            // The same holds for a connection reference still being typed.
            type={
              maskStoredLiteral
                ? "password"
                : referenceOnly || connectionInProgress || referenceInProgress || showPassword
                  ? "text"
                  : "password"
            }
            value={value}
            onChange={(e) => handleDirectChange(e.target.value)}
            onPaste={handleInputPaste}
            onKeyDown={handleInputKeyDown}
            onBlur={handleBlur}
            readOnly={readOnly}
            placeholder={
              placeholder ??
              (referenceOnly
                ? t("secretPicker.referencePlaceholder", "${vault:key-name}")
                : t("secretPicker.placeholder", "API key or ${vault:key-name}"))
            }
            dir="ltr"
            aria-label={ariaLabel}
            aria-describedby={describedBy}
            // `||`, not `??`: a caller passing an explicit `false` (the common
            // `aria-invalid={Boolean(error)}` shape) must not suppress the
            // invalid state this component derived for itself, or the one field
            // that is actually wrong is the one "jump to first invalid" skips.
            aria-invalid={ariaInvalid || literalRejected || undefined}
            className={`h-7 w-full border bg-background ps-2 font-mono text-xs text-foreground placeholder:text-muted-foreground/60 focus:outline-none focus:ring-1 focus:ring-ring ${
              referenceOnly ? "pe-2" : "pe-14"
            } ${literalRejected ? "border-destructive" : "border-input"} ${
              (vaultAvailable || offerConnections) && !readOnly
                ? "rounded-s-md rounded-e-none"
                : "rounded-md"
            }`}
            data-testid={`${testId}-input`}
          />
          {/* Eye toggle */}
          {!referenceOnly && (
            <button
              type="button"
              onClick={() => setShowPassword((p) => !p)}
              disabled={readOnly}
              className="absolute inset-e-1.5 top-1/2 -translate-y-1/2 rounded p-0.5 text-muted-foreground transition-colors hover:text-foreground"
              tabIndex={-1}
              aria-label={showPassword ? "Hide" : "Show"}
            >
              {showPassword ? (
                <EyeOff className="h-3 w-3" />
              ) : (
                <Eye className="h-3 w-3" />
              )}
            </button>
          )}
        </div>

        {/* Vault opener button */}
        {vaultAvailable && !readOnly && (
          <button
            type="button"
            // Keeps focus in the input, so `handleBlur` does not fire, so the
            // value is not canonicalised into a chip mid-click — which used to
            // unmount this very button between mousedown and mouseup, and the
            // click never landed.
            onMouseDown={(e) => e.preventDefault()}
            onClick={() => (popupOpen ? dismissPopup() : openPopup())}
            title={t("secretPicker.pickFromVault", "Pick from vault")}
            className={`flex h-7 items-center gap-0.5 border border-s-0 border-input px-1.5 text-xs transition-colors ${
              offerConnections ? "" : "rounded-e-md"
            } ${
              popupOpen
                ? "bg-primary/10 text-primary"
                : "bg-muted text-muted-foreground hover:bg-muted/80 hover:text-foreground"
            }`}
            data-testid={`${testId}-vault-btn`}
          >
            <KeyRound className="h-3 w-3" />
            <ChevronDown
              className={`h-2.5 w-2.5 transition-transform ${popupOpen ? "rotate-180" : ""}`}
            />
          </button>
        )}

        {/* Connection opener — only where the backend resolves one. */}
        {offerConnections && !readOnly && (
          <ConnectionReferenceButton
            onInsert={(reference) => {
              closePopup();
              onChange(reference);
            }}
            testId={`${testId}-connection-btn`}
          />
        )}
      </div>

      {/* A literal was typed or pasted into a field that only takes a pointer.
          Said here, while the value is still on screen and fixable, rather than
          arriving as a 400 after Save has thrown the focus away. */}
      {literalRejected && (
        <p
          id={literalWarningId}
          className="mt-1 flex items-start gap-1 text-[11px] text-destructive"
          data-testid={literalWarningId}
        >
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
          <span>
            {authorView
              ? t(
                  "secretPicker.mustBeReferenceAuthor",
                  "This field takes a reference to a stored key, not the secret itself. Pick a key, or ask an administrator to store it.",
                ) + ownKeyHint
              : isolateReferences(t(
                  "secretPicker.mustBeReference",
                  "This field takes a vault reference, not the secret itself. Pick a key, or store the value in the vault first.",
                ))}
          </span>
        </p>
      )}

      {/* A literal secret in a field that also takes a reference. The backend
          allows it, so this does not block — but a literal sits in the saved
          config, its exports and its version history, outside the vault's
          grants and host limits, so keeping it must be a deliberate choice. */}
      {looksLikeLiteralSecret && !literalAccepted && !readOnly && (
        <div
          className="mt-1 rounded-md border border-warn-300 bg-warn-50 p-2 text-[11px] text-warn-900 dark:border-warn-800 dark:bg-warn-900/20 dark:text-warn-200"
          role="status"
          data-testid={`${testId}-literal-nudge`}
        >
          <p className="flex items-start gap-1">
            <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
            <span>
              {authorView
                ? t(
                    "secretPicker.literalNudgeAuthor",
                    "This looks like a secret typed in plain text. It would be saved in the configuration, its version history and exports. Pick a stored key, or ask an administrator to store this one.",
                  ) + ownKeyHint
                : t(
                    "secretPicker.literalNudge",
                    "This looks like a secret typed in plain text. It would be saved in the configuration, its version history and exports. Store it in the vault and reference it instead.",
                  )}
            </span>
          </p>
          <div className="mt-1.5 flex flex-wrap gap-2">
            {!authorView && (
              <button
                type="button"
                onClick={() => {
                  closePopup();
                  setVaultifyValue(value);
                  setShowCreateDialog(true);
                }}
                className="rounded-md bg-primary px-2 py-1 font-medium text-primary-foreground hover:bg-primary/90"
                data-testid={`${testId}-literal-vault`}
              >
                {t("secretPicker.literalStoreInVault", "Store in vault")}
              </button>
            )}
            <button
              type="button"
              onClick={() => setAcceptedLiteral(value)}
              className="rounded-md border border-input px-2 py-1 font-medium text-foreground hover:bg-muted"
              data-testid={`${testId}-literal-keep`}
            >
              {t("secretPicker.literalKeepPlain", "Keep as plain text")}
            </button>
          </div>
        </div>
      )}

      {keysUnavailableNote}

      {/* Vault suggestion popup */}
      {popupOpen && (
        <VaultPopup
          filtered={filteredForNav}
          agentName={agentName}
          secretsLoading={secretsLoading}
          vaultAvailable={vaultAvailable}
          filter={filter}
          onFilterChange={(v) => {
            setFilter(v);
            setHighlightedIndex(-1);
          }}
          highlightedIndex={highlightedIndex}
          onKeyDown={handleInputKeyDown}
          onSelect={handleSelectKey}
          onCreate={
            authorView
              ? undefined
              : () => {
                  closePopup();
                  setShowCreateDialog(true);
                }
          }
          lockedSecret={secretList.find((s) => s.keyName === lockedKey)}
          agentId={agentId}
          usage={usage}
          copyingRef={copyingRef}
          ownKeysPossible={ownKeysPossible}
          incomplete={authorView && keyListing?.incomplete === true}
          vaultError={vaultError}
          popupRef={popupRef}
          onFocusLeave={handlePopupFocusLeave}
        />
      )}

      {/* Create secret modal */}
      {showCreateDialog && (
        <CreateSecretModal
          agentId={agentId}
          initialValue={vaultifyValue}
          initialHost={hostFromUrl(destinationUrl)}
          onClose={() => {
            setShowCreateDialog(false);
            setVaultifyValue(undefined);
            // "Create new secret" is the fourth way out of the popup, and it
            // leaves the field too: focus goes to the modal, so the input's
            // deferred blur never comes. Cancel it and the unbraced reference
            // would be stranded. Normalising when the dialog OPENS cannot work —
            // it switches the picker to its chip state, which returns before the
            // modal is rendered, so the dialog would never appear.
            if (!createdFromDialogRef.current) canonicalizeValue();
            createdFromDialogRef.current = false;
          }}
          tenantId={tenantId}
          onSuccess={(keyName) => {
            // Ordered before onClose by CreateSecretModal, but the parent has
            // not re-rendered yet, so canonicalizeValue() would still see the
            // OLD value and overwrite the key just created.
            createdFromDialogRef.current = true;
            onChange(toVaultRef(keyName));
          }}
        />
      )}
    </div>
  );
}
