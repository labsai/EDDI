import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import type { AgentApproval, ApprovalChange, ApprovalDestination } from "../../lib/api/knowledge-base-approvals";

function changeLabel(t: TFunction, change: ApprovalChange, approval: AgentApproval): string {
  switch (change) {
    case "PROMPT":
      return t("kbApproval.change.prompt", "the prompt");
    case "MODEL":
      return t("kbApproval.change.model", "the model");
    case "MODEL_ADDRESS":
      return t("kbApproval.change.modelAddress", "the address of the model");
    case "MODEL_SETTINGS":
      return t("kbApproval.change.modelSettings", "the settings of the model");
    case "TOOLS":
      return t("kbApproval.change.tools", "the tools and API calls");
    case "WORKFLOW_STEPS":
      return t("kbApproval.change.workflowSteps", "the workflow steps");
    case "STEP_CONTENT":
      return t("kbApproval.change.stepContent", "the content of a workflow step");
    case "KNOWLEDGE_BASES":
      return t("kbApproval.change.knowledgeBases", "the knowledge bases");
    case "AGENT_SETTINGS":
      return t("kbApproval.change.agentSettings", "the settings of the agent");
    case "SNIPPETS_AND_VARIABLES":
      return t("kbApproval.change.values", {
        names: (approval.changedValues ?? []).join(", "),
        defaultValue: "what a prompt snippet or a global variable holds ({{names}})",
      });
    default:
      // A part a newer backend names.
      return change;
  }
}

function destinationLabel(t: TFunction, destination: ApprovalDestination): string {
  const what = [destination.name, destination.address].filter(Boolean).join(", ");
  switch (destination.kind) {
    case "MODEL":
      return t("kbApproval.destination.model", { what, defaultValue: "Model: {{what}}" });
    case "MCP":
      return t("kbApproval.destination.mcp", { what, defaultValue: "MCP server: {{what}}" });
    case "AGENT":
      return t("kbApproval.destination.agent", { what, defaultValue: "Another agent: {{what}}" });
    case "BUILT_IN_TOOLS":
      return destination.name
        ? t("kbApproval.destination.builtInTools", { what, defaultValue: "Built-in tools: {{what}}" })
        : t("kbApproval.destination.allBuiltInTools", "Built-in tools: all of them");
    default:
      return t("kbApproval.destination.api", { what, defaultValue: "API: {{what}}" });
  }
}

/** What the owner decides on: what changed since their last approval, and where the text can go. */
export function AgentApprovalSummary({ approval }: { approval: AgentApproval }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-1 text-xs" data-testid="agent-approval-summary">
      {approval.state === "CHANGED" && approval.changes.length > 0 && (
        <p data-testid="agent-approval-changes">
          {t("kbApproval.changed", {
            version: approval.approvedVersion,
            what: approval.changes.map((change) => changeLabel(t, change, approval)).join(", "),
            defaultValue: "Changed since version {{version}}, which you approved: {{what}}.",
          })}
        </p>
      )}
      {approval.destinations.length > 0 && (
        <>
          <p className="text-muted-foreground">
            {t("kbApproval.destinations", "What it finds in your documents can go to:")}
          </p>
          <ul className="list-disc ps-4" data-testid="agent-approval-destinations">
            {approval.destinations.map((destination) => (
              <li key={`${destination.kind}/${destination.name}/${destination.address}`}>
                {destinationLabel(t, destination)}
              </li>
            ))}
          </ul>
          {approval.destinations.some((destination) => destination.kind === "BUILT_IN_TOOLS") && (
            <p className="text-muted-foreground" data-testid="agent-approval-built-in-tools">
              {t(
                "kbApproval.builtInTools",
                "Built-in tools such as web search, fetching pages or sending mail can send text out too.",
              )}
            </p>
          )}
        </>
      )}
      {approval.problem && (
        <p className="text-warning" data-testid="agent-approval-problem">
          {approval.problem}
        </p>
      )}
    </div>
  );
}
