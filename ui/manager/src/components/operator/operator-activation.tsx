import { useEffect, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, Info, Loader2, Sparkles, ShieldCheck, ShieldAlert, Lock, Unlock } from "lucide-react";
import { Button } from "@eddi/ui";
import { Badge } from "@eddi/ui";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { ModelCombobox } from "@/components/shared/model-combobox";
import { LLM_PROVIDERS, getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";
import { SELF_HOSTED_EXAMPLES, SELF_HOSTED_PROVIDER_ID, getProviderRegions } from "@eddi/app-kit/lib/llm-provider-catalog";
import { ProviderRegionSelect, ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import {
  MODEL_SUGGESTIONS,
  acceptsOptionalApiKey,
  AZURE_EXAMPLE_BASE_URL,
  isBaseUrlRequired,
  isProvisionableBySetup,
  provisionableProviderOr,
  supportsBaseUrl,
} from "@eddi/app-kit/lib/model-suggestions";
import { useSecrets, useVaultHealth } from "@eddi/app-kit/hooks/use-secrets";
import { grantsAllAgents } from "@eddi/app-kit/lib/api/secrets";
import { useAuth } from "@eddi/app-kit/hooks/use-auth";
import { usePlatformSelfUrl } from "@/hooks/use-operator";
import {
  safetyPreambleForScope,
  defaultOperatorPromptBody,
} from "@/lib/operator/system-prompt";
import {
  endpointsForScope,
  isWriteScopeAvailable,
  type OperatorScope,
} from "@/lib/operator/tool-scopes";
import { extractVaultKeyName, toVaultRef } from "@/lib/operator/vault-ref";
import { isOriginOnlyBaseUrl, normalizeBaseUrl, type OperatorConfig, type OperatorAuthMode } from "@/lib/api/operator";
import { UnusualEndpointNote } from "@/components/operator/operator-settings-list";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import type { ActivationStage } from "@/hooks/use-operator";
import { cn } from "@eddi/app-kit/lib/utils";

interface OperatorActivationProps {
  initial: OperatorConfig;
  stage: ActivationStage;
  error: string | null;
  onActivate: (config: OperatorConfig, apiKey: string, baseUrl?: string) => void;
  onCancel?: () => void;
}

type Step = "model" | "review";

export function OperatorActivation({
  initial,
  stage,
  error,
  onActivate,
  onCancel,
}: OperatorActivationProps) {
  const { t } = useTranslation();
  const { method } = useAuth();
  const { data: vaultHealth } = useVaultHealth();

  const [step, setStep] = useState<Step>("model");
  // A stored provider the setup flow no longer offers falls back to the first
  // one that it does, with that provider's default model and no carried key.
  const initialProvider = provisionableProviderOr(initial.provider, LLM_PROVIDERS[0].id);
  const keepsStoredProvider = initialProvider === initial.provider;
  const [provider, setProvider] = useState(initialProvider);
  const [model, setModel] = useState(
    keepsStoredProvider ? initial.model : (getProviderConfig(initialProvider)?.defaultModel ?? ""),
  );
  // Seeded from the stored vault key *name* so reconfiguring (e.g. switching
  // model) does not demand a credential the vault already holds. Plain-text
  // keys are not stored, so those still have to be re-entered.
  const [apiKey, setApiKey] = useState(
    keepsStoredProvider && initial.credentialKey ? toVaultRef(initial.credentialKey) : "",
  );
  // Seeded from the stored config so reconfiguring keeps the region / endpoint the
  // operator was activated with instead of silently falling back to the default —
  // unless the stored provider fell back above, whose endpoint is not this one's.
  const [baseUrl, setBaseUrl] = useState(keepsStoredProvider ? (initial.llmBaseUrl ?? "") : "");
  /**
   * Keeps the endpoint field of a provider that needs none on screen once there
   * was something in it, so that emptying it does not take it away mid-edit.
   */
  const [endpointShown, setEndpointShown] = useState(false);
  /**
   * The address EDDI can reach ITSELF at — what the generated tools will target.
   *
   * Surfaced as a field at all because the value that broke a staging deployment
   * (`window.location.origin`, the browser's address) was never visible anywhere:
   * the operator reported itself deployed and gate-verified while every tool call
   * failed on connect. Prefilled from the backend below rather than left blank —
   * an admin should have to touch this only when the server's own answer is wrong.
   */
  const [apiBaseUrl, setApiBaseUrl] = useState(initial.apiBaseUrl ?? "");
  const [apiBaseUrlTouched, setApiBaseUrlTouched] = useState(false);
  const { data: selfUrl, isLoading: selfUrlLoading, isError: selfUrlFailed } = usePlatformSelfUrl();
  useEffect(() => {
    // Fills a BLANK, untouched field and nothing else. All three conditions are
    // load-bearing: a value carried in from a previous activation and a value the
    // admin typed are both deliberate choices, and the emptiness check is what
    // makes this safe against the race — the query resolves after mount, so an
    // admin who types immediately would otherwise have the answer appended to
    // (or dropped on top of) what they wrote.
    if (apiBaseUrlTouched || initial.apiBaseUrl || apiBaseUrl) return;
    if (selfUrl?.baseUrl) setApiBaseUrl(selfUrl.baseUrl);
  }, [selfUrl, apiBaseUrlTouched, initial.apiBaseUrl, apiBaseUrl]);
  const [environment, setEnvironment] = useState(initial.environment);
  // With authentication on, "No credentials" cannot work (every tool call would be
  // refused, and the form blocks it), so a FIRST activation preselects the choice
  // that does: every other value on the form is the administrator's own there. A
  // stored configuration is not. "Your identity" hands the administrator's reads to
  // whatever model endpoint it names, so it is preselected only where it was stored,
  // and never on settings that came from an adopted agent.
  const [authMode, setAuthMode] = useState<OperatorAuthMode>(() => {
    if (initial.adopted) return "none";
    return method === "keycloak" && initial.authMode === "none" && !initial.agentId
      ? "caller-identity"
      : initial.authMode;
  });

  const providerConfig = getProviderConfig(provider);
  const needsKey = providerConfig?.needsKey ?? true;
  // A self-hosted server takes a key only if it checks one: offered, never required.
  const optionalKey = acceptsOptionalApiKey(provider);
  const baseUrlRequired = isBaseUrlRequired(provider);
  // An endpoint in the form is always in a field. It used to have one only for a
  // provider that needs it, and any other was submitted without being shown.
  const showEndpoint = baseUrlRequired || endpointShown || Boolean(baseUrl.trim());
  // The same for a key stored with a provider that takes none.
  const showKey = needsKey || optionalKey || Boolean(apiKey);
  const suggestions = useMemo(() => MODEL_SUGGESTIONS[provider] ?? [], [provider]);
  const vaultDown = vaultHealth != null && vaultHealth.available === false;
  /*
   * The picked model key, when its grant is narrowed. The operator agent is
   * created by activation, so it cannot be on that grant yet — said up front,
   * so the grant question that follows is expected rather than a surprise.
   */
  const { data: vaultSecrets } = useSecrets("default");
  const pickedKeyName = extractVaultKeyName(apiKey);
  const pickedKeyRestricted = Boolean(
    pickedKeyName &&
      vaultSecrets?.some((secret) => secret.keyName === pickedKeyName && !grantsAllAgents(secret.allowedAgents)),
  );
  const oidcEnabled = method === "keycloak";
  const busy = stage !== "idle" && stage !== "done";

  // Provisioning is the LONG wait now that the LLM connection checks run in
  // the background after activation (setup-api builds and deploys the whole
  // agent). A static phrase there reads as frozen — rotate through wait
  // phrases every few seconds so the indicator keeps visibly moving.
  const isLongStage = stage === "provisioning";
  const [waitTick, setWaitTick] = useState(0);
  useEffect(() => {
    setWaitTick(0);
    if (!isLongStage) return;
    const id = setInterval(() => setWaitTick((n) => n + 1), 5000);
    return () => clearInterval(id);
  }, [stage, isLongStage]);
  const stageLabel = useMemo(() => {
    const base = t(`operator.stage.${stage}`);
    if (!isLongStage || waitTick === 0) return base;
    const extras = [
      t("operator.stage.longWait1", "The operator agent is being built and deployed — this is the longest step…"),
      t("operator.stage.longWait2", "Wiring up tools and the approval gate on the new agent…"),
      t("operator.stage.longWait3", "Still working — deployment can take a while on a busy platform…"),
    ];
    return extras[(waitTick - 1) % extras.length]!;
  }, [stage, isLongStage, waitTick, t]);

  /**
   * Whether `read_write` can be offered at all — false only while the write
   * allow-list is empty. The heavy preconditions this used to carry (verified
   * gate, caller-identity auth) are now proven by activation itself about the
   * agent actually being provisioned: the gate is read back from the new
   * document, and the write canary refuses to leave the operator deployed
   * unless a real write provably paused. See `isWriteScopeAvailable`'s doc
   * comment for the full reasoning.
   *
   * A module constant in practice, but read once here so the fallback below
   * (`read_only` when unavailable) stays wired to the same seam.
   */
  const writeScopeAvailable = isWriteScopeAvailable();

  // Defaults to read_write — the operator's whole point is operating the
  // platform, and every write is individually approval-gated anyway. Read-only
  // remains the explicit opt-down.
  const [scope, setScope] = useState<OperatorScope>(() =>
    initial.scope === "read_only" || !writeScopeAvailable ? "read_only" : "read_write",
  );

  const grantedEndpoints = useMemo(() => endpointsForScope(scope), [scope]);
  const safetyPreamble = useMemo(() => safetyPreambleForScope(scope), [scope]);

  /**
   * Seeded with TODAY's default unless the admin had edited the text.
   *
   * This used to be `initial.promptBody || default` — the stored body, whatever
   * it was. Stored is a snapshot from whenever the operator was activated, so
   * every Reconfigure re-provisioned the OLD default and no prompt improvement
   * ever reached an operator that already existed. `promptBodyIsDefault` (set by
   * activation) says whether the stored text is the admin's or just a stale
   * copy of ours; a config from before that flag keeps its text, and the reset
   * button below is how to get the current default.
   */
  const [promptBody, setPromptBody] = useState(
    initial.promptBody && initial.promptBodyIsDefault !== true
      ? initial.promptBody
      : defaultOperatorPromptBody(scope),
  );
  const promptBodyDiffersFromDefault = promptBody !== defaultOperatorPromptBody(scope);
  /**
   * The stored instructions are about to be installed on a NEW agent, exactly as
   * they were saved — by another admin, or before `platform.*` was reserved for
   * admins — so the admin has to say they have read them: the textarea is on screen,
   * but a form can be submitted without looking at it. Editing the text, or
   * resetting it to the default, is a deliberate act on it and lifts the
   * requirement.
   */
  const [storedPromptReviewed, setStoredPromptReviewed] = useState(false);
  const carriesStoredPrompt = Boolean(
    initial.agentId &&
      initial.promptBody &&
      initial.promptBodyIsDefault !== true &&
      promptBody === initial.promptBody &&
      promptBodyDiffersFromDefault,
  );
  const storedPromptUnconfirmed = carriesStoredPrompt && !storedPromptReviewed;

  /**
   * Swaps the editable body to the new scope's default when the admin flips
   * scope — but ONLY while it still exactly equals the CURRENT scope's own
   * default. An admin who has customized the text gets to keep their
   * customization; silently overwriting it because they toggled a radio
   * button would be the kind of surprise this screen exists to avoid. An
   * untouched body always equals its own scope's default and never the other
   * scope's (the two are distinct strings — read_write's is read_only's plus
   * one more section — and nothing else in this component writes `promptBody`
   * outside the textarea's own `onChange`), so this single comparison is
   * sufficient; it does not need to check both defaults.
   */
  function handleScopeChange(next: OperatorScope) {
    if (promptBody === defaultOperatorPromptBody(scope)) {
      setPromptBody(defaultOperatorPromptBody(next));
    }
    setScope(next);
  }

  /**
   * With OIDC on, `none` produces tool calls with no Authorization header, which
   * EDDI rejects — the operator would deploy READY and then fail every lookup.
   * Blocking here is the difference between an honest error and a silent dud.
   */
  const authModeUnusable = oidcEnabled && authMode === "none";

  /**
   * Empty is allowed and means "let activation resolve it" — the resolver asks the
   * backend and only then falls back to the browser origin, with a warning. What is
   * NOT allowed is a value that cannot be a base URL at all, which would be
   * baked into 22 resources before anything noticed.
   */
  // Checked on the normalised value: scheme://host[:port] and nothing else. A
  // path would be prepended to every generated tool's path, a query would
  // swallow it, and credentials would be baked into all of them.
  const apiBaseUrlInvalid = apiBaseUrl.trim().length > 0 && !isOriginOnlyBaseUrl(normalizeBaseUrl(apiBaseUrl));
  /**
   * The server's own answer, normalised the way activation will normalise the
   * field, so the two can be compared. A stored value from an earlier activation
   * wins over the server's answer on reconfigure — so when the deployment has
   * since moved port or set eddi.self.base-url, the field can hold a stale address
   * while the server reports a new one. Saying so is the difference between a
   * reconfigure that fixes the operator and one that re-provisions the old fault.
   */
  const serverBaseUrl = normalizeBaseUrl(selfUrl?.baseUrl);
  const fieldBaseUrl = normalizeBaseUrl(apiBaseUrl);
  const differsFromServer = Boolean(serverBaseUrl && fieldBaseUrl && fieldBaseUrl !== serverBaseUrl);

  const modelStepValid =
    !apiBaseUrlInvalid &&
    Boolean(model.trim()) &&
    (!needsKey || Boolean(apiKey.trim())) &&
    (!baseUrlRequired || Boolean(baseUrl.trim()));

  const canActivate = modelStepValid && !authModeUnusable && !busy && !storedPromptUnconfirmed;

  function handleProviderChange(next: string) {
    setProvider(next);
    const cfg = getProviderConfig(next);
    if (cfg) setModel(cfg.defaultModel);
    // An endpoint belongs to one provider: carried across a switch it would be
    // sent to the wrong vendor, and mostly invisibly (the field only renders for
    // a provider that needs one) — ollama's http://localhost:11434 ended up
    // submitted with openai. So any switch clears it, and switching back to the
    // stored provider restores the stored endpoint.
    setBaseUrl(next === initial.provider && supportsBaseUrl(next) ? (initial.llmBaseUrl ?? "") : "");
    setEndpointShown(false);
    // A key is provider-specific, so carrying it across a provider switch would
    // silently send the wrong credential.
    setApiKey(next === initial.provider && initial.credentialKey ? toVaultRef(initial.credentialKey) : "");
  }

  function handleActivate() {
    onActivate(
      {
        ...initial,
        provider,
        model,
        environment,
        promptBody,
        authMode,
        credentialKey: extractVaultKeyName(apiKey),
        // Trimmed to null rather than "" so `resolveOperatorApiBaseUrl` sees
        // "not set" and asks the backend, instead of provisioning a blank target.
        apiBaseUrl: normalizeBaseUrl(apiBaseUrl) || null,
        // Persisted so a later reconfigure shows (and keeps) the region.
        llmBaseUrl: baseUrl.trim() || null,
        scope,
        // Submitted from this form, so these are the administrator's settings now.
        adopted: undefined,
      },
      apiKey,
      baseUrl.trim() || undefined,
    );
  }

  return (
    <div className="mx-auto max-w-3xl space-y-6">
      <header className="space-y-2">
        <div className="flex items-center gap-3">
          <Sparkles className="h-6 w-6 text-primary" />
          <h1 className="text-2xl font-semibold">{t("operator.activation.title", "Activate the Platform Operator")}</h1>
        </div>
        <p className="text-sm text-muted-foreground">
          {t("operator.activation.subtitle", "Choose the model that will run the operator, review its instructions, and deploy.")}
        </p>
        {scope === "read_write" ? (
          <Badge variant="warning" className="gap-1" data-testid="operator-scope-chip">
            <Unlock className="h-3 w-3" />
            {t("operator.readWriteChip", "Read & write")}
          </Badge>
        ) : (
          <Badge variant="success" className="gap-1" data-testid="operator-scope-chip">
            <Lock className="h-3 w-3" />
            {t("operator.readOnlyChip", "Read-only")}
          </Badge>
        )}
      </header>

      {step === "model" ? (
        <Card>
          <CardHeader>
            <CardTitle>{t("operator.activation.modelStep", "Model")}</CardTitle>
          </CardHeader>
          <CardContent className="space-y-5">
            {initial.adopted && (
              <Notice tone="warning" icon={AlertTriangle} testId="operator-adopted-notice">
                {t(
                  "operator.activation.adoptedNotice",
                  "These settings were read from the agent you adopted, not entered here. Check the model endpoint and the key before you choose how the operator authenticates.",
                )}
              </Notice>
            )}
            <Field label={t("operator.activation.provider", "Provider")} htmlFor="operator-provider">
              <ProviderSelect
                value={provider}
                onChange={handleProviderChange}
                className="h-10 w-full rounded-md border border-input bg-background px-3 text-sm"
                id="operator-provider"
                testId="operator-provider"
                // The operator is provisioned through setup-api, which cannot
                // configure every provider (see isProvisionableBySetup).
                include={isProvisionableBySetup}
              />
            </Field>

            {getProviderRegions(provider).length >= 2 && (
              <Field label={t("llmProviders.region.label", "Region")} htmlFor="operator-region">
                <ProviderRegionSelect
                  provider={provider}
                  baseUrl={baseUrl}
                  onBaseUrlChange={setBaseUrl}
                  hideLabel
                  className="h-10 rounded-md py-0"
                  testId="operator-region"
                />
              </Field>
            )}

            <Field
              label={t("operator.activation.model", "Model")}
              htmlFor="operator-model"
              hint={
                provider === SELF_HOSTED_PROVIDER_ID
                  ? t(
                      "setupWizard.modelHintSelfHosted",
                      "The model id exactly as your server serves it (its /v1/models list). There is no default.",
                    )
                  : undefined
              }
            >
              <ModelCombobox
                value={model}
                onChange={setModel}
                suggestions={suggestions}
                defaultModel={providerConfig?.defaultModel}
                className="h-10 w-full rounded-md border border-input bg-background px-3 font-mono text-sm"
                id="operator-model"
                aria-describedby={provider === SELF_HOSTED_PROVIDER_ID ? "operator-model-hint" : undefined}
                testId="operator-model"
              />
            </Field>

            {showEndpoint && (
              <Field
                label={
                  baseUrlRequired
                    ? t("operator.activation.baseUrl", "Base URL")
                    : t("operator.activation.llmEndpoint", "Model endpoint")
                }
                htmlFor="operator-base-url"
                hint={
                  !baseUrlRequired
                    ? t("operator.activation.endpointHint", "Optional. Leave it empty to use the provider's own address.")
                    : provider === SELF_HOSTED_PROVIDER_ID
                      ? t(
                          "setupWizard.baseUrlHintSelfHosted",
                          "Required — your server's OpenAI API URL, usually ending in /v1. http:// is fine inside your network.",
                        )
                      : provider === "azure-openai"
                        ? t("llmProviders.baseUrl.hintAzure", "Your Azure OpenAI resource endpoint, e.g. {{example}}.", {
                            example: AZURE_EXAMPLE_BASE_URL,
                          })
                        : t("setupWizard.baseUrlHintLocal", "Required — the URL where your local model server is running")
                }
              >
                <input
                  value={baseUrl}
                  onChange={(e) => {
                    setEndpointShown(true);
                    setBaseUrl(e.target.value);
                  }}
                  placeholder={
                    !baseUrlRequired
                      ? undefined
                      : provider === SELF_HOSTED_PROVIDER_ID
                        ? SELF_HOSTED_EXAMPLES.baseUrl
                        : provider === "azure-openai"
                          ? AZURE_EXAMPLE_BASE_URL
                          : "http://localhost:11434"
                  }
                  className="h-10 w-full rounded-md border border-input bg-background px-3 text-sm"
                  id="operator-base-url"
                  aria-describedby="operator-base-url-hint"
                  data-testid="operator-base-url"
                />
                <UnusualEndpointNote
                  config={{ provider, llmBaseUrl: baseUrl }}
                  testId="operator-base-url-unusual"
                />
                {!baseUrlRequired && baseUrl.trim() && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      setEndpointShown(true);
                      setBaseUrl("");
                    }}
                    data-testid="operator-base-url-clear"
                  >
                    {t("operator.activation.endpointClear", "Use the provider's default")}
                  </Button>
                )}
              </Field>
            )}

            {showKey && (
              <Field
                label={
                  optionalKey || !needsKey
                    ? t("operator.activation.apiKeyOptional", "Model API key (optional)")
                    : t("operator.activation.apiKey", "Model API key")
                }
                hint={t("operator.activation.apiKeyHint", "The key for your LLM provider. This is not an {{productName}} credential.")}
                asGroup
              >
                {vaultDown && (
                  <Notice tone="warning" icon={AlertTriangle}>
                    {t("operator.activation.vaultDown", "The secrets vault is unavailable, so keys cannot be stored in it right now. A key entered here is passed through to the backend, which vaults it if it can.")}
                  </Notice>
                )}
                <SecretKeyPicker
                  value={apiKey}
                  onChange={setApiKey}
                  placeholder={t("operator.activation.apiKeyPlaceholder", "Paste your API key, or pick a vault key")}
                  testId="operator-api-key"
                />
                {pickedKeyRestricted && (
                  <Notice tone="info" icon={Lock} testId="operator-key-restricted">
                    {t("operator.activation.keyRestricted", {
                      key: pickedKeyName,
                      defaultValue: "\"{{key}}\" is restricted to specific agents. The operator will be added to the grant of {{key}} — you will be asked to confirm before it is deployed.",
                    })}
                  </Notice>
                )}
              </Field>
            )}

            <Field
              label={t("operator.activation.platformBaseUrl", "Platform base URL")}
              hint={t(
                "operator.activation.platformBaseUrlHint",
                "The address {{productName}} can reach itself at — the operator's tools call it from inside the server, so it is not the address your browser uses. Leave it as prefilled unless you know otherwise.",
              )}
              htmlFor="operator-platform-base-url"
            >
              <input
                value={apiBaseUrl}
                onChange={(e) => {
                  setApiBaseUrlTouched(true);
                  setApiBaseUrl(e.target.value);
                }}
                placeholder={selfUrlLoading ? "…" : "http://127.0.0.1:7070"}
                className="h-10 w-full rounded-md border border-input bg-background px-3 text-sm"
                id="operator-platform-base-url"
                data-testid="operator-platform-base-url"
              />
              {apiBaseUrlInvalid && (
                <Notice tone="error" icon={AlertTriangle} testId="operator-platform-base-url-invalid">
                  {t(
                    "operator.activation.platformBaseUrlInvalid",
                    "This must be an absolute http:// or https:// URL, for example http://127.0.0.1:7070.",
                  )}
                </Notice>
              )}
              {selfUrlFailed && (
                <Notice tone="warning" icon={AlertTriangle} testId="operator-platform-base-url-query-failed">
                  {t(
                    "operator.activation.platformBaseUrlQueryFailed",
                    "The server could not be asked for its own address. Activation will fail unless you enter it here — or reload to try again.",
                  )}
                </Notice>
              )}
              {selfUrl?.source === "unresolved" && (
                <Notice tone="warning" icon={AlertTriangle} testId="operator-platform-base-url-unresolved">
                  {t(
                    "operator.activation.platformBaseUrlUnresolved",
                    "This deployment runs on a random HTTP port and has no eddi.self.base-url, so it cannot say where it can reach itself. Enter the address here.",
                  )}
                </Notice>
              )}
              {!selfUrlLoading && !selfUrlFailed && selfUrl === null && (
                <Notice tone="warning" icon={AlertTriangle} testId="operator-platform-base-url-unknown">
                  {t(
                    "operator.activation.platformBaseUrlUnknown",
                    "This {{productName}} deployment cannot report its own address, so it will fall back to your browser's origin. That is only correct when nothing (no tunnel, port mapping or reverse proxy) sits between your browser and {{productName}} — otherwise enter the address here.",
                  )}
                </Notice>
              )}
              {differsFromServer && (
                <Notice tone="info" icon={Info} testId="operator-platform-base-url-differs">
                  {t(
                    "operator.activation.platformBaseUrlDiffers",
                    "This deployment currently reports its own address as {{serverUrl}}. The value above differs — keep it only if you set it on purpose.",
                    { serverUrl: serverBaseUrl },
                  )}
                </Notice>
              )}
              {selfUrl?.source === "loopback" && !differsFromServer && fieldBaseUrl === serverBaseUrl && (
                <p className="text-xs text-muted-foreground" data-testid="operator-platform-base-url-source">
                  {t(
                    "operator.activation.platformBaseUrlLoopback",
                    "Derived from this deployment's HTTP port. Override it if {{productName}} must be addressed by a service name or through in-process TLS.",
                  )}
                </p>
              )}
            </Field>

            <Field
              label={t("operator.activation.environment", "Environment")}
              hint={t("operator.activation.environmentHint", "Where the operator agent itself runs. It can still read any environment.")}
              htmlFor="operator-environment"
            >
              <select
                value={environment}
                onChange={(e) => setEnvironment(e.target.value)}
                className="h-10 w-full rounded-md border border-input bg-background px-3 text-sm"
                id="operator-environment"
                data-testid="operator-environment"
              >
                <option value="production">production</option>
                <option value="test">test</option>
                <option value="unrestricted">unrestricted</option>
              </select>
            </Field>

            <AuthModeField authMode={authMode} onChange={setAuthMode} oidcEnabled={oidcEnabled} />

            <div className="flex justify-end gap-2 pt-2">
              {onCancel && (
                <Button variant="ghost" onClick={onCancel}>
                  {t("common.cancel", "Cancel")}
                </Button>
              )}
              <Button
                onClick={() => setStep("review")}
                disabled={!modelStepValid}
                data-testid="operator-next"
              >
                {t("common.next", "Next")}
              </Button>
            </div>
          </CardContent>
        </Card>
      ) : (
        <Card>
          <CardHeader>
            <CardTitle>{t("operator.activation.reviewStep", "Prompt & review")}</CardTitle>
          </CardHeader>
          <CardContent className="space-y-5">
            <dl className="grid grid-cols-2 gap-3 text-sm">
              <Summary label={t("operator.activation.provider", "Provider")} value={providerConfig?.name ?? provider} />
              <Summary label={t("operator.activation.model", "Model")} value={model} />
              {baseUrl.trim() && (
                <Summary
                  label={t("operator.activation.llmEndpoint", "Model endpoint")}
                  value={showHiddenCharacters(baseUrl.trim())}
                  testId="operator-review-llm-endpoint"
                />
              )}
              {apiKey.trim() && (
                <Summary
                  label={t("operator.settings.modelKey", "Model key")}
                  // The name of a vault key, never what was pasted.
                  value={pickedKeyName ?? t("operator.settings.keyEntered", "Entered on this form")}
                  testId="operator-review-model-key"
                />
              )}
              <Summary label={t("operator.activation.environment", "Environment")} value={environment} />
              <Summary
                label={t("operator.activation.platformBaseUrl", "Platform base URL")}
                value={apiBaseUrl.trim() || t("operator.activation.platformBaseUrlAuto", "resolved from the server")}
              />
              <Summary
                label={t("operator.activation.authMode", "How the operator authenticates")}
                value={t(`operator.authMode.${authMode}.label`)}
              />
            </dl>

            <ScopeField
              scope={scope}
              writeScopeAvailable={writeScopeAvailable}
              onChange={handleScopeChange}
            />

            <Field
              label={t("operator.activation.safetyPreamble", "Safety rules (not editable)")}
              hint={t("operator.activation.safetyPreambleHint", "Always prepended. It tells the operator to treat everything its tools return as untrusted data.")}
            >
              <pre className="max-h-40 overflow-auto rounded-md border border-border bg-muted/40 p-3 text-xs whitespace-pre-wrap text-muted-foreground">
                {safetyPreamble}
              </pre>
            </Field>

            <Field
              label={t("operator.activation.promptBody", "Operator instructions")}
              hint={t("operator.activation.promptBodyHint", "Edit how the operator introduces itself and how it works. The text is sent as written: curly braces are literal, except the screen-context expressions (such as {context.screen} and {#if context.screen}), which are filled in each turn.")}
              htmlFor="operator-prompt-body"
            >
              <textarea
                value={promptBody}
                onChange={(e) => setPromptBody(e.target.value)}
                rows={10}
                className="w-full rounded-md border border-input bg-background p-3 font-mono text-xs"
                id="operator-prompt-body"
                data-testid="operator-prompt-body"
              />
              {promptBodyDiffersFromDefault && (
                <div className="mt-2 flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                  <span className="flex-1">
                    {t(
                      "operator.activation.promptBodyDiffers",
                      "These instructions differ from the current default — they were edited, or written by an earlier version of the Manager.",
                    )}
                  </span>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => setPromptBody(defaultOperatorPromptBody(scope))}
                    data-testid="operator-prompt-body-reset"
                  >
                    {t("operator.activation.promptBodyReset", "Reset to default")}
                  </Button>
                </div>
              )}
              {carriesStoredPrompt && (
                <label
                  className="mt-2 flex items-start gap-2 rounded-md border border-warning/40 bg-warning/10 p-3 text-xs"
                  data-testid="operator-stored-prompt-confirm"
                >
                  <input
                    type="checkbox"
                    checked={storedPromptReviewed}
                    onChange={(e) => setStoredPromptReviewed(e.target.checked)}
                    data-testid="operator-stored-prompt-confirm-checkbox"
                  />
                  <span>
                    {t(
                      "operator.activation.storedPromptConfirm",
                      "These instructions were carried over from the saved configuration, which anyone who can edit platform settings may have changed. I have read them above and want to install them.",
                    )}
                  </span>
                </label>
              )}
            </Field>

            <Field
              label={t("operator.activation.tools", "Tools it will be given ({{toolCount}})", {
                toolCount: grantedEndpoints.length,
              })}
            >
              <ul className="max-h-32 space-y-1 overflow-auto rounded-md border border-border bg-muted/40 p-3 font-mono text-xs text-muted-foreground">
                {grantedEndpoints.map((e) => (
                  <li key={e}>{e}</li>
                ))}
              </ul>
            </Field>

            {initial.agentId && (
              <Notice tone="warning" icon={AlertTriangle} testId="operator-rebuild-warning">
                {t(
                  "operator.activation.rebuildWarning",
                  "Saving REPLACES the operator: a new agent is built and the current one ({{agentId}}) is undeployed and deleted. Your existing operator conversation will not carry over, and this screen will address the new agent from then on.",
                  { agentId: initial.agentId },
                )}
              </Notice>
            )}

            {error && (
              <Notice tone="error" icon={AlertTriangle} testId="operator-activation-error">
                {error}
              </Notice>
            )}

            {busy && (
              <div
                className="flex items-center gap-2 rounded-md border border-border bg-muted/40 p-3 text-sm"
                data-testid="operator-activation-stage"
                role="status"
                aria-live="polite"
              >
                <Loader2 className="h-4 w-4 animate-spin text-primary" />
                {stageLabel}
              </div>
            )}

            <div className="flex justify-between gap-2 pt-2">
              <Button variant="ghost" onClick={() => setStep("model")} disabled={busy}>
                {t("common.back", "Back")}
              </Button>
              <Button
                onClick={handleActivate}
                disabled={!canActivate}
                data-testid="operator-activate"
              >
                {t("operator.activation.activate", "Activate & deploy")}
              </Button>
            </div>
          </CardContent>
        </Card>
      )}
    </div>
  );
}

/* ─── Scope ─── */

interface ScopeFieldProps {
  scope: OperatorScope;
  /** False only while WRITE_ENDPOINTS is empty — see isWriteScopeAvailable. */
  writeScopeAvailable: boolean;
  onChange: (scope: OperatorScope) => void;
}

/**
 * Selects between read & write (the default) and read-only.
 *
 * Write-first, freely selectable on first activation: the protections that
 * actually matter are not this radio but the per-write approval gate,
 * verified deterministically before activation finishes, plus the background
 * write probe that removes the operator if a real write ever executes without
 * pausing. Read-only is the deliberate opt-down for an admin who wants a
 * purely inspecting operator — not a hurdle to be cleared first.
 */
function ScopeField({ scope, writeScopeAvailable, onChange }: ScopeFieldProps) {
  const { t } = useTranslation();

  return (
    <Field
      label={t("operator.activation.scope.label", "Capability")}
      hint={t("operator.activation.scope.hint", "What the operator is allowed to do. Every write still pauses for your approval — see the safety rules below.")}
      asGroup
      groupRole="radiogroup"
    >
      <div className="space-y-2">
        <label
          className={cn(
            "flex gap-3 rounded-md border p-3 text-sm",
            !writeScopeAvailable
              ? "cursor-not-allowed opacity-60"
              : scope === "read_write"
                ? "cursor-pointer border-primary bg-primary/5"
                : "cursor-pointer border-border",
          )}
        >
          <input
            type="radio"
            name="operator-scope"
            value="read_write"
            checked={scope === "read_write"}
            disabled={!writeScopeAvailable}
            onChange={() => onChange("read_write")}
            className="mt-1"
            data-testid="operator-scope-read_write"
          />
          <span>
            <span className="font-medium">
              {t("operator.activation.scope.readWrite.label", "Read & write")}
              <span className="ms-2 rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-semibold uppercase tracking-wide text-primary">
                {t("operator.activation.scope.default", "Default")}
              </span>
            </span>
            <span className="block text-xs text-muted-foreground">
              {t(
                "operator.activation.scope.readWrite.description",
                "Also lets it create and modify agents and agent teams, deploy, undeploy, disable a runaway schedule, and edit an agent's descriptor — each one paused for your approval first.",
              )}
            </span>
          </span>
        </label>

        <label
          className={cn(
            "flex cursor-pointer gap-3 rounded-md border p-3 text-sm",
            scope === "read_only" ? "border-primary bg-primary/5" : "border-border",
          )}
        >
          <input
            type="radio"
            name="operator-scope"
            value="read_only"
            checked={scope === "read_only"}
            onChange={() => onChange("read_only")}
            className="mt-1"
            data-testid="operator-scope-read_only"
          />
          <span>
            <span className="font-medium">{t("operator.activation.scope.readOnly.label", "Read-only")}</span>
            <span className="block text-xs text-muted-foreground">
              {t("operator.activation.scope.readOnly.description", "Can inspect and explain this deployment. Cannot change anything.")}
            </span>
          </span>
        </label>
      </div>

      {scope === "read_write" && (
        <Notice tone="info" icon={ShieldAlert} testId="operator-scope-write-warning">
          {t(
            "operator.activation.scope.writeWarning",
            "Activation verifies the approval gate against the stored policy before it finishes. A real, harmless test write then runs in the background — if it ever executes without pausing for approval, the operator is removed immediately.",
          )}
        </Notice>
      )}
    </Field>
  );
}

/* ─── Auth mode ─── */

interface AuthModeFieldProps {
  authMode: OperatorAuthMode;
  onChange: (mode: OperatorAuthMode) => void;
  oidcEnabled: boolean;
}

function AuthModeField({ authMode, onChange, oidcEnabled }: AuthModeFieldProps) {
  const { t } = useTranslation();
  const modes: OperatorAuthMode[] = ["none", "caller-identity"];

  return (
    <Field
      label={t("operator.activation.authMode", "How the operator authenticates")}
      hint={t("operator.activation.authModeHint", "The operator calls your {{productName}} admin API. This decides what credentials those calls carry.")}
      asGroup
      groupRole="radiogroup"
    >
      <div className="space-y-2">
        {modes.map((mode) => (
          <label
            key={mode}
            className={cn(
              "flex cursor-pointer gap-3 rounded-md border p-3 text-sm",
              authMode === mode ? "border-primary bg-primary/5" : "border-border",
            )}
          >
            <input
              type="radio"
              name="operator-auth-mode"
              value={mode}
              checked={authMode === mode}
              onChange={() => onChange(mode)}
              className="mt-1"
              data-testid={`operator-auth-${mode}`}
            />
            <span>
              <span className="font-medium">{t(`operator.authMode.${mode}.label`)}</span>
              <span className="block text-xs text-muted-foreground">
                {t(`operator.authMode.${mode}.description`)}
              </span>
            </span>
          </label>
        ))}
      </div>

      {oidcEnabled && authMode === "none" && (
        <Notice tone="error" icon={AlertTriangle} testId="operator-auth-blocked">
          {t("operator.activation.authNoneBlocked", "This deployment has authentication enabled, so unauthenticated tool calls would be rejected. The operator would deploy successfully and then fail every lookup. Choose \"Your identity\" instead.")}
        </Notice>
      )}

      {authMode === "caller-identity" && (
        <Notice tone="info" icon={ShieldCheck}>
          {t("operator.activation.callerIdentityNote", "{{productName}} substitutes your token when it makes the call. It is never stored in the conversation, and is only ever sent back to this deployment.")}
        </Notice>
      )}
    </Field>
  );
}

/* ─── Small presentational helpers ─── */

/**
 * A labelled form row.
 *
 * `htmlFor` binds the label to a single native control, which is what gives
 * that control its accessible name. Composite children (the secret picker, the
 * radio group) have no single element to point at, so they pass `asGroup` and
 * are wrapped in a named group instead — either way the control is never left
 * anonymous to a screen reader.
 */
function Field({
  label,
  hint,
  htmlFor,
  asGroup,
  groupRole = "group",
  children,
}: {
  label: string;
  hint?: string;
  htmlFor?: string;
  asGroup?: boolean;
  groupRole?: "group" | "radiogroup";
  children: React.ReactNode;
}) {
  // Only meaningful when it can actually be referenced by a control.
  const hintId = hint ? `${htmlFor ?? label.replace(/\s+/g, "-").toLowerCase()}-hint` : undefined;
  return (
    <div className="space-y-2">
      <div>
        <label className="text-sm font-medium" htmlFor={htmlFor} id={`${htmlFor ?? label}-label`}>
          {label}
        </label>
        {hint && (
          <p className="text-xs text-muted-foreground" id={hintId}>
            {hint}
          </p>
        )}
      </div>
      {asGroup ? (
        <div role={groupRole} aria-label={label} aria-describedby={hintId} className="space-y-2">
          {children}
        </div>
      ) : (
        children
      )}
    </div>
  );
}

function Summary({ label, value, testId }: { label: string; value: string; testId?: string }) {
  return (
    <div>
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="break-words font-medium" data-testid={testId}>
        {value}
      </dd>
    </div>
  );
}

function Notice({
  tone,
  icon: Icon,
  children,
  testId,
}: {
  tone: "warning" | "error" | "info";
  icon: typeof AlertTriangle;
  children: React.ReactNode;
  testId?: string;
}) {
  return (
    <div
      data-testid={testId}
      role={tone === "error" ? "alert" : "status"}
      className={cn(
        "flex items-start gap-2 rounded-md border p-3 text-sm",
        tone === "error"
          ? "border-destructive/40 bg-destructive/10 text-destructive"
          : tone === "info"
            ? "border-primary/40 bg-primary/5 text-foreground"
            : "border-warn-500/40 bg-warn-500/10 text-warn-700 dark:text-warn-400",
      )}
    >
      <Icon className="mt-0.5 h-4 w-4 shrink-0" />
      <span>{children}</span>
    </div>
  );
}
