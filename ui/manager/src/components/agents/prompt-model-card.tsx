import { useQueries } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { AlertCircle, Pencil, Sparkles, Eye } from "lucide-react";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { Button } from "@eddi/ui";
import { getWorkflow, type WorkflowExtension } from "@eddi/app-kit/lib/api/workflows";
import { getResource, getResourceType } from "@eddi/app-kit/lib/api/resources";
import { getResourceSlugForExtension, getResourceSlugForStep } from "@eddi/app-kit/lib/api/extensions";
import { getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";
import { BUILT_IN_TOOLS, type LlmConfig, type LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { modelParamSpec } from "@/components/editors/llm/model-params";
import { buildStepResourceLink } from "@/lib/workflow-step-links";
import { stepResourceRef, useStepResourceNames } from "@/hooks/use-step-resource-names";
import { isForbidden } from "@/lib/access";

interface LlmStep {
  workflowId: string;
  workflowVersion: number;
  step: WorkflowExtension;
  /** Undefined for a step that carries its configuration inline. */
  ref: { id: string; version: number } | null;
}

function stepSlug(step: WorkflowExtension): string | undefined {
  return getResourceSlugForStep(step) ?? getResourceSlugForExtension(step.type);
}

/**
 * The thing most visits are for: which model the agent talks to, what it is told
 * and what it can use — read from the SAVED agent, because the editor the button
 * opens cascades from the saved workflow versions.
 */
export function PromptModelCard({
  agentId,
  agentVersion,
  workflowUris,
  workflowsEdited,
  readOnly,
}: {
  agentId: string;
  agentVersion: number;
  workflowUris: string[];
  /** The page holds unsaved workflow changes this card does not reflect. */
  workflowsEdited: boolean;
  readOnly: boolean;
}) {
  const { t } = useTranslation();
  const refs = workflowUris.flatMap((uri) => {
    const ref = stepResourceRef(uri);
    return ref ? [ref] : [];
  });

  const workflows = useQueries({
    queries: refs.map(({ id, version }) => ({
      queryKey: ["workflows", id, version],
      queryFn: () => getWorkflow(id, version),
      retry: false,
    })),
  });

  const llmSteps: LlmStep[] = workflows.flatMap((query, i) => {
    const steps = query.data?.workflowSteps ?? [];
    return steps
      .filter((step) => stepSlug(step) === "llm")
      .map((step) => ({
        workflowId: refs[i]!.id,
        workflowVersion: refs[i]!.version,
        step,
        ref: stepResourceRef(step.config?.uri),
      }));
  });

  // API-call and MCP steps become tools by default, and the server looks for them
  // in every workflow of the agent, not only the one with the LLM step.
  const stepKinds = new Set(workflows.flatMap((q) => (q.data?.workflowSteps ?? []).map(stepSlug)));

  const llmType = getResourceType("llm")!;
  const configs = useQueries({
    queries: llmSteps.map(({ ref }) => ({
      queryKey: ["resources", "llm", ref?.id, ref?.version],
      queryFn: () => getResource<LlmConfig>(llmType, ref!.id, ref!.version),
      enabled: !!ref,
      retry: false,
    })),
  });
  const names = useStepResourceNames(llmSteps.map((s) => s.step));

  const loading = workflows.some((q) => q.isPending);
  const failed = workflows.filter((q) => q.isError);
  const single = llmSteps.length === 1;

  return (
    <section className="rounded-xl border bg-card shadow-sm" data-testid="prompt-model-card">
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border p-5">
        <h2 className="flex items-center gap-2 text-lg font-semibold text-foreground">
          <Sparkles className="h-5 w-5 text-primary" aria-hidden="true" />
          {t("agentDetail.promptModel.title", "Prompt & model")}
        </h2>
      </div>
      <div className="space-y-4 p-5">
        {workflowsEdited && (
          <p className="text-xs text-muted-foreground" data-testid="prompt-model-unsaved">
            {t("agentDetail.promptModel.unsaved", "Shows the saved workflows. Save to see your changes here.")}
          </p>
        )}
        {loading && (
          <div className="space-y-2" data-testid="prompt-model-loading">
            <Skeleton className="h-4 w-40" />
            <Skeleton className="h-12 w-full" />
          </div>
        )}
        {failed.length > 0 && (
          <Problem
            testId="prompt-model-error"
            text={
              failed.every((q) => isForbidden(q.error))
                ? t("agentDetail.promptModel.forbidden", "You do not have access to this configuration.")
                : t("agentDetail.promptModel.loadError", "The configuration could not be loaded.")
            }
            onRetry={
              failed.every((q) => isForbidden(q.error)) ? undefined : () => failed.forEach((q) => void q.refetch())
            }
          />
        )}
        {!loading && refs.length === 0 && (
          <p className="text-sm text-muted-foreground" data-testid="prompt-model-no-workflow">
            {t("agentDetail.promptModel.noWorkflow", "This agent has no workflow yet, so it has no model and no prompt.")}
          </p>
        )}
        {!loading && failed.length === 0 && refs.length > 0 && llmSteps.length === 0 && (
          <p className="text-sm text-muted-foreground" data-testid="prompt-model-no-llm">
            {t("agentDetail.promptModel.noLlm", "This agent has no LLM step: it answers with rules and fixed outputs.")}{" "}
            <Link
              to={`/manage/workflowview/${refs[0]!.id}?version=${refs[0]!.version}&agentId=${agentId}&agentVer=${agentVersion}`}
              className="text-primary underline-offset-2 hover:underline"
              data-testid="prompt-model-workflow-link"
            >
              {t("agentDetail.promptModel.openWorkflow", "Open the workflow")}
            </Link>
          </p>
        )}

        {llmSteps.map((llm, i) => {
          const query = configs[i]!;
          const uri = typeof llm.step.config?.uri === "string" ? llm.step.config.uri : "";
          const link =
            uri && llm.ref
              ? buildStepResourceLink(uri, {
                  workflowId: llm.workflowId,
                  workflowVersion: llm.workflowVersion,
                  agentId,
                  agentVer: String(agentVersion),
                })
              : null;
          const inline = !llm.ref ? (llm.step.config as unknown as LlmConfig) : undefined;
          const tasks = (query.data ?? inline)?.tasks ?? [];
          const name = llm.ref ? names.get(llm.ref.id) : undefined;
          return (
            <div key={`${llm.workflowId}-${i}`} className="space-y-3 rounded-lg border border-border p-4" data-testid="prompt-model-step">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <p className="text-sm font-semibold text-foreground">
                  {name ?? (single ? "" : t("agentDetail.promptModel.step", { n: i + 1, defaultValue: "LLM step {{n}}" }))}
                </p>
                {link ? (
                  <Button asChild size="sm" variant={single ? "primary" : "outline"}>
                    <Link to={link} data-testid="prompt-model-edit">
                      {readOnly ? <Eye aria-hidden="true" /> : <Pencil aria-hidden="true" />}
                      {readOnly
                        ? t("agentDetail.promptModel.view", "View prompt & model")
                        : t("agentDetail.promptModel.edit", "Edit prompt & model")}
                    </Link>
                  </Button>
                ) : (
                  <Link
                    to={`/manage/workflowview/${llm.workflowId}?version=${llm.workflowVersion}&agentId=${agentId}&agentVer=${agentVersion}`}
                    className="text-xs text-primary underline-offset-2 hover:underline"
                    data-testid="prompt-model-inline-link"
                  >
                    {t("agentDetail.promptModel.inline", "Configured inside the workflow. Open the workflow")}
                  </Link>
                )}
              </div>
              {llm.ref && query.isPending && <Skeleton className="h-12 w-full" />}
              {query.isError && (
                <Problem
                  testId="prompt-model-error"
                  text={
                    isForbidden(query.error)
                      ? t("agentDetail.promptModel.forbidden", "You do not have access to this configuration.")
                      : t("agentDetail.promptModel.loadError", "The configuration could not be loaded.")
                  }
                  onRetry={isForbidden(query.error) ? undefined : () => void query.refetch()}
                />
              )}
              {tasks.map((task, n) => (
                <TaskSummary
                  key={task.id ?? n}
                  task={task}
                  hasApiCalls={stepKinds.has("apicalls")}
                  hasMcpCalls={stepKinds.has("mcpcalls")}
                />
              ))}
            </div>
          );
        })}
      </div>
    </section>
  );
}

function Problem({ text, onRetry, testId }: { text: string; onRetry?: () => void; testId: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-center gap-2 text-sm text-destructive" role="alert" data-testid={testId}>
      <AlertCircle className="h-4 w-4" aria-hidden="true" />
      {text}
      {onRetry && (
        <Button size="sm" variant="outline" onClick={onRetry} data-testid={`${testId}-retry`}>
          {t("common.retry", "Retry")}
        </Button>
      )}
    </div>
  );
}

/**
 * One task of an LLM step. Only the provider, model and system prompt are read
 * from the parameters: the rest can hold credentials.
 */
function TaskSummary({ task, hasApiCalls, hasMcpCalls }: { task: LlmTask; hasApiCalls: boolean; hasMcpCalls: boolean }) {
  const { t } = useTranslation();
  const model = task.parameters?.[modelParamSpec(task.type).modelKey];
  const prompt = task.parameters?.systemMessage?.trim();
  const provider = getProviderConfig(task.type ?? "")?.name ?? task.type;

  const tools: string[] = [];
  if (task.enableBuiltInTools) {
    const listed = task.builtInToolsWhitelist?.length;
    tools.push(
      listed
        ? t("agentDetail.promptModel.builtIn", { n: listed, total: BUILT_IN_TOOLS.length, defaultValue: "Built-in tools: {{n}} of {{total}}" })
        : t("agentDetail.promptModel.builtInAll", "All built-in tools"),
    );
  }
  // `task.tools` is left out: the server no longer resolves those legacy entries.
  if (task.a2aAgents?.length) {
    tools.push(t("agentDetail.promptModel.a2a", { n: task.a2aAgents.length, defaultValue: "Remote agents: {{n}}" }));
  }
  if (hasApiCalls && task.enableHttpCallTools !== false) {
    tools.push(t("agentDetail.promptModel.workflowApi", "The workflow's API calls"));
  }
  if (hasMcpCalls && task.enableMcpCallTools !== false) {
    tools.push(t("agentDetail.promptModel.workflowMcp", "The workflow's MCP tools"));
  }

  return (
    <dl className="space-y-1.5 text-sm" data-testid="prompt-model-task">
      <div className="flex flex-wrap gap-x-6 gap-y-1">
        <Field label={t("agentDetail.promptModel.provider", "Provider")}>
          {provider ?? t("agentDetail.promptModel.notSet", "Not set")}
        </Field>
        <Field label={t("agentDetail.promptModel.model", "Model")}>
          <bdi dir="ltr" className="break-all font-mono text-xs">
            {model || t("agentDetail.promptModel.notSet", "Not set")}
          </bdi>
        </Field>
      </div>
      <Field label={t("agentDetail.promptModel.prompt", "System prompt")} block>
        {prompt ? (
          <span className="line-clamp-3 whitespace-pre-line break-words" dir="auto">
            {prompt}
          </span>
        ) : (
          <span className="text-muted-foreground">{t("agentDetail.promptModel.noPrompt", "No system prompt")}</span>
        )}
      </Field>
      <Field label={t("agentDetail.promptModel.tools", "Tools")} block>
        {tools.length > 0 ? tools.join(" · ") : t("agentDetail.promptModel.noTools", "No tools")}
      </Field>
    </dl>
  );
}

function Field({ label, children, block = false }: { label: string; children: React.ReactNode; block?: boolean }) {
  return (
    <div className={block ? "space-y-0.5" : "flex items-baseline gap-2"}>
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="min-w-0 text-foreground">{children}</dd>
    </div>
  );
}

