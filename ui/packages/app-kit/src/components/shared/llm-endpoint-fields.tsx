import { useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { AZURE_EXAMPLE_BASE_URL, teamEndpointKind } from "../../lib/model-suggestions";
import {
  getDefaultBaseUrl,
  getProviderRegions,
  SELF_HOSTED_EXAMPLES,
  SELF_HOSTED_PROVIDER_ID,
} from "../../lib/llm-provider-catalog";
import { cn } from "../../lib/utils";
import { ProviderRegionSelect } from "./provider-select";

interface LlmEndpointFieldsProps {
  provider: string;
  baseUrl: string;
  /**
   * `moved` is true when another known endpoint was picked (a region, or the
   * custom one removed): a key entered for the old host must then be dropped. A
   * URL being typed beside the key is the user pairing the two, so it is not.
   */
  onBaseUrlChange: (baseUrl: string, moved: boolean) => void;
  /** Unique per instance: the ids and test ids are derived from it. */
  idPrefix: string;
  /** Set where a blank URL inherits this one from a team default on the same provider. */
  inherited?: { baseUrl: string };
  /**
   * The member follows the team's provider: it gets one line saying so and no
   * fields, unless it already has a URL of its own.
   */
  followsTeam?: boolean;
  /** Flags the input when the message is shown elsewhere (see `describedBy`). */
  invalid?: boolean;
  /** Message shown under the input, which it also flags. */
  error?: string;
  describedBy?: string;
  inputClassName?: string;
  labelClassName?: string;
  errorClassName?: string;
}

/**
 * The endpoint of one new agent's provider, for the team wizards. Shows only what
 * makes sense for the provider (see `teamEndpointKind`), and never hides a URL
 * that would be sent.
 */
export function LlmEndpointFields(props: LlmEndpointFieldsProps) {
  // Remounted per provider, so what was revealed for one does not stay for the next.
  return <EndpointFields key={props.provider} {...props} />;
}

function EndpointFields({
  provider,
  baseUrl,
  onBaseUrlChange,
  idPrefix,
  inherited,
  followsTeam,
  invalid,
  error,
  describedBy,
  inputClassName,
  labelClassName = "mb-1 block text-xs font-medium text-muted-foreground",
  errorClassName = "mt-1.5 text-xs text-destructive",
}: LlmEndpointFieldsProps) {
  const { t } = useTranslation();
  const inputRef = useRef<HTMLInputElement>(null);
  /** Opened or typed into here, so emptying the field does not take it away. */
  const [opened, setOpened] = useState(false);
  /** Set by the reveal button: focus goes into the field it revealed. */
  const focusWanted = useRef(false);
  useEffect(() => {
    if (!focusWanted.current) return;
    focusWanted.current = false;
    inputRef.current?.focus();
  }, [opened]);

  const kind = teamEndpointKind(provider);
  if (kind === "none") return null;

  if (followsTeam && !baseUrl && !opened) {
    return (
      <p className="text-[11px] text-muted-foreground" data-testid={`${idPrefix}-uses-team`}>
        {t("llmProviders.baseUrl.usesTeam", "Uses the team default endpoint.")}
      </p>
    );
  }

  const inputId = `${idPrefix}-baseurl`;
  const panelId = `${inputId}-panel`;
  const azure = provider === "azure-openai";
  const alwaysShown = kind === "required" || kind === "optional";
  const required = kind === "required" && !inherited?.baseUrl;
  const flagged = invalid || !!error;
  const isRegionUrl = getProviderRegions(provider).some((r) => r.baseUrl === baseUrl);
  const open = alwaysShown || opened || (!!baseUrl && !isRegionUrl) || flagged;

  const placeholder = inherited?.baseUrl
    ? t("Workforce.wizard.useDefault", "Team default ({{value}})", { value: inherited.baseUrl })
    : provider === "ollama"
      ? "http://localhost:11434"
      : provider === SELF_HOSTED_PROVIDER_ID
        ? SELF_HOSTED_EXAMPLES.baseUrl
        : azure
          ? AZURE_EXAMPLE_BASE_URL
          : (getDefaultBaseUrl(provider) ?? "https://");

  const hint = inherited?.baseUrl
    ? t("llmProviders.baseUrl.hintInherited", "Leave blank to use the team default.")
    : provider === SELF_HOSTED_PROVIDER_ID
      ? t(
          "llmProviders.baseUrl.hintSelfHosted",
          "Your server's OpenAI API URL, usually ending in /v1. http:// is fine inside your network.",
        )
      : azure
        ? t("llmProviders.baseUrl.hintAzure", "Your Azure OpenAI resource endpoint, e.g. {{example}}.", {
            example: AZURE_EXAMPLE_BASE_URL,
          })
        : provider === "ollama"
          ? t("llmProviders.baseUrl.hintOllama", "Leave blank to use the server's configured Ollama URL.")
          : t(
              "llmProviders.baseUrl.hintOptional",
              "Only needed for a proxy, a private deployment or another region.",
            );

  function toggle() {
    if (open) {
      // Closing removes the value: nothing is sent that is not on screen. A
      // region URL stays, as the region picker goes on showing it.
      setOpened(false);
      if (baseUrl && !isRegionUrl) onBaseUrlChange("", true);
    } else {
      focusWanted.current = true;
      setOpened(true);
    }
  }

  return (
    <div className="min-w-0 space-y-2" data-testid={`${idPrefix}-endpoint`}>
      {kind === "region" && (
        <ProviderRegionSelect
          provider={provider}
          baseUrl={baseUrl}
          onBaseUrlChange={(url) => {
            setOpened(false);
            onBaseUrlChange(url, url !== baseUrl);
          }}
          testId={`${idPrefix}-region`}
          inherit={inherited}
          className={inputClassName}
          labelClassName={labelClassName}
        />
      )}
      {!alwaysShown && (
        <button
          type="button"
          onClick={toggle}
          aria-expanded={open}
          aria-controls={panelId}
          data-testid={`${idPrefix}-custom`}
          className="rounded text-[11px] font-medium text-primary underline-offset-2 hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          {open
            ? t("llmProviders.baseUrl.removeCustom", "Remove custom endpoint")
            : t("llmProviders.baseUrl.useCustom", "Use a custom endpoint")}
        </button>
      )}
      <div id={panelId} hidden={!open}>
        {open && (
          <>
            <label htmlFor={inputId} className={labelClassName}>
              {azure
                ? t("llmProviders.baseUrl.azureLabel", "Azure endpoint")
                : t("llmProviders.baseUrl.label", "Base URL")}
              {required ? (
                <span className="text-destructive"> *</span>
              ) : (
                <span className="font-normal"> ({t("llmProviders.optional", "optional")})</span>
              )}
            </label>
            <input
              ref={inputRef}
              id={inputId}
              data-testid={inputId}
              type="url"
              dir="ltr"
              value={baseUrl}
              onChange={(e) => {
                setOpened(true);
                onBaseUrlChange(e.target.value, false);
              }}
              placeholder={placeholder}
              aria-required={required || undefined}
              aria-invalid={flagged || undefined}
              aria-describedby={
                error ? `${inputId}-error` : [`${inputId}-hint`, invalid && describedBy].filter(Boolean).join(" ")
              }
              className={cn(
                "w-full rounded-lg border border-input bg-background px-3 py-1.5 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring",
                inputClassName,
                // The message's own tone: a wizard that only warns draws no red border.
                invalid && "border-destructive",
              )}
            />
            {/* The message takes the hint's place: both say what to enter. */}
            {error ? (
              <p id={`${inputId}-error`} role="alert" className={errorClassName}>
                {error}
              </p>
            ) : (
              <p id={`${inputId}-hint`} className="mt-1 text-[11px] text-muted-foreground">
                {hint}
              </p>
            )}
          </>
        )}
      </div>
    </div>
  );
}
