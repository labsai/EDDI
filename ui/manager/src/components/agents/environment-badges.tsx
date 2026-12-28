import { useTranslation } from "react-i18next";
import { Server } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { isLiveAtRequestedVersion } from "@eddi/app-kit/lib/deployment-environments";
import type { EnvironmentStatus } from "@eddi/app-kit/lib/api/agents";
import { DeploymentImpactPanel } from "./deployment-impact-panel";
import { envLabels, statusIcons } from "./deployment-status";

/* ─── Environment Status Badges ─── */
export function EnvironmentBadges({
  agentId,
  version,
  statuses,
  onDeploy,
  onUndeploy,
  isBusy,
  blockedTitle,
  readOnly = false,
}: {
  agentId: string;
  version: number;
  statuses: EnvironmentStatus[];
  onDeploy: (env: string) => void;
  onUndeploy: (env: string) => void;
  isBusy: boolean;
  /** Set while deploying is held back (unsaved edits); the reason, as a tooltip. */
  blockedTitle?: string;
  /** The caller may not deploy (below EDIT): statuses only, no deploy/undeploy buttons. */
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const envStatusLabels: Record<string, string> = {
    READY: t("status.deployed", "Deployed"),
    IN_PROGRESS: t("status.deploying", "Deploying..."),
    ERROR: t("status.error", "Error"),
    NOT_FOUND: t("status.notDeployed", "Not deployed"),
  };

  return (
    <section className="overflow-hidden rounded-xl border bg-card shadow-sm" data-testid="env-badges">
      <div className="flex items-center gap-2 border-b border-border px-5 py-3">
        <Server className="h-5 w-5 text-primary" />
        <h2 className="text-sm font-semibold text-foreground">
          {t("agentDetail.environments", "Environments")}
        </h2>
      </div>
      <div className="grid grid-cols-1 gap-0 divide-y divide-border sm:grid-cols-2 sm:divide-x sm:divide-y-0">
        {statuses.map((entry) => {
          const { environment, status, deployedVersion } = entry;
          const conf = statusIcons[status];
          const Icon = conf.icon;
          // The button acts on the version this page shows. An environment
          // live at an OLDER version is shown as deployed (with its version),
          // but its action is Deploy: undeploying the page's version would hit
          // a version that is not running — the backend still answers 202 and
          // disables every schedule of the agent, while the old version keeps
          // serving.
          const isUp = isLiveAtRequestedVersion(entry);
          return (
            <div key={environment} className="flex items-center justify-between gap-3 px-5 py-3">
              <div className="flex items-center gap-2">
                <div className={cn("rounded-full p-1.5", conf.bg)}>
                  <Icon className={cn("h-3.5 w-3.5", conf.color)} />
                </div>
                <div>
                  <p className="text-sm font-medium text-foreground">
                    {t(envLabels[environment] ?? environment)}
                  </p>
                  <p className={cn("text-xs", conf.color)}>
                    {envStatusLabels[status] ?? status}
                    {deployedVersion !== undefined && (
                      <span
                        className="ms-1 tabular-nums opacity-75"
                        data-testid={`env-badge-version-${environment}`}
                        title={t("agents.liveInVersion", "Live in {{environment}} at version {{version}}", {
                          environment: t(envLabels[environment] ?? environment),
                          version: deployedVersion,
                        })}
                      >
                        v{deployedVersion}
                      </span>
                    )}
                  </p>
                </div>
              </div>
              {!readOnly && (
                <button
                  onClick={() => (isUp ? onUndeploy(environment) : onDeploy(environment))}
                  disabled={isBusy || !!blockedTitle}
                  title={blockedTitle}
                  data-testid={`env-toggle-${environment}`}
                  className={cn(
                    "rounded-md px-2.5 py-1 text-xs font-medium transition-colors",
                    isUp
                      ? "bg-destructive/10 text-destructive hover:bg-destructive/20"
                      : "bg-primary/10 text-primary hover:bg-primary/20",
                    (isBusy || blockedTitle) && "cursor-not-allowed opacity-50"
                  )}
                >
                  {isUp ? t("agents.undeploy") : t("agents.deploy")}
                </button>
              )}
            </div>
          );
        })}
      </div>
      {/* What deploying this version does to conversations on the agent's
          other deployed versions. Each panel hides itself when there are none. */}
      <div className="divide-y divide-border border-t border-border empty:hidden">
        {statuses.map(({ environment }) => (
          <DeploymentImpactPanel
            key={environment}
            agentId={agentId}
            version={version}
            environment={environment}
            environmentLabel={t(envLabels[environment] ?? environment)}
          />
        ))}
      </div>
    </section>
  );
}
