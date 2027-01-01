import { useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { AlertTriangle, Copy, Loader2, Rocket, ShieldCheck } from "lucide-react";
import { toast } from "sonner";
import { AccessibleDialog } from "../ui/accessible-dialog";
import { Button } from "@eddi/ui";
import { useHasRole } from "../../hooks/use-auth";
import {
  rememberDeployedUnapproved,
  usePersonalAccountDialogStore,
  type PersonalAccountDecision,
  type PersonalAccountRequest,
} from "../../hooks/use-personal-account-approval";
import { approvePersonalAccountUse, getPersonalAccountUse } from "../../lib/api/personal-accounts";
import { ApiClientError, getErrorMessage } from "../../lib/api-client";
import { agentWriteInvalidations } from "../../lib/query-keys";
import { KnowledgeBaseApprovalDialog } from "./knowledge-base-approval-dialog";

/**
 * The version an approval was stored as although the request failed afterwards, or
 * `null`. Not deployable: repeating the approval for that version finishes it.
 */
function storedDespite(error: unknown): { version: number; deployable: boolean } | null {
  const body =
    error instanceof ApiClientError
      ? (error.body as { approved?: boolean; approvedVersion?: number; deployable?: boolean } | undefined)
      : undefined;
  return body?.approved === true && typeof body.approvedVersion === "number"
    ? { version: body.approvedVersion, deployable: body.deployable !== false }
    : null;
}

/** The dialog bound to the pending request; what the host renders once a question was asked. */
export function PersonalAccountApprovalPrompt() {
  const pending = usePersonalAccountDialogStore((s) => s.pending);
  const answer = usePersonalAccountDialogStore((s) => s.answer);
  if (pending?.knowledgeBases) {
    return (
      <KnowledgeBaseApprovalDialog
        key={`${pending.agentId}/${pending.version}`}
        request={pending}
        onDecision={answer}
      />
    );
  }
  return <PersonalAccountApprovalDialog request={pending} onDecision={answer} />;
}

interface PersonalAccountApprovalDialogProps {
  /** `null` closes the dialog. */
  request: PersonalAccountRequest | null;
  onDecision: (decision: PersonalAccountDecision) => void;
}

/**
 * "This agent acts with people's own accounts and nobody has approved it yet."
 *
 * Shown where a deployment is started. Whoever may approve sees what an approval
 * vouches for — the connections, the parts nobody with an author role saved,
 * and whether the agent also forwards people's sign-in token — and approves
 * with an explicit click; the approved version is then offered for deployment.
 * Anyone else gets the explanation and a request to copy for an administrator.
 * Both may deploy the version as it is: a linked account then works for the
 * person who built it only. Approving is never automatic.
 */
export function PersonalAccountApprovalDialog({ request, onDecision }: PersonalAccountApprovalDialogProps) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  return (
    // Asked in the middle of a deploy: a change note given before it still holds.
    <div className="contents" data-continues-action>
      <AccessibleDialog
        open={request !== null}
        onClose={() => {
          // Not while the approval is being written: the flow would end
          // "cancelled" while a new version was still being saved.
          if (busy) return;
          onDecision({ kind: "cancel" });
        }}
        title={t("personalAccounts.title", "This agent uses people's own accounts")}
        maxWidth="max-w-lg"
        testId="personal-account-dialog"
      >
        {request && (
          <PersonalAccountBody
            key={`${request.agentId}/${request.version}`}
            request={request}
            onDecision={onDecision}
            busy={busy}
            setBusy={setBusy}
          />
        )}
      </AccessibleDialog>
    </div>
  );
}

function PersonalAccountBody({
  request,
  onDecision,
  busy,
  setBusy,
}: {
  request: PersonalAccountRequest;
  onDecision: (decision: PersonalAccountDecision) => void;
  busy: boolean;
  setBusy: (busy: boolean) => void;
}) {
  const { t } = useTranslation();
  const isAdmin = useHasRole("eddi-admin");
  const queryClient = useQueryClient();
  const [error, setError] = useState<string | null>(null);
  /** Set once the approval is saved: the version to deploy. */
  const [approvedVersion, setApprovedVersion] = useState<number | null>(null);
  /** What an approval is asked for: the version in question, or the one it was stored as unfinished. */
  const [versionToApprove, setVersionToApprove] = useState(request.version);
  const agentLabel = request.agentName || request.agentId;

  const use = useQuery({
    queryKey: ["agents", "personal-accounts", request.agentId, request.version],
    queryFn: () => getPersonalAccountUse(request.agentId, request.version),
    staleTime: 10_000,
    retry: false,
  });
  // The deployment configures which roles approve, so EDDI's answer decides; the
  // role stands in while there is none (loading, an error, an older EDDI).
  const mayApprove = use.data?.mayApprove ?? isAdmin;

  // The button that was pressed goes with the question; without this the focus
  // would leave the dialog.
  const deployApproved = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (approvedVersion !== null) deployApproved.current?.focus();
  }, [approvedVersion]);

  /** Only answer the request this body was opened for; a newer one must not inherit the answer. */
  const finish = (decision: PersonalAccountDecision) => {
    if (usePersonalAccountDialogStore.getState().pending !== request) return;
    onDecision(decision);
  };

  const handleApprove = async () => {
    setBusy(true);
    setError(null);
    try {
      const approval = await approvePersonalAccountUse(request.agentId, versionToApprove);
      setApprovedVersion(approval.approvedVersion);
    } catch (err) {
      setError(getErrorMessage(err));
      // Stored, and something after it failed: offered for deployment with what is
      // left to do, or finished by approving once more.
      const stored = storedDespite(err);
      if (stored?.deployable) setApprovedVersion(stored.version);
      else if (stored) setVersionToApprove(stored.version);
    } finally {
      setBusy(false);
      // Also after a failure: the workflows may have been saved again before it.
      for (const queryKey of [...agentWriteInvalidations(request.agentId), ["workflows"]]) {
        void queryClient.invalidateQueries({ queryKey });
      }
    }
  };

  const handleDeployUnapproved = () => {
    rememberDeployedUnapproved(request.agentId, request.version);
    finish({ kind: "deploy" });
  };

  const handleCopy = async () => {
    const link = `${window.location.origin}${window.location.pathname}`;
    const text = t("personalAccounts.requestText", {
      agent: agentLabel,
      agentId: request.agentId,
      version: request.version,
      connections: (use.data?.connections ?? []).join(", ") || "-",
      link,
      defaultValue:
        "Please approve agent \"{{agent}}\" ({{agentId}}, version {{version}}) to use people's own accounts ({{connections}}): {{link}} or POST /agentstore/agents/{{agentId}}/personal-accounts/approval?version={{version}}",
    });
    try {
      await navigator.clipboard.writeText(text);
      toast.success(t("grantRequired.copied", "Request copied — send it to an administrator"));
    } catch {
      toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
    }
  };

  if (approvedVersion !== null) {
    return (
      <div className="space-y-4 p-5" data-testid="personal-account-approved">
        <p className="flex items-start gap-2 text-sm" role="status">
          <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-emerald-600 dark:text-emerald-400" aria-hidden="true" />
          <span>
            {t("personalAccounts.approved", {
              agent: agentLabel,
              version: approvedVersion,
              defaultValue:
                "\"{{agent}}\" is approved as version {{version}}. Deploy that version to put it into effect.",
            })}
          </span>
        </p>
        {error && (
          <p className="text-xs text-destructive" role="alert" data-testid="personal-account-error">
            {error}
          </p>
        )}
        <div className="flex flex-wrap justify-end gap-2">
          <Button variant="ghost" onClick={() => finish({ kind: "cancel" })} data-testid="personal-account-later">
            {t("common.cancel", "Cancel")}
          </Button>
          <Button
            ref={deployApproved}
            onClick={() => finish({ kind: "approved", approvedVersion })}
            data-testid="personal-account-deploy-approved"
          >
            <Rocket className="me-2 h-4 w-4" aria-hidden="true" />
            {t("personalAccounts.deployApproved", "Deploy approved version")}
          </Button>
        </div>
      </div>
    );
  }

  return (
    <div className="space-y-4 p-5" data-testid="personal-account-body">
      <p className="text-sm">
        {t("personalAccounts.intro", {
          agent: agentLabel,
          defaultValue:
            "\"{{agent}}\" uses connections that carry the account of whoever chats with it. Until an administrator approves this version, a linked account works only for the person who saved the agent and its workflows. Everyone else is refused, because the builder decides where the answers go.",
        })}
      </p>

      <div className="space-y-2 rounded-lg border border-border px-3 py-2 text-xs" data-testid="personal-account-vouched">
        <p className="font-medium">
          {mayApprove
            ? t("personalAccounts.vouchTitle", "Approving vouches for everything this agent runs:")
            : t("personalAccounts.whatTitle", "What an administrator will check:")}
        </p>
        {use.isLoading && (
          <p className="flex items-center gap-2 text-muted-foreground" role="status">
            <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
            {t("common.loading", "Loading...")}
          </p>
        )}
        {use.isError && (
          <>
            <p className="text-muted-foreground" data-testid="personal-account-fallback">
              {request.message}
            </p>
            <div className="flex flex-wrap items-center gap-2" role="alert" data-testid="personal-account-not-read">
              {mayApprove && (
                <p className="text-destructive">
                  {t(
                    "personalAccounts.notRead",
                    "What you would approve could not be loaded, so you cannot approve it yet.",
                  )}
                </p>
              )}
              <Button
                variant="outline"
                size="sm"
                onClick={() => void use.refetch()}
                disabled={busy || use.isFetching}
                data-testid="personal-account-retry"
              >
                {t("common.retry", "Retry")}
              </Button>
            </div>
          </>
        )}
        {use.data && (
          <>
            <p>{t("personalAccounts.connections", "Connections with people's own accounts:")}</p>
            <ul className="list-disc ps-4" data-testid="personal-account-connections">
              {use.data.connections.map((name) => (
                <li key={name}>
                  <code>{name}</code>
                </li>
              ))}
            </ul>
            {use.data.notSavedByAnAuthor.length > 0 && (
              <>
                <p>{t("personalAccounts.unapprovedParts", "Parts no author role has saved:")}</p>
                <ul className="list-disc ps-4" data-testid="personal-account-parts">
                  {use.data.notSavedByAnAuthor.map((part) => (
                    <li key={part}>{part}</li>
                  ))}
                </ul>
              </>
            )}
            {use.data.alsoForwardsSignInToken && (
              <p className="flex items-start gap-2 text-warning" role="alert" data-testid="personal-account-sign-in-token">
                <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                <span>
                  {t(
                    "personalAccounts.signInToken",
                    "It also forwards the sign-in token of whoever chats with it. The same approval releases that token: check where each call sends it.",
                  )}
                </span>
              </p>
            )}
          </>
        )}
      </div>

      {!mayApprove && (
        <div className="space-y-2 rounded-lg border border-border px-3 py-2" data-testid="personal-account-non-admin">
          <p className="text-xs text-muted-foreground">
            {t(
              "personalAccounts.nonAdmin",
              "Only an administrator can approve this. You can deploy it now for your own testing.",
            )}
          </p>
          <Button variant="outline" size="sm" onClick={handleCopy} data-testid="personal-account-copy">
            <Copy className="me-2 h-3.5 w-3.5" aria-hidden="true" />
            {t("grantRequired.copyRequest", "Copy request for an admin")}
          </Button>
        </div>
      )}

      {error && (
        <p className="text-xs text-destructive" role="alert" data-testid="personal-account-error">
          {error}
        </p>
      )}

      <div className="flex flex-wrap justify-end gap-2">
        <Button
          variant="ghost"
          onClick={() => finish({ kind: "cancel" })}
          disabled={busy}
          data-testid="personal-account-cancel"
        >
          {t("common.cancel", "Cancel")}
        </Button>
        <Button
          variant="outline"
          onClick={handleDeployUnapproved}
          disabled={busy}
          data-testid="personal-account-deploy-unapproved"
        >
          {t("personalAccounts.deployUnapproved", "Deploy without approval")}
        </Button>
        {mayApprove && (
          // Nobody approves what they were not shown, nor what is just being read again.
          <Button onClick={handleApprove} disabled={busy || !use.isSuccess || use.isFetching} data-testid="personal-account-approve">
            {busy ? (
              <Loader2 className="me-2 h-4 w-4 animate-spin" aria-hidden="true" />
            ) : (
              <ShieldCheck className="me-2 h-4 w-4" aria-hidden="true" />
            )}
            {t("personalAccounts.approve", "Approve this version")}
          </Button>
        )}
      </div>
    </div>
  );
}
