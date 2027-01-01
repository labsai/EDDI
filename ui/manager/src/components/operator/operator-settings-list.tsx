import { useTranslation } from "react-i18next";
import { getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import { isUnusualModelEndpoint } from "@/lib/operator/model-endpoint";
import type { OperatorConfig } from "@/lib/api/operator";

/**
 * The settings of an operator configuration an administrator has to see before
 * they are stored or carried over, with the one that decides where everything
 * the operator reads is sent — the model endpoint — first.
 */
export function OperatorSettingsList({ config, testId }: { config: OperatorConfig; testId: string }) {
  const { t } = useTranslation();
  const rows: { id: string; label: string; value: string; mono?: boolean }[] = [
    {
      id: "llm-endpoint",
      label: t("operator.activation.llmEndpoint", "Model endpoint"),
      value: config.llmBaseUrl?.trim() || t("operator.settings.endpointDefault", "Provider's default"),
      mono: Boolean(config.llmBaseUrl?.trim()),
    },
    {
      id: "provider",
      label: t("operator.activation.provider", "Provider"),
      value: getProviderConfig(config.provider)?.name ?? config.provider,
    },
    { id: "model", label: t("operator.activation.model", "Model"), value: config.model },
    {
      id: "model-key",
      label: t("operator.settings.modelKey", "Model key"),
      value: config.credentialKey ?? t("operator.settings.noKey", "None stored"),
      mono: Boolean(config.credentialKey),
    },
    {
      id: "platform-base-url",
      label: t("operator.activation.platformBaseUrl", "Platform base URL"),
      value: config.apiBaseUrl ?? t("operator.status.platformBaseUrlUnknown", "not recorded"),
      mono: Boolean(config.apiBaseUrl),
    },
    { id: "environment", label: t("operator.activation.environment", "Environment"), value: config.environment },
    {
      id: "scope",
      label: t("operator.activation.scope.label", "Capability"),
      value:
        config.scope === "read_write"
          ? t("operator.readWriteChip", "Read & write")
          : t("operator.readOnlyChip", "Read-only"),
    },
    {
      id: "auth-mode",
      label: t("operator.activation.authMode", "How the operator authenticates"),
      value: t(`operator.authMode.${config.authMode}.label`),
    },
  ];
  return (
    <div className="space-y-2" data-testid={testId}>
      <dl className="space-y-1 text-sm">
        {rows.map((row) => (
          <div key={row.id} className="flex justify-between gap-3">
            <dt className="text-muted-foreground">{row.label}</dt>
            <dd
              className={row.mono ? "break-all text-end font-mono text-xs font-medium" : "text-end font-medium"}
              data-testid={`${testId}-${row.id}`}
            >
              {showHiddenCharacters(row.value) || "—"}
            </dd>
          </div>
        ))}
      </dl>
      <UnusualEndpointNote config={config} testId={`${testId}-endpoint-unusual`} />
    </div>
  );
}

/** Says that the stored endpoint is not one the provider needs. Renders nothing for any other. */
export function UnusualEndpointNote({
  config,
  testId,
}: {
  config: Pick<OperatorConfig, "provider" | "llmBaseUrl">;
  testId: string;
}) {
  const { t } = useTranslation();
  if (!isUnusualModelEndpoint(config.provider, config.llmBaseUrl)) return null;
  return (
    <p className="text-xs text-warn-700 dark:text-warn-400" data-testid={testId}>
      {t("operator.settings.endpointUnusual", {
        provider: getProviderConfig(config.provider)?.name ?? config.provider,
        defaultValue:
          "{{provider}} does not normally need an endpoint. Every message, and everything the operator reads, is sent to this address.",
      })}
    </p>
  );
}
