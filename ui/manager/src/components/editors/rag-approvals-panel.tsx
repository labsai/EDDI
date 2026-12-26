import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Loader2 } from "lucide-react";
import { Link } from "react-router-dom";
import { Button } from "@eddi/ui";
import { AgentApprovalSummary } from "@eddi/app-kit/components/agents/agent-approval-summary";
import { useApprovalStrings } from "@eddi/app-kit/hooks/use-approval-strings";
import {
  approveAgentForKnowledgeBase,
  getKnowledgeBaseApprovals,
  knowledgeBaseApprovalKeys,
  revokeAgentForKnowledgeBase,
  type AgentApproval,
} from "@eddi/app-kit/lib/api/knowledge-base-approvals";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";

/** The agents that use a personal knowledge base, and which of them its owner lets answer from it. */
export function RagApprovalsPanel({ kbId }: { kbId: string }) {
  const { t } = useTranslation();
  const ready = useApprovalStrings();
  const overview = useQuery({
    queryKey: knowledgeBaseApprovalKeys.of(kbId),
    queryFn: () => getKnowledgeBaseApprovals(kbId),
    retry: 1,
  });
  if (!ready) return null;

  return (
    <div className="mt-3 space-y-2" data-testid="rag-approvals">
      <p className="text-xs font-semibold text-foreground">{t("kbApproval.agents", "Agents that use it")}</p>
      <p className="text-xs text-muted-foreground">
        {t(
          "kbApproval.agentsHint",
          "An agent decides which model and which tools receive what it finds here. It is searched only for the agents you approve; you are asked again only when an agent does something else.",
        )}
      </p>
      {overview.isLoading && (
        <p className="flex items-center gap-2 text-xs text-muted-foreground" role="status">
          <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
          {t("common.loading", "Loading...")}
        </p>
      )}
      {overview.isError && (
        <p className="text-xs text-destructive" role="alert" data-testid="rag-approvals-error">
          {getErrorMessage(overview.error)}
        </p>
      )}
      {overview.data?.agents.length === 0 && (
        <p className="text-xs text-foreground/80" data-testid="rag-approvals-none">
          {t("kbApproval.none", "No agent uses this knowledge base yet.")}
        </p>
      )}
      {(overview.data?.agents.length ?? 0) > 0 && (
        <ul className="divide-y divide-border rounded-lg border border-border">
          {overview.data!.agents.map((approval) => (
            <ApprovalRow
              key={`${approval.agentId}@${approval.version}`}
              kbId={kbId}
              approval={approval}
              mayApprove={overview.data!.mayApprove}
            />
          ))}
        </ul>
      )}
      {(overview.data?.notShown ?? 0) > 0 && (
        <p className="text-xs text-muted-foreground" data-testid="rag-approvals-hidden">
          {t("kbApproval.notShown", {
            number: overview.data!.notShown,
            defaultValue: "Agents you may not open also use it, without your approval: {{number}}.",
          })}
        </p>
      )}
      {overview.data?.more && (
        <p className="text-xs text-muted-foreground">{t("kbApproval.more", "There are more agents than shown here.")}</p>
      )}
    </div>
  );
}

function ApprovalRow({ kbId, approval, mayApprove }: { kbId: string; approval: AgentApproval; mayApprove: boolean }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [error, setError] = useState<string | null>(null);
  // One that is no longer used goes with every version; there is nothing left to choose from.
  // One that changed: the approval there is, which still counts for the version it was given for.
  const revoked =
    approval.state === "UNUSED"
      ? undefined
      : approval.state === "CHANGED"
        ? (approval.approvedVersion ?? undefined)
        : approval.version;
  const change = useMutation({
    mutationFn: async (approve: boolean) => {
      if (approve) await approveAgentForKnowledgeBase(kbId, approval.agentId, approval.version, approval.seen);
      else await revokeAgentForKnowledgeBase(kbId, approval.agentId, revoked);
    },
    onMutate: () => setError(null),
    onError: (e) => setError(getErrorMessage(e)),
    onSettled: () => queryClient.invalidateQueries({ queryKey: knowledgeBaseApprovalKeys.of(kbId) }),
  });
  const label = approval.name || approval.agentId;
  const states = {
    APPROVED: { text: t("kbApproval.state.approved", "Approved"), tone: "bg-success/15 text-success" },
    WAITING: { text: t("kbApproval.state.waiting", "Waiting for your approval"), tone: "bg-warning/15 text-warning" },
    CHANGED: { text: t("kbApproval.state.changed", "Changed since your approval"), tone: "bg-warning/15 text-warning" },
    UNUSED: { text: t("kbApproval.state.unused", "Approved, no longer uses it"), tone: "bg-muted text-muted-foreground" },
  } as const;
  const state = states[approval.state];
  const approved = approval.state === "APPROVED" || approval.state === "UNUSED";

  return (
    <li className="space-y-2 px-3 py-2" data-testid={`rag-approval-${approval.agentId}-${approval.version}`}>
      <div className="flex flex-wrap items-center gap-2">
        <Link to={`/manage/agentview/${approval.agentId}`} className="text-sm font-medium hover:underline">
          {label}
        </Link>
        <span className="text-xs text-muted-foreground">
          {t("kbApproval.version", { version: approval.version, defaultValue: "version {{version}}" })}
          {approval.deployed && ` · ${t("kbApproval.deployed", "deployed")}`}
        </span>
        <span className={`rounded-full px-2 py-0.5 text-[10px] font-medium ${state.tone}`}>{state.text}</span>
        <span className="ms-auto flex gap-2">
          {!approved && mayApprove && !approval.problem && (
            <Button
              size="sm"
              onClick={() => change.mutate(true)}
              disabled={change.isPending}
              aria-label={t("kbApproval.approveAgent", { agent: label, defaultValue: "Approve {{agent}}" })}
              data-testid={`rag-approve-${approval.agentId}-${approval.version}`}
            >
              {t("kbApproval.approve", "Approve")}
            </Button>
          )}
          {(approved || approval.state === "CHANGED") && (
            <Button
              size="sm"
              variant="outline"
              onClick={() => change.mutate(false)}
              disabled={change.isPending}
              aria-label={t("kbApproval.revokeAgent", { agent: label, defaultValue: "Take back the approval of {{agent}}" })}
              data-testid={`rag-revoke-${approval.agentId}-${approval.version}`}
            >
              {t("kbApproval.revoke", "Take back")}
            </Button>
          )}
        </span>
      </div>
      <AgentApprovalSummary approval={approval} />
      {error && (
        <p className="text-xs text-destructive" role="alert">
          {error}
        </p>
      )}
    </li>
  );
}
