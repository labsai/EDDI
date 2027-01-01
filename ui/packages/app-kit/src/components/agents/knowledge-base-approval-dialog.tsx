import { useState } from "react";
import { useTranslation } from "react-i18next";
import { queryOptions, useIsFetching, useQueries, useQuery, useQueryClient } from "@tanstack/react-query";
import { Loader2, Rocket, ShieldCheck } from "lucide-react";
import { Button } from "@eddi/ui";
import { AccessibleDialog } from "../ui/accessible-dialog";
import {
  rememberDeployedUnapproved,
  usePersonalAccountDialogStore,
  type PersonalAccountDecision,
  type PersonalAccountRequest,
} from "../../hooks/use-personal-account-approval";
import type { DeploymentNotice } from "../../lib/api/agents";
import {
  approveAgentForKnowledgeBase,
  getKnowledgeBaseApprovals,
  knowledgeBaseApprovalKeys,
  type ApprovalOverview,
} from "../../lib/api/knowledge-base-approvals";
import { getErrorMessage, isApiError } from "../../lib/api-client";
import { AgentApprovalSummary } from "./agent-approval-summary";
import { useApprovalStrings } from "../../hooks/use-approval-strings";

/** The agent version a request is about, in what was read about a knowledge base. */
function approvalIn(overview: ApprovalOverview | undefined, request: PersonalAccountRequest) {
  return overview?.agents.find((agent) => agent.agentId === request.agentId && agent.version === request.version);
}

/** What the owner of a knowledge base sees of the agents that use it, the version being deployed among them. */
function overviewOf(ragId: string, { agentId, version }: PersonalAccountRequest) {
  return queryOptions({
    queryKey: knowledgeBaseApprovalKeys.forVersion(ragId, agentId, version),
    queryFn: () => getKnowledgeBaseApprovals(ragId, { agentId, version }),
    retry: false,
    // Each question is about what is there now, not what an earlier one found.
    staleTime: 0,
  });
}

/** A failure that the same request may not meet again: no answer, or one that says "not just now". */
function mayPass(error: unknown): boolean {
  return !isApiError(error) || error.status === 0 || error.status === 408 || error.status === 429 || error.status >= 500;
}

/**
 * "This agent uses your personal knowledge base and you have not approved it
 * yet." Asked where the owner deploys. One click approves and deploys the same
 * version: an approval changes nothing about the agent.
 */
export function KnowledgeBaseApprovalDialog({
  request,
  onDecision,
}: {
  request: PersonalAccountRequest;
  onDecision: (decision: PersonalAccountDecision) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const ready = useApprovalStrings();
  // Nobody approves what is not on screen yet.
  const reading = useIsFetching({ queryKey: knowledgeBaseApprovalKeys.all }) > 0;
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const notices = request.knowledgeBases ?? [];
  const approvable = notices.filter((notice) => notice.knowledgeBase?.approvable);
  // Nor what could not be read, nor what is shown with a problem.
  const allShown = useQueries({
    queries: approvable.map((notice) => overviewOf(notice.knowledgeBase!.id, request)),
    combine: (overviews) =>
      overviews.every((overview) => {
        const approval = approvalIn(overview.data, request);
        return Boolean(approval?.seen) && !approval?.problem;
      }),
  });

  /** Only answer the request this dialog was opened for; a newer one must not inherit the answer. */
  const finish = (decision: PersonalAccountDecision) => {
    if (usePersonalAccountDialogStore.getState().pending !== request) return;
    onDecision(decision);
  };

  const handleApprove = async () => {
    // What is on screen now is what they approve, not what is read while this runs.
    const shown = approvable.map((notice) => {
      const ragId = notice.knowledgeBase!.id;
      return {
        ragId,
        approval: approvalIn(queryClient.getQueryData<ApprovalOverview>(overviewOf(ragId, request).queryKey), request),
      };
    });
    setBusy(true);
    setError(null);
    try {
      for (const { ragId, approval } of shown) {
        // From an attempt that failed at a later one.
        if (approval?.state === "APPROVED") continue;
        await approveAgentForKnowledgeBase(ragId, request.agentId, request.version, approval?.seen);
      }
      finish({ kind: "approved", approvedVersion: request.version });
    } catch (err) {
      setError(getErrorMessage(err));
    } finally {
      void queryClient.invalidateQueries({ queryKey: knowledgeBaseApprovalKeys.all });
      setBusy(false);
    }
  };

  if (!ready) return null;
  return (
    // Asked in the middle of a deploy: a change note given before it still holds.
    <div className="contents" data-continues-action>
      <AccessibleDialog
        open
        onClose={() => {
          if (!busy) finish({ kind: "cancel" });
        }}
        title={t("kbApproval.title", "Let this agent answer from your documents?")}
        maxWidth="max-w-lg"
        testId="kb-approval-dialog"
      >
        <div className="space-y-4 p-5">
          <p className="text-sm">
            {t("kbApproval.intro", {
              agent: request.agentName || request.agentId,
              defaultValue:
                "\"{{agent}}\" uses a knowledge base that only you get answers from. The agent decides which model and which tools receive what it finds, so it is not searched until you approve. You are asked again only when the agent does something else.",
            })}
          </p>
          {notices.map((notice) => (
            <KnowledgeBaseEntry key={notice.knowledgeBase!.id} notice={notice} request={request} />
          ))}
          {error && (
            <p className="text-xs text-destructive" role="alert" data-testid="kb-approval-error">
              {error}
            </p>
          )}
          <div className="flex flex-wrap justify-end gap-2">
            <Button variant="ghost" onClick={() => finish({ kind: "cancel" })} disabled={busy} data-testid="kb-approval-cancel">
              {t("common.cancel", "Cancel")}
            </Button>
            <Button
              variant="outline"
              onClick={() => {
                rememberDeployedUnapproved(request.agentId, request.version, "knowledge-base");
                finish({ kind: "deploy" });
              }}
              disabled={busy}
              data-testid="kb-approval-deploy-unapproved"
            >
              <Rocket className="me-2 h-4 w-4" aria-hidden="true" />
              {t("personalAccounts.deployUnapproved", "Deploy without approval")}
            </Button>
            {approvable.length > 0 && (
              <Button onClick={handleApprove} disabled={busy || reading || !allShown} data-testid="kb-approval-approve">
                {busy ? (
                  <Loader2 className="me-2 h-4 w-4 animate-spin" aria-hidden="true" />
                ) : (
                  <ShieldCheck className="me-2 h-4 w-4" aria-hidden="true" />
                )}
                {t("kbApproval.approveAndDeploy", "Approve and deploy")}
              </Button>
            )}
          </div>
        </div>
      </AccessibleDialog>
    </div>
  );
}

function KnowledgeBaseEntry({ notice, request }: { notice: DeploymentNotice; request: PersonalAccountRequest }) {
  const { t } = useTranslation();
  const knowledgeBase = notice.knowledgeBase!;
  const overview = useQuery(overviewOf(knowledgeBase.id, request));
  const approval = approvalIn(overview.data, request);
  const loading = overview.isFetching && !approval;
  // A version with a problem says so itself, in its summary.
  const notShown = knowledgeBase.approvable && !loading && !approval?.seen && !approval?.problem;
  const again = overview.isError && mayPass(overview.error);
  return (
    <div className="space-y-2 rounded-lg border border-border px-3 py-2" data-testid={`kb-approval-${knowledgeBase.id}`}>
      <p className="text-sm font-medium">{knowledgeBase.name}</p>
      {loading ? (
        <p className="flex items-center gap-2 text-xs text-muted-foreground" role="status">
          <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
          {t("common.loading", "Loading...")}
        </p>
      ) : approval ? (
        <>
          {approval.state === "APPROVED" && (
            <p className="text-xs font-medium text-emerald-700 dark:text-emerald-400" data-testid="kb-approval-approved">
              {t("kbApproval.state.approved", "Approved")}
            </p>
          )}
          <AgentApprovalSummary approval={approval} />
        </>
      ) : (
        <p className="text-xs text-muted-foreground">{notice.message}</p>
      )}
      {notShown && (
        <div className="flex flex-wrap items-center gap-2" role="alert" data-testid="kb-approval-not-shown">
          <p className="text-xs text-destructive">
            {again
              ? t("kbApproval.notRead", "What you would approve could not be loaded, so you cannot approve it yet.")
              : overview.isError
                ? getErrorMessage(overview.error)
                : t(
                    "kbApproval.notOffered",
                    "You cannot approve this version here: it no longer uses this knowledge base, or you may not open the agent.",
                  )}
          </p>
          {again && (
            <Button
              variant="outline"
              size="sm"
              onClick={() => void overview.refetch()}
              disabled={overview.isFetching}
              data-testid="kb-approval-retry"
            >
              {t("kbApproval.tryAgain", "Try again")}
            </Button>
          )}
        </div>
      )}
    </div>
  );
}
