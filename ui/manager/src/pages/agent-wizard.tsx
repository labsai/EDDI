import { useState, useCallback, useId, useMemo, useRef } from "react";
import type { TFunction } from "i18next";
import { isSecretReference, referenceLabel } from "@eddi/app-kit/lib/secret-reference";
import { useTranslation } from "react-i18next";
import {
  Wand2,
  ArrowLeft,
  ArrowRight,
  Check,
  Bot,
  Globe,
  Brain,
  Rocket,
  RefreshCw,
  Upload,
  Link as LinkIcon,
  FileCode2,
  Sparkles,
  MessageSquarePlus,
  BarChart3,
  Wrench,
  ChevronDown,
  AlertCircle,
  CheckCircle2,
  ExternalLink,
  ListFilter,
  Info,
  KeyRound,
  Shapes,
  IdCard,
  ClipboardCheck,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { Button } from "@eddi/ui";
import { useSetupAgent, useCreateApiAgent } from "@eddi/app-kit/hooks/use-agent-setup";
import { useDeployWithGrants, isGrantFailure, type DeployWithGrantsOutcome } from "@eddi/app-kit/hooks/use-deploy-with-grants";
import { deployFailureMessage, reportDeployOutcome, showDeployWarning } from "@eddi/app-kit/lib/deploy-outcome";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { type DeploymentFailure } from "@eddi/app-kit/lib/api/agents";
import {
  getProviderConfig,
  type SetupAgentRequest,
  type CreateApiAgentRequest,
  type SetupResult,
  resolveSetupVersion,
} from "@eddi/app-kit/lib/api/agent-setup";
import {
  MODEL_SUGGESTIONS,
  acceptsOptionalApiKey,
  AZURE_EXAMPLE_BASE_URL,
  acceptsOptionalToken,
  isBaseUrlRequired,
  isProvisionableBySetup,
  supportsBaseUrl,
} from "@eddi/app-kit/lib/model-suggestions";
import { ModelCombobox } from "@/components/shared/model-combobox";
import {
  SELF_HOSTED_EXAMPLES,
  SELF_HOSTED_PROVIDER_ID,
  getApiKeyUrl,
  getDefaultBaseUrl,
  getKeyPlaceholder,
} from "@eddi/app-kit/lib/llm-provider-catalog";
import { ProviderRegionSelect, ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { BUILT_IN_TOOLS } from "@eddi/app-kit/components/editors/llm/types";
import { readCapped } from "@/lib/read-capped";
import { useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";

/* ================================================================
   Types & Constants
   ================================================================ */

type WizardMode = "standard" | "api";

interface WizardState {
  mode: WizardMode | "";
  // Shared
  name: string;
  systemPrompt: string;
  // LLM
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
  // Standard-specific
  introMessage: string;
  enableBuiltInTools: boolean;
  builtInToolsWhitelist: string;
  enableQuickReplies: boolean;
  enableSentimentAnalysis: boolean;
  // API-specific
  openApiSpec: string;
  apiBaseUrl: string;
  apiAuth: string;
  endpoints: string;
  specInputMode: "url" | "file" | "paste";
  specUrl: string;
  // Deploy target, used by "Create & Deploy". Whether to deploy at all is the
  // button the user presses, not a separate switch that could disagree with it.
  environment: string;
}

const INITIAL_STATE: WizardState = {
  mode: "",
  name: "",
  systemPrompt: "",
  provider: "anthropic",
  // Prefilled with the provider's default so the Model step is never a blank
  // field that blocks Next while its own placeholder suggests a value.
  model: getProviderConfig("anthropic")?.defaultModel ?? "",
  apiKey: "",
  baseUrl: "",
  introMessage: "",
  enableBuiltInTools: false,
  builtInToolsWhitelist: "",
  enableQuickReplies: false,
  enableSentimentAnalysis: false,
  openApiSpec: "",
  apiBaseUrl: "",
  apiAuth: "",
  endpoints: "",
  specInputMode: "url",
  specUrl: "",
  // Test, not production: a wizard-created agent has never been tried, and
  // deploying it to production by default put an untested agent live.
  environment: "test",
};


const STEPS_STANDARD = [
  { id: "type", icon: Shapes, label: "Type" },
  { id: "info", icon: IdCard, label: "Identity" },
  { id: "llm", icon: Brain, label: "Model" },
  { id: "features", icon: Wrench, label: "Features" },
  { id: "review", icon: ClipboardCheck, label: "Review" },
] as const;

const STEPS_API = [
  { id: "type", icon: Shapes, label: "Type" },
  { id: "info", icon: IdCard, label: "Identity" },
  { id: "apispec", icon: Globe, label: "API Spec" },
  { id: "llm", icon: Brain, label: "Model" },
  { id: "features", icon: Wrench, label: "Features" },
  { id: "review", icon: ClipboardCheck, label: "Review" },
] as const;

/* ================================================================
   Main Wizard Component
   ================================================================ */

/**
 * True when either side of a provider switch is a named OpenAI-compatible
 * provider. Their base URL is a per-provider endpoint (or a region of it), so
 * carrying it to another provider would send that provider's traffic, and its
 * key, to the wrong host.
 */
function isCompatibleSwitch(from: string, to: string): boolean {
  return getDefaultBaseUrl(from) !== undefined || getDefaultBaseUrl(to) !== undefined;
}

export function AgentWizardPage() {
  const { t } = useTranslation();

  const [currentStep, setCurrentStep] = useState(0);
  const [state, setState] = useState<WizardState>(INITIAL_STATE);
  const [result, setResult] = useState<SetupResult | null>(null);
  const [error, setError] = useState<string>("");

  const setupAgent = useSetupAgent();
  const createApiAgent = useCreateApiAgent();
  const { deploy: deployWithGrants, isRunning: isDeploying } = useDeployWithGrants();
  /** Why the first deploy did not happen — kept so the success view can offer Fix. */
  const [deployFailure, setDeployFailure] = useState<DeploymentFailure | null>(null);
  /** The created agent's version, for that Fix. */
  const [createdVersion, setCreatedVersion] = useState<number>(1);

  const isCreating = setupAgent.isPending || createApiAgent.isPending || isDeploying;
  const steps = state.mode === "api" ? STEPS_API : STEPS_STANDARD;
  const step = steps[currentStep];

  const update = useCallback(
    (patch: Partial<WizardState>) => setState((s) => ({ ...s, ...patch })),
    [],
  );

  // Everything typed here — prompts and API keys included — is lost on browser
  // Back, a sidebar click or a reload until the agent exists. `update` always
  // produces a new object, so identity with the initial state means untouched.
  useUnsavedChangesGuard(state !== INITIAL_STATE && result === null);

  /**
   * What the user typed for each provider they left, so switching back (or on to
   * a provider they already filled in) restores it instead of starting blank.
   * A key stays tied to the provider AND the endpoint it was typed for — it is
   * never carried to another vendor's endpoint, and a remembered key comes back
   * only together with its own base URL. Cleared by "Create another".
   */
  const providerMemory = useRef<Record<string, { model: string; apiKey: string; baseUrl: string }>>({});
  /** Set when a provider switch reset something the user had typed, so it is not silent. */
  const [resetNote, setResetNote] = useState<string[]>([]);

  function handleProviderChange(providerId: string) {
    if (providerId === state.provider) return;
    providerMemory.current[state.provider] = {
      model: state.model,
      apiKey: state.apiKey,
      baseUrl: state.baseUrl,
    };
    const keepsUrl = supportsBaseUrl(providerId) && !isCompatibleSwitch(state.provider, providerId);
    const remembered = providerMemory.current[providerId];
    if (remembered) {
      // A proxy URL carried across two non-compatible providers stays — but only
      // while no key comes back with the provider. A remembered key returns with
      // the endpoint it was typed for: sent with the carried URL, it would go to a
      // host it was never entered for.
      const carryUrl = keepsUrl && state.baseUrl !== "" && remembered.apiKey.trim() === "";
      const droppedUrl =
        !carryUrl && state.baseUrl.trim() !== "" && state.baseUrl !== remembered.baseUrl;
      setResetNote(droppedUrl ? ["baseUrl"] : []);
      update({
        provider: providerId,
        ...remembered,
        baseUrl: carryUrl ? state.baseUrl : remembered.baseUrl,
      });
      return;
    }
    const wasDefaultModel = state.model === (getProviderConfig(state.provider)?.defaultModel ?? "");
    const cleared: string[] = [];
    if (state.model.trim() !== "" && !wasDefaultModel) cleared.push("model");
    if (state.apiKey.trim() !== "") cleared.push("apiKey");
    if (state.baseUrl.trim() !== "" && !keepsUrl) cleared.push("baseUrl");
    setResetNote(cleared);
    update({
      provider: providerId,
      // The new provider's default, not blank: a model id from the previous
      // provider would be rejected, and an empty field blocks Next.
      model: getProviderConfig(providerId)?.defaultModel ?? "",
      // A key is issued by one vendor. Carried across a provider switch it would be
      // sent to another vendor's endpoint — an OpenAI key to DeepSeek, or a Jlama
      // Hugging Face token to OpenAI and back — so any switch clears it (the
      // operator form does the same).
      apiKey: "",
      // A provider with no endpoint hides the field, so a URL left over from
      // the previous provider would be submitted with no way to see or clear
      // it. What the user cannot see, the wizard does not send. The same goes
      // for a named compatible provider's endpoint (see isCompatibleSwitch).
      baseUrl:
        supportsBaseUrl(providerId) && !isCompatibleSwitch(state.provider, providerId)
          ? state.baseUrl
          : "",
    });
  }

  function canProceed(): boolean {
    if (!step) return false;
    switch (step.id) {
      case "type":
        return state.mode !== "";
      case "info":
        return state.name.trim().length > 0 && state.systemPrompt.trim().length > 0;
      case "llm": {
        const prov = getProviderConfig(state.provider);
        if (prov?.needsKey && !state.apiKey.trim()) return false;
        // The field is marked required and the backend has no default to fall
        // back on for a model server the deployment has to name.
        if (isBaseUrlRequired(state.provider) && !state.baseUrl.trim()) return false;
        return state.model.trim().length > 0;
      }
      case "apispec":
        return state.openApiSpec.trim().length > 0;
      case "features":
      case "review":
        return true;
      default:
        return false;
    }
  }

  function handleNext() {
    if (currentStep < steps.length - 1) setCurrentStep(currentStep + 1);
  }

  function handleBack() {
    if (currentStep > 0) setCurrentStep(currentStep - 1);
  }

  async function handleCreate(deploy: boolean) {
    setError("");
    setDeployFailure(null);
    /*
     * Created WITHOUT deploying, then deployed through the grant flow. A vault
     * grant names agent ids, so a brand-new agent is on no grant yet: a setup
     * that deployed in the same call ended, for any restricted key, in a failed
     * first deploy the user could do nothing about. Now the preflight runs on
     * the created agent first and an admin is asked once to add it.
     */
    const wantsDeploy = deploy;
    try {
      let res: SetupResult;
      if (state.mode === "api") {
        const req: CreateApiAgentRequest = {
          agentName: state.name,
          systemPrompt: state.systemPrompt,
          openApiSpec: state.openApiSpec,
          provider: state.provider,
          model: state.model,
          apiKey: state.apiKey || undefined,
          apiBaseUrl: state.apiBaseUrl || undefined,
          // The LLM's OWN endpoint (Ollama, a proxy). The Model step collects it
          // for both modes, but this request never sent it, so an API agent on
          // Ollama was created with the backend's default URL whatever was typed.
          llmBaseUrl: state.baseUrl || undefined,
          apiAuth: state.apiAuth || undefined,
          endpoints: state.endpoints || undefined,
          enableQuickReplies: state.enableQuickReplies || undefined,
          enableSentimentAnalysis: state.enableSentimentAnalysis || undefined,
          deploy: false,
          environment: state.environment,
        };
        res = await createApiAgent.mutateAsync(req);
      } else {
        const req: SetupAgentRequest = {
          name: state.name,
          systemPrompt: state.systemPrompt,
          provider: state.provider,
          model: state.model,
          apiKey: state.apiKey || undefined,
          baseUrl: state.baseUrl || undefined,
          introMessage: state.introMessage || undefined,
          enableBuiltInTools: state.enableBuiltInTools || undefined,
          builtInToolsWhitelist: state.builtInToolsWhitelist || undefined,
          enableQuickReplies: state.enableQuickReplies || undefined,
          enableSentimentAnalysis: state.enableSentimentAnalysis || undefined,
          deploy: false,
          environment: state.environment,
        };
        res = await setupAgent.mutateAsync(req);
      }
      if (wantsDeploy && res.agentId && res.agentId !== "unknown") {
        res = await deployCreatedAgent(res);
      }
      setResult(res);
      toast.success(t("setupWizard.success", "Agent created successfully!"));
    } catch (err: unknown) {
      const msg =
        err && typeof err === "object" && "message" in err
          ? (err as { message: string }).message
          : t("common.error");
      setError(msg);
      toast.error(msg);
    }
  }

  /**
   * Deploy a just-created agent through the grant flow and fold the outcome
   * into the result the success view renders. Never throws for a refused
   * deploy — the agent exists either way, and the view says what happened.
   */
  async function deployCreatedAgent(res: SetupResult): Promise<SetupResult> {
    const version = await resolveSetupVersion(res);
    setCreatedVersion(version);
    let outcome: DeployWithGrantsOutcome;
    try {
      outcome = await deployWithGrants({
        agentId: res.agentId,
        agentName: res.agentName || state.name,
        version,
        environment: state.environment,
      });
    } catch (err) {
      // The agent exists: show it with the reason rather than leaving the person
      // on Review, where pressing Create again would make a second one.
      return { ...res, deployed: false, deploymentStatus: getErrorMessage(err) };
    }
    if (outcome.kind === "deployed") {
      showDeployWarning(outcome);
      return { ...res, deployed: true, deploymentStatus: outcome.result.status };
    }
    if (outcome.kind === "cancelled") {
      if (outcome.failure) setDeployFailure(outcome.failure);
      return {
        ...res,
        deployed: false,
        deploymentStatus: t("grantRequired.cancelled", "Not deployed — the vault key was not granted."),
      };
    }
    if (outcome.failure) setDeployFailure(outcome.failure);
    return { ...res, deployed: false, deploymentStatus: deployFailureMessage(outcome, t) };
  }

  async function handleFixDeploy() {
    if (!result || !isGrantFailure(deployFailure)) return;
    const options = {
      agentId: result.agentId,
      agentName: result.agentName,
      version: createdVersion,
      environment: state.environment,
    };
    // Through the hook, not fixGrantAndRedeploy: isDeploying then disables Fix
    // while it runs, and the agent queries refresh afterwards.
    let outcome: DeployWithGrantsOutcome;
    try {
      outcome = await deployWithGrants({ ...options, failure: deployFailure });
    } catch (err) {
      toast.error(getErrorMessage(err));
      return;
    }
    reportDeployOutcome(outcome, options, t);
    if (outcome.kind === "deployed") {
      setDeployFailure(null);
      setResult({ ...result, deployed: true, deploymentStatus: outcome.result.status });
    }
  }

  // ---- Success state ----
  if (result) {
    return (
      <div className="mx-auto max-w-2xl space-y-8">
        <div className="rounded-2xl border border-emerald-500/30 bg-card p-8 text-center shadow-lg">
          <div className="mx-auto mb-4 flex h-16 w-16 items-center justify-center rounded-full bg-emerald-500/10">
            <CheckCircle2 className="h-8 w-8 text-emerald-500" />
          </div>
          <h2 className="text-2xl font-bold text-foreground">
            {t("setupWizard.agentCreated", "Agent Created!")}
          </h2>
          <p className="mt-2 text-muted-foreground">
            {result.agentName} — {result.provider}/{result.model}
          </p>

          {result.deployed && (
            <div className="mt-3 inline-flex items-center gap-1.5 rounded-full bg-emerald-500/10 px-3 py-1 text-sm font-medium text-emerald-600 dark:text-emerald-400">
              <CheckCircle2 className="h-3.5 w-3.5" />
              {t("setupWizard.deployed", "Deployed")} — {result.deploymentStatus}
            </div>
          )}
          {result.deployed === false && result.deploymentStatus && (
            <div
              className="mt-3 inline-flex items-center gap-1.5 rounded-full bg-warn-500/10 px-3 py-1 text-sm font-medium text-warn-600 dark:text-warn-400"
              data-testid="wizard-deploy-status"
            >
              <AlertCircle className="h-3.5 w-3.5" />
              {result.deploymentStatus}
            </div>
          )}
          {result.deployed === false && isGrantFailure(deployFailure) && (
            <div className="mt-2">
              <Button
                size="sm"
                variant="outline"
                onClick={() => void handleFixDeploy()}
                disabled={isDeploying}
                data-testid="wizard-deploy-fix"
              >
                {t("grantRequired.fix", "Fix")}
              </Button>
            </div>
          )}

          {/* Backend-authored, so rendered verbatim: the picker above lists every
              vault key, including ones that do not exist any more and ones granted
              only to other agents, and this is the one place the user learns that
              the agent they just created cannot use its credential. */}
          {typeof result.resources?.vaultWarning === "string" && (
            <p
              className="mx-auto mt-3 max-w-md text-start text-xs text-warn-700 dark:text-warn-300"
              data-testid="wizard-vault-warning"
            >
              <AlertCircle className="me-1 inline h-3.5 w-3.5 align-text-bottom" />
              {result.resources.vaultWarning}
            </p>
          )}

          {result.apiKeyVaultReference && (
            <div className="mt-4 rounded-lg border border-border bg-secondary/40 px-3 py-2 text-start">
              <p className="text-xs text-muted-foreground">
                {t(
                  "setupWizard.vaultKeyUsed",
                  "This agent uses the vault key below. Pick the same one for your next agent instead of pasting the API key again.",
                )}
              </p>
              <div className="mt-1.5 flex items-center gap-2">
                <KeyRound className="h-3.5 w-3.5 shrink-0 text-warn-500" />
                <code
                  className="min-w-0 flex-1 truncate font-mono text-xs text-warn-700 dark:text-warn-300"
                  title={result.apiKeyVaultReference}
                  data-testid="wizard-vault-reference"
                >
                  {result.apiKeyVaultReference}
                </code>
                <Button
                  variant="outline"
                  size="sm"
                  className="h-7 shrink-0 text-xs"
                  onClick={async () => {
                    // Awaited: reporting "copied" before the write resolves is a lie
                    // in a non-secure context or when permission is denied, and the
                    // rejection would go unhandled.
                    try {
                      await navigator.clipboard.writeText(result.apiKeyVaultReference!);
                      toast.success(t("setupWizard.vaultKeyCopied", "Vault reference copied"));
                    } catch {
                      toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
                    }
                  }}
                  data-testid="wizard-vault-reference-copy"
                >
                  {t("common.copy", "Copy")}
                </Button>
              </div>
            </div>
          )}

          {result.endpointCount != null && (
            <p className="mt-3 text-sm text-muted-foreground">
              {t("setupWizard.endpointsParsed", "{{count}} API endpoints parsed", {
                count: result.endpointCount,
              })}
              {result.groups && result.groups.length > 0 && (
                <> — {result.groups.join(", ")}</>
              )}
            </p>
          )}

          <div className="mt-6 flex items-center justify-center gap-3">
            <Link
              to={`/manage/agentview/${result.agentId}`}
              className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md active:scale-[0.98]"
            >
              {t("setupWizard.viewAgent", "View Agent")}
              <ExternalLink className="h-4 w-4" />
            </Link>
            <button
              onClick={() => {
                // Carry the LLM choice into the next run. Only when the key came
                // back as a vault REFERENCE: that is the whole point of the
                // reference (agent #2 needs no credential re-entry), whereas
                // holding a plaintext key in form state across an explicit reset
                // keeps a secret alive for no benefit — the vault is off in that
                // case, so there is nothing to reuse anyway.
                setState({
                  ...INITIAL_STATE,
                  provider: result.apiKeyVaultReference ? state.provider : INITIAL_STATE.provider,
                  model: result.apiKeyVaultReference ? state.model : INITIAL_STATE.model,
                  apiKey: result.apiKeyVaultReference ?? "",
                  // The reference goes on with the endpoint it was created for, never another.
                  baseUrl: result.apiKeyVaultReference ? state.baseUrl : INITIAL_STATE.baseUrl,
                });
                // What was typed for other providers in the finished run — literal
                // keys included — must not come back in this one.
                providerMemory.current = {};
                setResetNote([]);
                setCurrentStep(0);
                setResult(null);
                setError("");
              }}
              className="inline-flex items-center gap-2 rounded-lg border border-border px-4 py-2.5 text-sm font-medium text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
            >
              {t("setupWizard.createAnother", "Create Another")}
            </button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="mx-auto max-w-3xl space-y-8">
      {/* Header */}
      <div className="space-y-2">
        <Link
          to="/manage/agents"
          className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground transition-colors"
        >
          <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
          {t("setupWizard.backToAgents", "Back to Agents")}
        </Link>
        <h1 className="flex items-center gap-3 text-3xl font-bold text-foreground">
          <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-linear-to-br from-primary to-primary/60 text-primary-foreground shadow-lg">
            <Wand2 className="h-5 w-5" />
          </div>
          {t("setupWizard.title", "New agent")}
        </h1>
        <p className="text-muted-foreground">
          {t("setupWizard.subtitle", "Create a fully configured agent in minutes")}
        </p>
      </div>

      {/* Step progress */}
      <div className="flex items-center gap-2" data-testid="wizard-steps">
        {steps.map((s, i) => {
          const Icon = s.icon;
          const isActive = i === currentStep;
          const isComplete = i < currentStep;
          return (
            <div key={s.id} className="flex flex-1 items-center gap-2">
              <div className="flex flex-col items-center gap-1">
                <button
                  type="button"
                  onClick={() => i < currentStep && setCurrentStep(i)}
                  disabled={i > currentStep}
                  aria-label={t("setupWizard.stepLabel", "Step {{n}} of {{total}}: {{name}}", {
                    n: i + 1,
                    total: steps.length,
                    name: t(`setupWizard.step_${s.id}`, s.label),
                  })}
                  aria-current={isActive ? "step" : undefined}
                  className={cn(
                    "flex h-10 w-10 shrink-0 items-center justify-center rounded-full border-2 transition-all duration-300",
                    isActive &&
                      "border-primary bg-primary text-primary-foreground shadow-md shadow-primary/25 scale-110",
                    isComplete &&
                      "border-emerald-500 bg-emerald-500 text-white",
                    !isActive &&
                      !isComplete &&
                      "border-border bg-card text-muted-foreground",
                  )}
                >
                  {isComplete ? (
                    <Check className="h-4 w-4" aria-hidden="true" />
                  ) : (
                    <Icon className="h-4 w-4" aria-hidden="true" />
                  )}
                </button>
                <span
                  className={cn(
                    "text-[10px] font-medium transition-colors duration-300 whitespace-nowrap",
                    isActive && "text-primary",
                    isComplete && "text-emerald-500",
                    !isActive && !isComplete && "text-muted-foreground",
                  )}
                >
                  {t(`setupWizard.step_${s.id}`, s.label)}
                </span>
              </div>
              {i < steps.length - 1 && (
                <div
                  className={cn(
                    "h-0.5 flex-1 rounded-full transition-colors duration-300 mb-5",
                    isComplete ? "bg-emerald-500" : "bg-border",
                  )}
                />
              )}
            </div>
          );
        })}
      </div>

      {/* Step content */}
      <div className="rounded-xl border bg-card p-6 shadow-sm">
        {step?.id === "type" && <TypeStep mode={state.mode} onSelect={(m) => update({ mode: m })} />}
        {step?.id === "info" && (
          <InfoStep
            name={state.name}
            systemPrompt={state.systemPrompt}
            onNameChange={(name) => update({ name })}
            onPromptChange={(systemPrompt) => update({ systemPrompt })}
          />
        )}
        {step?.id === "llm" && (
          <LlmStep
            provider={state.provider}
            model={state.model}
            apiKey={state.apiKey}
            baseUrl={state.baseUrl}
            onProviderChange={handleProviderChange}
            onModelChange={(model) => update({ model })}
            onApiKeyChange={(apiKey) => update({ apiKey })}
            onBaseUrlChange={(baseUrl) => update({ baseUrl })}
            resetNote={resetNote}
          />
        )}
        {step?.id === "apispec" && (
          <ApiSpecStep
            spec={state.openApiSpec}
            specUrl={state.specUrl}
            specInputMode={state.specInputMode}
            apiBaseUrl={state.apiBaseUrl}
            apiAuth={state.apiAuth}
            endpoints={state.endpoints}
            onSpecChange={(openApiSpec) => update({ openApiSpec })}
            onSpecUrlChange={(specUrl) => update({ specUrl })}
            onModeChange={(specInputMode) => update({ specInputMode })}
            onApiBaseUrlChange={(apiBaseUrl) => update({ apiBaseUrl })}
            onApiAuthChange={(apiAuth) => update({ apiAuth })}
            onEndpointsChange={(endpoints) => update({ endpoints })}
          />
        )}
        {step?.id === "features" && (
          <FeaturesStep state={state} onChange={update} />
        )}
        {step?.id === "review" && (
          <ReviewStep
            state={state}
            error={error}
            onEnvironmentChange={(environment) => update({ environment })}
          />
        )}
      </div>

      {/* Navigation */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <button
          onClick={handleBack}
          disabled={currentStep === 0}
          className={cn(
            "inline-flex items-center gap-2 rounded-lg px-4 py-2.5 text-sm font-medium transition-colors",
            currentStep === 0
              ? "invisible"
              : "text-muted-foreground hover:bg-secondary hover:text-foreground",
          )}
          data-testid="wizard-back"
        >
          <ArrowLeft className="h-4 w-4 rtl:rotate-180" />
          {t("setupWizard.back", "Back")}
        </button>

        {step?.id !== "review" ? (
          <button
            onClick={handleNext}
            disabled={!canProceed()}
            className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:cursor-not-allowed disabled:opacity-50 active:scale-[0.98]"
            data-testid="wizard-next"
          >
            {t("setupWizard.next", "Next")}
            <ArrowRight className="h-4 w-4 rtl:rotate-180" />
          </button>
        ) : (
          <div className="flex items-center gap-2">
            <button
              onClick={() => handleCreate(false)}
              disabled={isCreating}
              className="inline-flex items-center gap-2 rounded-lg border border-primary/30 px-4 py-2.5 text-sm font-medium text-primary transition-colors hover:bg-primary/10 disabled:cursor-not-allowed disabled:opacity-50"
              data-testid="wizard-create-only"
            >
              {isCreating ? (
                <RefreshCw className="h-4 w-4 animate-spin" />
              ) : (
                <Check className="h-4 w-4" />
              )}
              {t("setupWizard.createOnly", "Create without deploying")}
            </button>
            <button
              onClick={() => handleCreate(true)}
              disabled={isCreating}
              className="inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:cursor-not-allowed disabled:opacity-50 active:scale-[0.98]"
              data-testid="wizard-create-deploy"
            >
              {isCreating ? (
                <RefreshCw className="h-4 w-4 animate-spin" />
              ) : (
                <Rocket className="h-4 w-4" />
              )}
              {state.environment === "production"
                ? t("setupWizard.createAndDeployProduction", "Create & deploy to production")
                : t("setupWizard.createAndDeployTest", "Create & deploy to test")}
            </button>
          </div>
        )}
      </div>
    </div>
  );
}

/* ================================================================
   Step 1: Choose Type
   ================================================================ */

function TypeStep({
  mode,
  onSelect,
}: {
  mode: WizardMode | "";
  onSelect: (m: WizardMode) => void;
}) {
  const { t } = useTranslation();
  const types: {
    id: WizardMode;
    icon: typeof Bot;
    gradient: string;
  }[] = [
    {
      id: "standard",
      icon: Bot,
      gradient: "from-violet-500 to-indigo-600",
    },
    {
      id: "api",
      icon: Globe,
      gradient: "from-emerald-500 to-teal-600",
    },
  ];

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.typeTitle", "What kind of agent?")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.typeDesc", "Choose the type of agent you want to create")}
      </p>

      <div
        className="mt-6 grid grid-cols-1 gap-4 sm:grid-cols-2"
        data-testid="type-grid"
      >
        {types.map((tp) => {
          const Icon = tp.icon;
          const isSelected = mode === tp.id;
          return (
            <button
              key={tp.id}
              onClick={() => onSelect(tp.id)}
              className={cn(
                "group relative flex flex-col items-center gap-4 rounded-xl border-2 p-8 text-center transition-all duration-200",
                isSelected
                  ? "border-primary bg-primary/5 shadow-lg shadow-primary/10"
                  : "border-border hover:border-primary/40 hover:shadow-md",
              )}
              data-testid={`type-${tp.id}`}
            >
              <div
                className={cn(
                  "flex h-16 w-16 items-center justify-center rounded-2xl bg-linear-to-br text-white shadow-lg transition-transform group-hover:scale-110",
                  tp.gradient,
                )}
              >
                <Icon className="h-8 w-8" />
              </div>
              <div>
                <p className="text-lg font-semibold text-foreground">
                  {tp.id === "standard"
                    ? t("setupWizard.standardAgent", "Standard Agent")
                    : t("setupWizard.apiAgent", "API Agent")}
                </p>
                <p className="mt-1.5 text-sm text-muted-foreground leading-relaxed">
                  {tp.id === "standard"
                    ? t(
                        "setupWizard.standardDesc",
                        "Conversational AI powered by an LLM with optional tools, quick replies, and sentiment analysis",
                      )
                    : t(
                        "setupWizard.apiDesc",
                        "Import an OpenAPI/Swagger specification to auto-generate an AI agent that can call your APIs",
                      )}
                </p>
              </div>
              {isSelected && (
                <div className="absolute inset-e-3 top-3 flex h-7 w-7 items-center justify-center rounded-full bg-primary text-primary-foreground shadow">
                  <Check className="h-4 w-4" />
                </div>
              )}
            </button>
          );
        })}
      </div>
    </div>
  );
}

/* ================================================================
   Step 2: Agent Info
   ================================================================ */

function InfoStep({
  name,
  systemPrompt,
  onNameChange,
  onPromptChange,
}: {
  name: string;
  systemPrompt: string;
  onNameChange: (v: string) => void;
  onPromptChange: (v: string) => void;
}) {
  const { t } = useTranslation();

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.infoTitle", "Agent Identity")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.infoDesc", "Give your agent a name and personality")}
      </p>

      <div className="mt-6 space-y-5">
        <div>
          <label
            htmlFor="wizard-name"
            className="mb-1.5 block text-sm font-medium text-foreground"
          >
            {t("setupWizard.agentName", "Agent Name")} *
          </label>
          <input
            id="wizard-name"
            type="text"
            value={name}
            onChange={(e) => onNameChange(e.target.value)}
            placeholder={t("setupWizard.namePlaceholder", "e.g. Customer Support Bot")}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            data-testid="wizard-agent-name"
            autoFocus
          />
        </div>
        <div>
          <label
            htmlFor="wizard-prompt"
            className="mb-1.5 block text-sm font-medium text-foreground"
          >
            {t("setupWizard.systemPrompt", "System Prompt")} *
          </label>
          <textarea
            id="wizard-prompt"
            value={systemPrompt}
            onChange={(e) => onPromptChange(e.target.value)}
            placeholder={t(
              "setupWizard.promptPlaceholder",
              "You are a helpful AI assistant that...",
            )}
            rows={5}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring resize-y transition-shadow font-mono"
            data-testid="wizard-system-prompt"
          />
          <p className="mt-1 text-xs text-muted-foreground">
            {t(
              "setupWizard.promptHint",
              "This is the instruction that shapes how your agent behaves and responds.",
            )}
          </p>
        </div>
      </div>
    </div>
  );
}

/* ================================================================
   Step 3: LLM Configuration
   ================================================================ */

function LlmStep({
  provider,
  model,
  apiKey,
  baseUrl,
  onProviderChange,
  onModelChange,
  onApiKeyChange,
  onBaseUrlChange,
  resetNote = [],
}: {
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
  /** What the last provider switch reset: any of "model", "apiKey", "baseUrl". */
  resetNote?: string[];
  onProviderChange: (v: string) => void;
  onModelChange: (v: string) => void;
  onApiKeyChange: (v: string) => void;
  onBaseUrlChange: (v: string) => void;
}) {
  const { t } = useTranslation();
  const prov = getProviderConfig(provider);
  const suggestions = useMemo(() => MODEL_SUGGESTIONS[provider] ?? [], [provider]);
  const baseUrlRequired = isBaseUrlRequired(provider);
  const baseUrlSupported = supportsBaseUrl(provider);
  const inProcess = !baseUrlSupported;
  const defaultBaseUrl = getDefaultBaseUrl(provider);
  const apiKeyUrl = getApiKeyUrl(provider);
  // A self-hosted OpenAI-compatible server has no default model or URL of its own.
  const selfHosted = provider === SELF_HOSTED_PROVIDER_ID;

  return (
    // A form, so the browser has the credential field in context: it neither
    // warns about a password field outside a form nor offers to save it as a
    // login. Enter must not reload the page, and the wizard's Next button owns
    // navigation.
    <form autoComplete="off" onSubmit={(e) => e.preventDefault()} noValidate>
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.llmTitle", "LLM Configuration")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.llmDesc", "Choose the AI model that powers your agent")}
      </p>

      <div className="mt-6 space-y-5">
        {/* Provider */}
        <div>
          <label
            htmlFor="wizard-provider"
            className="mb-1.5 block text-sm font-medium text-foreground"
          >
            {t("setupWizard.provider", "Provider")}
          </label>
          <div className="relative">
            <ProviderSelect
              value={provider}
              onChange={onProviderChange}
              className="w-full appearance-none rounded-lg border border-input bg-background px-3 py-2.5 pe-10 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
              id="wizard-provider"
              testId="wizard-provider"
              include={isProvisionableBySetup}
            />
            <ChevronDown className="pointer-events-none absolute inset-e-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          </div>
          {resetNote.length > 0 && (
            <p className="mt-1.5 text-xs text-warn-700 dark:text-warn-300" role="status" data-testid="wizard-provider-reset-note">
              {t(
                "setupWizard.providerResetNote",
                "Switching provider reset: {{fields}}. They belong to the previous provider; switch back and they return.",
                {
                  fields: resetNote
                    .map((f) =>
                      f === "model"
                        ? t("setupWizard.resetModel", "model name")
                        : f === "apiKey"
                          ? t("setupWizard.resetApiKey", "API key")
                          : t("setupWizard.resetBaseUrl", "base URL"),
                    )
                    .join(", "),
                },
              )}
            </p>
          )}
        </div>

        {/* Region — only for compatible providers with more than one endpoint.
            A non-default region fills the base URL below; the default clears it. */}
        <ProviderRegionSelect
          provider={provider}
          baseUrl={baseUrl}
          onBaseUrlChange={onBaseUrlChange}
        />

        {/* Model — combobox with autocomplete suggestions */}
        <div>
          <label
            htmlFor="wizard-model"
            className="mb-1.5 block text-sm font-medium text-foreground"
          >
            {t("setupWizard.model", "Model")} *
          </label>
          <ModelCombobox
            id="wizard-model"
            value={model}
            onChange={onModelChange}
            suggestions={suggestions}
            defaultModel={prov?.defaultModel}
            placeholder={t("setupWizard.modelPlaceholder", "e.g. {{model}} (or any model your provider supports)", { model: prov?.defaultModel || (selfHosted ? SELF_HOSTED_EXAMPLES.model : "") })}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            testId="wizard-model"
          />
          <p className="mt-1 text-xs text-muted-foreground">
            {selfHosted
              ? t(
                  "setupWizard.modelHintSelfHosted",
                  "The model id exactly as your server serves it (its /v1/models list). There is no default."
                )
              : inProcess
              ? t(
                  "setupWizard.modelHintJlama",
                  "Must be a Hugging Face repository id in owner/name form, e.g. tjake/Llama-3.2-1B-Instruct-JQ4. A bare model name cannot be resolved and the agent will fail on its first message."
                )
              : t(
                  "setupWizard.modelHint",
                  "Type any model name supported by your provider, or pick one from the suggestions"
                )}
          </p>
        </div>

        {/* API Key */}
        {prov?.needsKey !== false && (
          <div>
            <label
              htmlFor="wizard-apikey"
              className="mb-1.5 block text-sm font-medium text-foreground"
            >
              {t("setupWizard.apiKey", "API Key")} *
            </label>
            <SecretKeyPicker
              id="wizard-apikey"
              value={apiKey}
              onChange={onApiKeyChange}
              placeholder={getKeyPlaceholder(provider)}
              testId="wizard-apikey"
            />
            {apiKeyUrl && (
              <p className="mt-1 text-xs text-muted-foreground" data-testid="wizard-key-hint">
                <a
                  href={apiKeyUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="underline hover:text-foreground"
                >
                  {t("llmProviders.keyHint", "Get an API key at {{url}}", { url: apiKeyUrl })}
                </a>
              </p>
            )}
          </div>
        )}

        {/* Optional token (Jlama: Hugging Face access token for gated or
            private repositories). The backend writes it to the builder's
            authToken; without this field there was no way to set it here. */}
        {acceptsOptionalToken(provider) && (
          <div>
            <label
              htmlFor="wizard-apikey"
              className="mb-1.5 block text-sm font-medium text-foreground"
            >
              {t("setupWizard.hfToken", "Hugging Face token")}{" "}
              <span className="text-muted-foreground font-normal">
                ({t("setupWizard.optional", "optional")})
              </span>
            </label>
            <SecretKeyPicker
              id="wizard-apikey"
              value={apiKey}
              onChange={onApiKeyChange}
              placeholder="hf_..."
              testId="wizard-apikey"
            />
            <p className="mt-1 text-xs text-muted-foreground">
              {t(
                "setupWizard.hfTokenHint",
                "Only needed for gated or private repositories. It is stored in the vault like an API key."
              )}
            </p>
          </div>
        )}

        {/* Optional API key (a self-hosted OpenAI-compatible server checks one
            only if it was started with one). Left blank, no Authorization
            header is sent at all. */}
        {acceptsOptionalApiKey(provider) && (
          <div>
            <label
              htmlFor="wizard-apikey"
              className="mb-1.5 block text-sm font-medium text-foreground"
            >
              {t("setupWizard.apiKey", "API Key")}{" "}
              <span className="text-muted-foreground font-normal">
                ({t("setupWizard.optional", "optional")})
              </span>
            </label>
            <SecretKeyPicker
              id="wizard-apikey"
              value={apiKey}
              onChange={onApiKeyChange}
              placeholder={getKeyPlaceholder(provider)}
              testId="wizard-apikey"
            />
            <p className="mt-1 text-xs text-muted-foreground">
              {t(
                "setupWizard.selfHostedKeyHint",
                "Only if your server checks a key (vLLM --api-key, a LiteLLM key). It is stored in the vault like any API key."
              )}
            </p>
          </div>
        )}

        {/* Base URL — omitted entirely for in-process providers, which have no
            endpoint to address. Offering the field there is worse than useless:
            the backend drops the value, so the agent silently ignores it. */}
        {baseUrlSupported && (
          <div>
            <label
              htmlFor="wizard-baseurl"
              className="mb-1.5 block text-sm font-medium text-foreground"
            >
              {t("setupWizard.baseUrl", "Base URL")}{" "}
              {!baseUrlRequired && (
                <span className="text-muted-foreground font-normal">
                  ({t("setupWizard.optional", "optional")})
                </span>
              )}
              {baseUrlRequired && (
                <span className="text-primary font-normal">*</span>
              )}
            </label>
            <input
              id="wizard-baseurl"
              type="url"
              value={baseUrl}
              onChange={(e) => onBaseUrlChange(e.target.value)}
              placeholder={
                provider === "ollama"
                  ? "http://localhost:11434"
                  : selfHosted
                    ? SELF_HOSTED_EXAMPLES.baseUrl
                    : provider === "azure-openai"
                    ? AZURE_EXAMPLE_BASE_URL
                    : (defaultBaseUrl ?? t("setupWizard.baseUrlPlaceholder", "Custom endpoint URL"))
              }
              className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
              data-testid="wizard-baseurl"
            />
            {defaultBaseUrl && (
              <p className="mt-1 text-xs text-muted-foreground" data-testid="wizard-compatible-note">
                {t(
                  "llmProviders.compatibleNote",
                  "Connects through the provider's OpenAI-compatible API ({{url}}). Override only for a proxy or another region.",
                  { url: defaultBaseUrl },
                )}
              </p>
            )}
            <p className="mt-1 text-xs text-muted-foreground">
              {selfHosted
                ? t(
                    "setupWizard.baseUrlHintSelfHosted",
                    "Required — your server's OpenAI API URL, usually ending in /v1. http:// is fine inside your network."
                  )
                : provider === "azure-openai"
                ? t("llmProviders.baseUrl.hintAzure", "Your Azure OpenAI resource endpoint, e.g. {{example}}.", {
                    example: AZURE_EXAMPLE_BASE_URL,
                  })
                : baseUrlRequired
                ? t(
                    "setupWizard.baseUrlHintLocal",
                    "Required — the URL where your local model server is running"
                  )
                : t(
                    "setupWizard.baseUrlHintCloud",
                    "Only needed if using a proxy, private deployment, or Azure OpenAI endpoint"
                  )}
            </p>
          </div>
        )}

        {selfHosted && (
          <p
            className="rounded-lg border border-border bg-muted/40 p-4 text-xs text-muted-foreground"
            data-testid="wizard-selfhosted-capabilities"
          >
            {t(
              "setupWizard.selfHostedCapabilities",
              "JSON mode and image input are off by default, so the server is never sent a request feature it may reject. Turn on what it supports later in the LLM editor, under Model settings."
            )}
          </p>
        )}

        {inProcess && (
          <div
            className="rounded-lg border border-border bg-muted/40 p-4 text-xs text-muted-foreground"
            data-testid="wizard-jlama-note"
          >
            <p className="font-medium text-foreground">
              {t("setupWizard.jlamaNoteTitle", "Jlama runs inside {{productName}}")}
            </p>
            <p className="mt-1.5">
              {t(
                "setupWizard.jlamaNoteBody",
                "There is no model server to point at — {{productName}} loads the model into its own process and downloads the weights from Hugging Face on first use, so the first message can take a while."
              )}
            </p>
            <p className="mt-1.5">
              {t(
                "setupWizard.jlamaNoteTuning",
                "Running {{productName}} in a container? Open the agent's LLM configuration afterwards and set modelCachePath to a mounted volume — the default cache lives on the container's ephemeral layer, so the model may be re-downloaded after the container is removed or replaced. quantizeModelAtRuntime, workingDirectory and workingQuantizedType can be tuned there too."
              )}
            </p>
          </div>
        )}
      </div>
    </form>
  );
}

/* ================================================================
   Step 3B: OpenAPI Spec (API Agent only)
   ================================================================ */

/** Give up rather than leave the button spinning against an unreachable host. */
const SPEC_FETCH_TIMEOUT_MS = 15_000;

/**
 * Refuse a spec far larger than any real OpenAPI document. Monaco chokes well
 * before this, and a multi-megabyte body from a URL the user half-remembered is
 * more likely a mistake than a spec.
 */
const SPEC_MAX_BYTES = 5 * 1024 * 1024;


function ApiSpecStep({
  spec,
  specUrl,
  specInputMode,
  apiBaseUrl,
  apiAuth,
  endpoints,
  onSpecChange,
  onSpecUrlChange,
  onModeChange,
  onApiBaseUrlChange,
  onApiAuthChange,
  onEndpointsChange,
}: {
  spec: string;
  specUrl: string;
  specInputMode: "url" | "file" | "paste";
  apiBaseUrl: string;
  apiAuth: string;
  endpoints: string;
  onSpecChange: (v: string) => void;
  onSpecUrlChange: (v: string) => void;
  onModeChange: (v: "url" | "file" | "paste") => void;
  onApiBaseUrlChange: (v: string) => void;
  onApiAuthChange: (v: string) => void;
  onEndpointsChange: (v: string) => void;
}) {
  const { t } = useTranslation();
  const fileRef = useRef<HTMLInputElement>(null);
  const [fetching, setFetching] = useState(false);

  const inputModes = [
    { id: "url" as const, icon: LinkIcon, label: t("setupWizard.specByUrl", "URL") },
    { id: "file" as const, icon: Upload, label: t("setupWizard.specByFile", "File") },
    { id: "paste" as const, icon: FileCode2, label: t("setupWizard.specByPaste", "Paste") },
  ];

  /**
   * Fetch an OpenAPI spec from a URL the user typed.
   *
   * This is the ONE request the Manager makes to a host neither it nor the
   * backend chose, so it is deliberately treated like `updates.ts` treats
   * GitHub rather than like a same-origin API call:
   *
   *  - **`credentials: "omit"`** — the browser would otherwise attach cookies
   *    for whatever host was typed. A spec URL is not a reason to authenticate.
   *  - **`referrerPolicy: "no-referrer"`** — a self-hosted deployment's own
   *    hostname is deployment data; there is no reason to hand it to a third
   *    party just to read a JSON document.
   *  - **an explicit http/https check** — `fetch` will happily take `blob:` or
   *    `data:` URLs, which are not "fetch a spec from a server" in any sense a
   *    user means.
   *  - **a timeout** — without one a black-holed host leaves the button
   *    spinning with no way back except a reload.
   */
  async function fetchSpec() {
    const url = specUrl.trim();
    if (!url) return;

    let parsed: URL;
    try {
      parsed = new URL(url);
    } catch {
      toast.error(t("setupWizard.specUrlInvalid", "That is not a valid URL"));
      return;
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      toast.error(
        t("setupWizard.specUrlScheme", "Only http:// and https:// URLs are supported"),
      );
      return;
    }

    setFetching(true);
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), SPEC_FETCH_TIMEOUT_MS);
    try {
      const res = await fetch(parsed.toString(), {
        signal: controller.signal,
        credentials: "omit",
        referrerPolicy: "no-referrer",
        headers: { Accept: "application/json, application/yaml, text/plain;q=0.9" },
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);

      const text = await readCapped(res, SPEC_MAX_BYTES);
      if (text === null) {
        toast.error(
          t("setupWizard.specTooLarge", "That specification is too large to load here"),
        );
        return;
      }
      onSpecChange(text);
      toast.success(t("setupWizard.specFetched", "Specification loaded!"));
    } catch {
      toast.error(t("setupWizard.specFetchError", "Failed to fetch specification"));
    } finally {
      clearTimeout(timeout);
      setFetching(false);
    }
  }

  function handleFile(e: React.ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      onSpecChange(reader.result as string);
      toast.success(t("setupWizard.specLoaded", "File loaded: {{name}}", { name: file.name }));
    };
    reader.readAsText(file);
  }

  function handleDrop(e: React.DragEvent) {
    e.preventDefault();
    const file = e.dataTransfer.files[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      onSpecChange(reader.result as string);
      onModeChange("file");
      toast.success(t("setupWizard.specLoaded", "File loaded: {{name}}", { name: file.name }));
    };
    reader.readAsText(file);
  }

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.apiSpecTitle", "OpenAPI Specification")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.apiSpecDesc", "Provide your API's OpenAPI/Swagger spec")}
      </p>

      {/* Input mode tabs */}
      <div className="mt-4 flex rounded-lg border border-border bg-secondary/30 p-1" data-testid="spec-mode-tabs">
        {inputModes.map((m) => {
          const Icon = m.icon;
          return (
            <button
              key={m.id}
              onClick={() => onModeChange(m.id)}
              className={cn(
                "flex flex-1 items-center justify-center gap-1.5 rounded-md px-3 py-2 text-sm font-medium transition-all",
                specInputMode === m.id
                  ? "bg-background text-foreground shadow-sm"
                  : "text-muted-foreground hover:text-foreground",
              )}
            >
              <Icon className="h-4 w-4" />
              {m.label}
            </button>
          );
        })}
      </div>

      <div className="mt-4 space-y-4">
        {specInputMode === "url" && (
          <div className="flex gap-2">
            <input
              type="url"
              value={specUrl}
              onChange={(e) => onSpecUrlChange(e.target.value)}
              placeholder="https://api.example.com/openapi.json"
              className="flex-1 rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
              data-testid="wizard-spec-url"
            />
            <button
              onClick={fetchSpec}
              disabled={fetching || !specUrl.trim()}
              className="inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2.5 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 disabled:opacity-50 disabled:cursor-not-allowed"
              data-testid="wizard-fetch-spec"
            >
              {fetching ? <RefreshCw className="h-4 w-4 animate-spin" /> : <Globe className="h-4 w-4" />}
              {t("setupWizard.fetch", "Fetch")}
            </button>
          </div>
        )}

        {specInputMode === "file" && (
          <div
            onDrop={handleDrop}
            onDragOver={(e) => e.preventDefault()}
            className="flex flex-col items-center justify-center rounded-xl border-2 border-dashed border-border bg-secondary/20 p-8 text-center transition-colors hover:border-primary/40"
            data-testid="wizard-spec-dropzone"
          >
            <Upload className="mb-3 h-8 w-8 text-muted-foreground" />
            <p className="text-sm font-medium text-foreground">
              {t("setupWizard.dropFile", "Drop your OpenAPI file here")}
            </p>
            <p className="mt-1 text-xs text-muted-foreground">
              {t("setupWizard.dropHint", "JSON or YAML format")}
            </p>
            <button
              onClick={() => fileRef.current?.click()}
              className="mt-3 inline-flex items-center gap-1.5 rounded-lg border border-border px-3 py-1.5 text-sm font-medium text-muted-foreground transition-colors hover:bg-secondary hover:text-foreground"
            >
              <Upload className="h-3.5 w-3.5" />
              {t("setupWizard.browse", "Browse Files")}
            </button>
            <input
              ref={fileRef}
              type="file"
              accept=".json,.yaml,.yml"
              onChange={handleFile}
              className="hidden"
              data-testid="wizard-spec-file"
            />
          </div>
        )}

        {specInputMode === "paste" && (
          <textarea
            value={spec}
            onChange={(e) => onSpecChange(e.target.value)}
            placeholder={t("setupWizard.pasteSpec", "Paste your OpenAPI/Swagger JSON or YAML here...")}
            rows={10}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring resize-y transition-shadow font-mono"
            data-testid="wizard-spec-paste"
          />
        )}

        {/* Spec preview indicator */}
        {spec && (
          <div className="flex items-center gap-2 rounded-lg bg-emerald-500/10 px-3 py-2 text-sm text-emerald-600 dark:text-emerald-400">
            <CheckCircle2 className="h-4 w-4 shrink-0" />
            {t("setupWizard.specReady", "Specification loaded ({{chars}} chars)", {
              chars: spec.length.toLocaleString(),
            })}
          </div>
        )}

        {/* Optional API config */}
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div>
            <label className="mb-1.5 block text-sm font-medium text-foreground">
              {t("setupWizard.apiBaseUrlLabel", "API Base URL")}{" "}
              <span className="text-muted-foreground font-normal">
                ({t("setupWizard.optional", "optional")})
              </span>
            </label>
            <input
              type="url"
              value={apiBaseUrl}
              onChange={(e) => onApiBaseUrlChange(e.target.value)}
              placeholder="https://api.example.com"
              className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
              data-testid="wizard-api-baseurl"
            />
          </div>
          <div>
            <label className="mb-1.5 block text-sm font-medium text-foreground">
              {t("setupWizard.apiAuthLabel", "API Auth Header")}{" "}
              <span className="text-muted-foreground font-normal">
                ({t("setupWizard.optional", "optional")})
              </span>
            </label>
            <SecretKeyPicker
              value={apiAuth}
              onChange={onApiAuthChange}
              placeholder="Bearer sk-..."
              testId="wizard-api-auth"
            />
          </div>
        </div>

        <div>
          <label className="mb-1.5 block text-sm font-medium text-foreground">
            {t("setupWizard.endpointFilter", "Endpoint Filter")}{" "}
            <span className="text-muted-foreground font-normal">
              ({t("setupWizard.optional", "optional")})
            </span>
          </label>
          <input
            type="text"
            value={endpoints}
            onChange={(e) => onEndpointsChange(e.target.value)}
            placeholder={t("setupWizard.endpointFilterPlaceholder", "Comma-separated: GET /users, POST /orders")}
            className="w-full rounded-lg border border-input bg-background px-3 py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            data-testid="wizard-endpoints"
          />
        </div>
      </div>
    </div>
  );
}

/* ================================================================
   Step 4: Features & Options
   ================================================================ */

function FeaturesStep({
  state,
  onChange,
}: {
  state: WizardState;
  onChange: (patch: Partial<WizardState>) => void;
}) {
  const { t } = useTranslation();

  return (
    <div>
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.featuresTitle", "Features & Options")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.featuresDesc", "Customize your agent's capabilities")}
      </p>

      <div className="mt-6 space-y-4">
        {/* Intro Message (standard only) */}
        {state.mode === "standard" && (
          <div className="rounded-lg border border-border p-4 space-y-3">
            <FeatureToggle
              icon={MessageSquarePlus}
              label={t("setupWizard.introMessage", "Intro Message")}
              description={t("setupWizard.introMessageDesc", "Greeting shown when a conversation starts")}
              checked={state.introMessage.length > 0}
              onChange={(on) => onChange({ introMessage: on ? state.introMessage || "Hello! How can I help you today?" : "" })}
              data-testid="wizard-toggle-intro"
            />
            {state.introMessage.length > 0 && (
              <textarea
                value={state.introMessage}
                onChange={(e) => onChange({ introMessage: e.target.value })}
                rows={2}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring resize-none transition-shadow"
                data-testid="wizard-intro-text"
              />
            )}
          </div>
        )}

        {/* Structured Output group */}
        <div className="rounded-lg border border-border p-4 space-y-3">
          <FeatureToggle
            icon={FileCode2}
            label={t("setupWizard.structuredOutput", "Structured Output")}
            description={t("setupWizard.structuredOutputDesc", "LLM responds with a JSON object instead of plain text")}
            checked={state.enableQuickReplies || state.enableSentimentAnalysis}
            onChange={(on) => {
              if (!on) {
                onChange({ enableQuickReplies: false, enableSentimentAnalysis: false });
              } else {
                onChange({ enableQuickReplies: true });
              }
            }}
            data-testid="wizard-toggle-structured"
          />
          {(state.enableQuickReplies || state.enableSentimentAnalysis) && (
            <div className="space-y-3 ps-9">
              <div className="flex items-start gap-2 rounded-md bg-warn-500/10 px-3 py-2 text-[11px] text-warn-700 dark:text-warn-400" data-testid="structured-output-info">
                <Info className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                <span>
                  {t(
                    "setupWizard.structuredOutputInfo",
                    "Enabling this changes how the LLM responds: instead of plain text, it returns a JSON object with structured fields. A JSON schema is appended to your system prompt, and the model is set to JSON response mode."
                  )}
                </span>
              </div>

              {/* Quick Replies */}
              <FeatureToggle
                icon={Sparkles}
                label={t("setupWizard.quickReplies", "Quick Replies")}
                description={t("setupWizard.quickRepliesDesc", "LLM generates clickable reply suggestions")}
                checked={state.enableQuickReplies}
                onChange={(on) => onChange({ enableQuickReplies: on })}
                data-testid="wizard-toggle-qr"
              />

              {/* Sentiment Analysis */}
              <FeatureToggle
                icon={BarChart3}
                label={t("setupWizard.sentiment", "Sentiment Analysis")}
                description={t("setupWizard.sentimentDesc", "Track user mood, intent and urgency in real-time")}
                checked={state.enableSentimentAnalysis}
                onChange={(on) => onChange({ enableSentimentAnalysis: on })}
                data-testid="wizard-toggle-sentiment"
              />
            </div>
          )}
        </div>

        {/* Built-in Tools (standard only) */}
        {state.mode === "standard" && (
          <div className="rounded-lg border border-border p-4 space-y-3">
            <FeatureToggle
              icon={Wrench}
              label={t("setupWizard.builtInTools", "Built-in Tools")}
              description={t("setupWizard.builtInToolsDesc", "Enable {{productName}}'s built-in tool library (calculator, datetime, etc.)")}
              checked={state.enableBuiltInTools}
              onChange={(on) => onChange({ enableBuiltInTools: on })}
              data-testid="wizard-toggle-tools"
            />
            {state.enableBuiltInTools && (
              <div className="space-y-3 ps-9">
                {/* All / Select Specific toggle */}
                <div className="flex items-center gap-1 rounded-lg border border-border bg-background p-0.5" role="radiogroup" aria-label={t("setupWizard.builtInTools", "Built-in Tools")} data-testid="wizard-tool-selection-mode">
                  <button
                    type="button"
                    role="radio"
                    aria-checked={!state.builtInToolsWhitelist}
                    onClick={() => onChange({ builtInToolsWhitelist: "" })}
                    className={`flex items-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-all ${
                      !state.builtInToolsWhitelist
                        ? "bg-primary text-primary-foreground shadow-sm"
                        : "text-muted-foreground hover:text-foreground"
                    }`}
                    data-testid="wizard-tool-mode-all"
                  >
                    <Check className="h-3 w-3" />
                    {t("setupWizard.allTools", "All Tools")}
                  </button>
                  <button
                    type="button"
                    role="radio"
                    aria-checked={!!state.builtInToolsWhitelist}
                    onClick={() => {
                      if (!state.builtInToolsWhitelist) {
                        onChange({ builtInToolsWhitelist: BUILT_IN_TOOLS.join(",") });
                      }
                    }}
                    className={`flex items-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-all ${
                      state.builtInToolsWhitelist
                        ? "bg-primary text-primary-foreground shadow-sm"
                        : "text-muted-foreground hover:text-foreground"
                    }`}
                    data-testid="wizard-tool-mode-specific"
                  >
                    <ListFilter className="h-3 w-3" />
                    {t("setupWizard.selectSpecific", "Select Specific")}
                  </button>
                </div>

                {/* Info banner for All mode */}
                {!state.builtInToolsWhitelist && (
                  <div className="flex items-start gap-2 rounded-md bg-sky-500/10 px-3 py-2 text-xs text-sky-700 dark:text-sky-400" data-testid="wizard-all-tools-info">
                    <Info className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                    <span>
                      {t(
                        "setupWizard.allToolsInfo",
                        "All {{count}} built-in tools will be available to your agent. Switch to \"Select Specific\" to restrict which tools are enabled.",
                        { count: BUILT_IN_TOOLS.length }
                      )}
                    </span>
                  </div>
                )}

                {/* Tool chips in Select Specific mode */}
                {state.builtInToolsWhitelist && (() => {
                  const currentTools = state.builtInToolsWhitelist.split(",").filter(Boolean);
                  return (
                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                          {t("setupWizard.availableTools", "Available Tools")}
                        </span>
                        <span className="text-[10px] text-muted-foreground">
                          {t("setupWizard.toolCount", "{{selected}} of {{total}} selected", {
                            selected: currentTools.length,
                            total: BUILT_IN_TOOLS.length,
                          })}
                        </span>
                      </div>
                      <div className="flex flex-wrap gap-1.5" data-testid="wizard-tools-whitelist">
                        {BUILT_IN_TOOLS.map((tool) => {
                          const selected = currentTools.includes(tool);
                          // The last selected tool cannot be deselected. An
                          // empty whitelist is not "no tools" to the backend but
                          // "no whitelist", i.e. EVERY tool, so emptying the
                          // list used to silently grant all of them. Turning
                          // built-in tools off is the way to have none.
                          const isLastSelected = selected && currentTools.length === 1;
                          return (
                            <button
                              key={tool}
                              type="button"
                              aria-pressed={selected}
                              disabled={isLastSelected}
                              title={
                                isLastSelected
                                  ? t(
                                      "setupWizard.lastToolHint",
                                      "At least one tool must stay selected. Turn built-in tools off to disable them all.",
                                    )
                                  : undefined
                              }
                              onClick={() => {
                                if (isLastSelected) return;
                                const next = selected
                                  ? currentTools.filter((item) => item !== tool)
                                  : [...currentTools, tool];
                                onChange({ builtInToolsWhitelist: next.join(",") });
                              }}
                              className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1.5 text-xs font-medium transition-all disabled:cursor-not-allowed ${
                                selected
                                  ? "bg-primary/15 text-primary border border-primary/30 shadow-sm"
                                  : "bg-secondary/50 text-muted-foreground border border-transparent hover:border-border hover:text-foreground"
                              }`}
                              data-testid={`wizard-tool-chip-${tool}`}
                            >
                              {selected && <Check className="h-3 w-3" />}
                              {tool}
                            </button>
                          );
                        })}
                      </div>
                    </div>
                  );
                })()}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

/* ================================================================
   Step 5: Review
   ================================================================ */

/** What the Review step says about the credential. Never the key itself. */
function describeApiKey(
  apiKey: string,
  needsKey: boolean | undefined,
  t: TFunction,
): string {
  const key = apiKey.trim();
  if (!key) {
    return needsKey === false
      ? t("setupWizard.reviewKeyNotNeeded", "Not needed for this provider")
      : t("setupWizard.reviewKeyNone", "None");
  }
  if (isSecretReference(key)) {
    return t("setupWizard.reviewKeyVault", "Vault reference {{ref}}", { ref: referenceLabel(key) });
  }
  // No storage promise: whether a literal key is vaulted depends on the server
  // (see AgentSetupService.vaultApiKey); the success screen reports the reference.
  return t("setupWizard.reviewKeyEntered", "Entered here");
}

function ReviewStep({
  state,
  error,
  onEnvironmentChange,
}: {
  state: WizardState;
  error: string;
  onEnvironmentChange: (env: string) => void;
}) {
  const { t } = useTranslation();
  const prov = getProviderConfig(state.provider);
  const envId = useId();

  const rows: [string, string][] = [
    [t("setupWizard.reviewType", "Type"), state.mode === "api" ? t("setupWizard.apiAgent", "API Agent") : t("setupWizard.standardAgent", "Standard Agent")],
    [t("setupWizard.reviewName", "Name"), state.name],
    [t("setupWizard.reviewPrompt", "System Prompt"), state.systemPrompt.length > 80 ? state.systemPrompt.slice(0, 80) + "…" : state.systemPrompt],
    [t("setupWizard.reviewProvider", "Provider"), prov?.name ?? state.provider],
    [t("setupWizard.reviewModel", "Model"), state.model],
    [t("setupWizard.reviewApiKey", "API key"), describeApiKey(state.apiKey, prov?.needsKey, t)],
  ];
  if (state.baseUrl.trim()) rows.push([t("setupWizard.reviewBaseUrl", "Base URL"), state.baseUrl.trim()]);

  if (state.mode === "api" && state.openApiSpec) {
    rows.push([t("setupWizard.reviewSpec", "OpenAPI Spec"), `${state.openApiSpec.length.toLocaleString()} chars`]);
  }
  if (state.introMessage) {
    rows.push([t("setupWizard.reviewIntro", "Intro Message"), state.introMessage.length > 60 ? state.introMessage.slice(0, 60) + "…" : state.introMessage]);
  }
  if (state.enableQuickReplies) rows.push([t("setupWizard.quickReplies", "Quick Replies"), "✓"]);
  if (state.enableSentimentAnalysis) rows.push([t("setupWizard.sentiment", "Sentiment Analysis"), "✓"]);
  if (state.enableBuiltInTools) rows.push([t("setupWizard.builtInTools", "Built-in Tools"), "✓"]);

  return (
    <div data-testid="wizard-review">
      <h2 className="text-xl font-semibold text-foreground">
        {t("setupWizard.reviewTitle", "Review & Create")}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {t("setupWizard.reviewDesc", "Review your configuration before creating the agent")}
      </p>

      <div className="mt-6 rounded-lg border border-border divide-y divide-border overflow-hidden">
        {rows.map(([label, value], i) => (
          <div
            key={label}
            className={cn(
              "flex items-start justify-between gap-4 px-4 py-3",
              i % 2 === 0 && "bg-secondary/30",
            )}
          >
            <span className="text-sm font-medium text-muted-foreground whitespace-nowrap">
              {label}
            </span>
            <span className="text-sm font-medium text-foreground text-end break-all max-w-xs">
              {value}
            </span>
          </div>
        ))}
      </div>

      {/* The only deploy control: the target, then the two buttons below. */}
      <div className="mt-4 flex flex-wrap items-center gap-3 rounded-lg border border-primary/20 bg-primary/5 px-4 py-3">
        <label htmlFor={envId} className="text-sm font-medium text-foreground">
          {t("setupWizard.deployTarget", "Deploy target")}
        </label>
        <div className="relative">
          <select
            id={envId}
            value={state.environment}
            onChange={(e) => onEnvironmentChange(e.target.value)}
            className="appearance-none rounded-lg border border-input bg-background px-3 py-1.5 pe-8 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
            data-testid="wizard-environment"
          >
            <option value="test">{t("setupWizard.envTest", "Test")}</option>
            <option value="production">{t("setupWizard.envProduction", "Production")}</option>
          </select>
          <ChevronDown className="pointer-events-none absolute inset-e-2 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground" aria-hidden="true" />
        </div>
        <p className="basis-full text-xs text-muted-foreground" data-testid="wizard-deploy-note">
          {state.environment === "production"
            ? t("setupWizard.deployNoteProduction", "Create & deploy puts the agent live in production right away.")
            : t("setupWizard.deployNoteTest", "Create & deploy starts the agent in the test environment; promote it to production when you are happy with it.")}
        </p>
      </div>

      {error && (
        <div className="mt-4 flex items-start gap-2 rounded-lg bg-destructive/10 px-4 py-3 text-sm text-destructive">
          <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
          {error}
        </div>
      )}
    </div>
  );
}

/* ================================================================
   Shared Components
   ================================================================ */

function FeatureToggle({
  icon: Icon,
  label,
  description,
  checked,
  onChange,
  "data-testid": testId,
}: {
  icon: typeof Bot;
  label: string;
  description: string;
  checked: boolean;
  onChange: (v: boolean) => void;
  "data-testid"?: string;
}) {
  return (
    <label className="flex cursor-pointer items-start gap-3 rounded-lg p-0.5 transition-colors">
      <div className="relative mt-0.5 flex h-5 w-9 shrink-0 items-center rounded-full transition-colors duration-200"
        style={{ backgroundColor: checked ? "var(--color-primary)" : "var(--color-border)" }}
      >
        <span
          className={cn(
            "absolute h-4 w-4 rounded-full bg-white shadow-sm transition-transform duration-200",
            checked ? "translate-x-4 rtl:-translate-x-4" : "translate-x-0.5 rtl:-translate-x-0.5",
          )}
        />
        <input
          type="checkbox"
          checked={checked}
          onChange={(e) => onChange(e.target.checked)}
          className="sr-only"
          data-testid={testId}
        />
      </div>
      <div className="flex items-start gap-2">
        <Icon className="mt-0.5 h-4 w-4 shrink-0 text-muted-foreground" />
        <div>
          <p className="text-sm font-medium text-foreground">{label}</p>
          <p className="text-xs text-muted-foreground">{description}</p>
        </div>
      </div>
    </label>
  );
}
