import { memo, useEffect, useId, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link, useLocation } from "react-router-dom";
import { HeartPulse, Plus } from "lucide-react";
import type { Agent, AgentHealthConfig } from "@eddi/app-kit/lib/api/agents";
import { ChipInput } from "@eddi/app-kit/components/shared/chip-input";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import type { AgentEdit } from "@/lib/agent-draft";
import { useOutcomeSuggestions } from "@/components/health/use-agent-health";
import { enumLabel } from "@/components/health/format";
import {
  DECLARABLE_OUTCOMES,
  HEALTH_LIMITS,
  INTERACTIVE_ORIGINS,
  NO_OUTCOME,
  actionNameError,
  eventTypeError,
  healthConfigErrors,
  healthConfigInvalid,
  type MappingError,
} from "@/lib/health-config";
import { OutcomeMappingEditor } from "./outcome-mapping-editor";
import { AdvancedSettings, CheckField, SettingsError, SettingsGroup, SettingsHint, settingsFieldClass } from "./settings-fields";

/**
 * `healthConfig` — how Agent Health decides whether a conversation did its job.
 * Every field the backend knows, with its save-time rules mirrored in
 * `healthConfigErrors`. `#outcomes` (the link from the Health panel's outcome
 * suggestions) opens the section and brings it into view.
 */
export const HealthConfigSection = memo(function HealthConfigSection({
  agent,
  agentId,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
  onPendingChange,
}: {
  agent: Agent;
  agentId: string;
  onChange: AgentEdit;
  disabled?: boolean;
  modified?: boolean;
  /** Told whether the section holds a value the backend would refuse. */
  onValidityChange?: (invalid: boolean) => void;
  /** Told whether text was typed but not added: an edit the document does not hold yet. */
  onPendingChange?: (pending: boolean) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const { hash, key: locationKey, search } = useLocation();
  const linked = hash === "#outcomes";
  // Changes only when the link is followed: leaving the hash (a tab click) must
  // not remount, and so collapse, the section.
  const [followed, setFollowed] = useState(linked ? locationKey : null);
  if (linked && followed !== locationKey) setFollowed(locationKey);
  const rootRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (linked) rootRef.current?.scrollIntoView?.({ block: "start" });
  }, [linked, locationKey]);

  const config = useMemo<AgentHealthConfig>(() => agent.healthConfig ?? {}, [agent.healthConfig]);
  const errors = useMemo(() => healthConfigErrors(agent.healthConfig), [agent.healthConfig]);
  const outcomes = config.outcomes ?? {};
  const events = config.outcomeEvents ?? {};
  const windows = config.inactivityWindowHours ?? {};
  const refs = config.externalRefs ?? [];

  // Typed but not added yet. Kept here, so collapsing the section does not lose it.
  const [pendingAction, setPendingAction] = useState("");
  const [pendingEvent, setPendingEvent] = useState("");
  const [pendingRef, setPendingRef] = useState("");

  const mappingMessage = (error: MappingError | null | undefined): string | null => {
    switch (error) {
      case "reserved":
        return t("agentDetail.outcomes.errReserved", "This built-in action says nothing about how a conversation went.");
      case "tooLong":
      case "blank":
        return t("agentDetail.outcomes.errActionLength", "An action name has 1 to {{max}} characters.", { max: HEALTH_LIMITS.maxActionLength });
      case "eventType":
        return t("agentDetail.outcomes.errEventType", "Use letters, digits and _ . : / - (at most 128 characters).");
      case "outcome":
        return t("agentDetail.outcomes.errChoose", "Choose an outcome.");
      default:
        return null;
    }
  };
  const pendingMessage = (name: string, entries: Record<string, string>, check: (name: string) => MappingError | null) => {
    if (!name) return null;
    if (Object.keys(entries).includes(name)) return t("agentDetail.outcomes.errDuplicate", "{{name}} is already in the list.", { name });
    return mappingMessage(check(name));
  };
  const pendingActionError = pendingMessage(pendingAction.trim(), outcomes, actionNameError);
  const pendingEventError = pendingMessage(pendingEvent.trim(), events, eventTypeError);

  // A name that was refused is not in the draft, so a save would drop it silently.
  const invalid = healthConfigInvalid(errors) || pendingActionError !== null || pendingEventError !== null;
  useEffect(() => {
    onValidityChange?.(invalid);
    return () => onValidityChange?.(false);
  }, [invalid, onValidityChange]);
  const pending = [pendingAction, pendingEvent, pendingRef].some((text) => text.trim() !== "");
  useEffect(() => {
    onPendingChange?.(pending);
    return () => onPendingChange?.(false);
  }, [pending, onPendingChange]);

  function patch(next: Partial<AgentHealthConfig>) {
    onChange({ ...agent, healthConfig: { ...config, ...next } });
  }
  function setWindow(origin: string, text: string) {
    const next = { ...windows };
    if (text.trim() === "") delete next[origin];
    else next[origin] = Number(text);
    patch({ inactivityWindowHours: next });
  }

  const outcomeOptions = DECLARABLE_OUTCOMES.map((value) => ({ value: value as string, label: enumLabel(t, "outcome", value) }));
  const eventOptions = [{ value: NO_OUTCOME, label: t("agentDetail.outcomes.countOnly", "Count only") }, ...outcomeOptions];
  // The origins that get an outcome, plus any other the stored document names.
  const origins = [...INTERACTIVE_ORIGINS, ...Object.keys(windows).filter((o) => !(INTERACTIVE_ORIGINS as readonly string[]).includes(o))];
  const tooMany = (max: number) => t("agentDetail.outcomes.errTooMany", "At most {{max}} entries.", { max });

  const refMessage = () => {
    const name = errors.ref?.name ?? "";
    switch (errors.ref?.code) {
      case "tooMany":
        return tooMany(HEALTH_LIMITS.maxExternalRefs);
      case "name":
        return t(
          "agentDetail.outcomes.errRefName",
          "“{{name}}” is not a property name: start with a letter, then use letters, digits, _ . or - (at most 64 characters).",
          { name },
        );
      case "duplicate":
        return t("agentDetail.outcomes.errDuplicate", "{{name}} is already in the list.", { name });
      case "identifier":
        return t(
          "agentDetail.outcomes.errRefIdentifier",
          "“{{name}}” looks like personal data. Use a business reference such as orderId, or store the values as hashes.",
          { name },
        );
      default:
        return null;
    }
  };
  const refError = refMessage();

  return (
    <div ref={rootRef} className="scroll-mt-4">
      <EditorSection
        // Following the link again reopens a section collapsed meanwhile.
        key={followed ?? "section"}
        label={t("agentDetail.outcomes.title", "Health: conversation outcomes")}
        icon={HeartPulse}
        accent="text-emerald-600 dark:text-emerald-400"
        variant="card"
        modified={modified}
        defaultOpen={followed !== null || !!agent.healthConfig}
        toggleTestId="health-config-toggle"
      >
        <div className="space-y-4" data-testid="health-config-section">
          <SettingsHint>
            {t(
              "agentDetail.outcomes.description",
              "Tells Agent Health how to judge whether people got what they came for. Conversations are judged by the version they ran on, so a change counts from the version you save and deploy.",
            )}
          </SettingsHint>
          <Link
            to={{ search, hash: "#health" }}
            replace
            className="inline-block text-xs font-medium text-primary underline-offset-2 hover:underline"
            data-testid="outcomes-health-link"
          >
            {t("agentDetail.links.health", "See the results in Health")}
          </Link>

          <SettingsGroup
            title={t("agentDetail.outcomes.actionsTitle", "What this agent's actions mean")}
            hint={t(
              "agentDetail.outcomes.actionsHint",
              "When the agent emits one of these actions, the conversation ends with that outcome. If several occur, the last one counts.",
            )}
          >
            <OutcomeMappingEditor
              entries={outcomes}
              onChange={(next) => patch({ outcomes: next })}
              options={outcomeOptions}
              newValue=""
              pending={pendingAction}
              onPendingChange={setPendingAction}
              pendingError={pendingActionError}
              rowError={(name) => mappingMessage(errors.outcomes[name])}
              nameLabel={t("agentDetail.outcomes.actionName", "Action name")}
              placeholder={t("agentDetail.outcomes.actionPlaceholder", "e.g. order_confirmed")}
              disabled={disabled}
              empty={t(
                "agentDetail.outcomes.actionsEmpty",
                "Nothing mapped yet. Agent Health then relies on assumptions, such as people going quiet after a good answer.",
              )}
              testId="outcome-actions"
            />
            {errors.tooManyOutcomes && <SettingsError testId="outcome-actions-too-many">{tooMany(HEALTH_LIMITS.maxOutcomeMappings)}</SettingsError>}
            {!disabled && (
              <SuggestedActions agentId={agentId} mapped={outcomes} onAdd={(action, outcome) => patch({ outcomes: { ...outcomes, [action]: outcome } })} />
            )}
          </SettingsGroup>

          <CheckField
            label={t("agentDetail.outcomes.silence", "Count a quiet ending as resolved")}
            hint={t(
              "agentDetail.outcomes.silenceHint",
              "Applies when the last reply succeeded, left no question open and was not rated badly. Switched off, such conversations count as “Ended quietly”. The resolution rate always shows how much of it rests on silence.",
            )}
            checked={config.assumeResolvedOnSilence !== false}
            onChange={(assumeResolvedOnSilence) => patch({ assumeResolvedOnSilence })}
            disabled={disabled}
            testId="outcome-silence"
          />
          <CheckField
            label={t("agentDetail.outcomes.selfReport", "Let the model report the outcome itself")}
            hint={t(
              "agentDetail.outcomes.selfReportHint",
              "Weak evidence, always shown apart. The LLM task must also have built-in tools switched on, and list report_conversation_outcome if it uses a whitelist.",
            )}
            checked={config.selfReportTool === true}
            onChange={(selfReportTool) => patch({ selfReportTool })}
            disabled={disabled}
            testId="outcome-self-report"
          />

          <SettingsGroup
            title={t("agentDetail.outcomes.businessTitle", "What your business systems report")}
            hint={t(
              "agentDetail.outcomes.businessHint",
              "A signed webhook can report what happened afterwards, for example that an order was placed. Such an event outranks all other evidence. It needs a webhook channel with a health-outcomes target.",
            )}
          >
            <div className="space-y-1">
              <span className="block text-xs font-medium">{t("agentDetail.outcomes.refs", "Properties that identify the business object")}</span>
              <SettingsHint>
                {t(
                  "agentDetail.outcomes.refsHint",
                  "Up to {{max}} conversation properties, such as orderId, by which events are matched. Something in the agent must set them: a property step, an API call or the model. Secrets are never recorded.",
                  { max: HEALTH_LIMITS.maxExternalRefs },
                )}
              </SettingsHint>
              <ChipInput
                values={refs}
                onChange={(externalRefs) => patch({ externalRefs })}
                pending={pendingRef}
                onPendingChange={setPendingRef}
                inputLabel={t("agentDetail.outcomes.refInput", "Add a property name")}
                placeholder={t("agentDetail.outcomes.refPlaceholder", "e.g. orderId")}
                readOnly={disabled}
                invalid={!!refError}
                errorId={refError ? `${id}-refs` : undefined}
                testId="outcome-refs"
                ltr
              />
              {refError && (
                <SettingsError id={`${id}-refs`} testId="outcome-refs-error">
                  {refError}
                </SettingsError>
              )}
            </div>
            <CheckField
              label={t("agentDetail.outcomes.hashRefs", "Store these values only as hashes")}
              hint={t(
                "agentDetail.outcomes.hashRefsHint",
                "Required for names that look like personal data, such as email. Switch it on before the agent records values: from then on events are matched by hash. Needs the secrets vault.",
              )}
              checked={config.hashRefs === true}
              onChange={(hashRefs) => patch({ hashRefs })}
              disabled={disabled}
              testId="outcome-hash-refs"
            />
            <div className="space-y-1">
              <span className="block text-xs font-medium">{t("agentDetail.outcomes.events", "Event types")}</span>
              <SettingsHint>
                {t(
                  "agentDetail.outcomes.eventsHint",
                  "Each type becomes a measure in Agent Health. “Count only” leaves the outcome of the conversation alone.",
                )}
              </SettingsHint>
              <OutcomeMappingEditor
                // The backend reads a null outcome as "count only".
                entries={Object.fromEntries(Object.entries(events).map(([type, outcome]) => [type, outcome ?? NO_OUTCOME]))}
                onChange={(next) => patch({ outcomeEvents: next })}
                options={eventOptions}
                newValue={NO_OUTCOME}
                pending={pendingEvent}
                onPendingChange={setPendingEvent}
                pendingError={pendingEventError}
                rowError={(name) => mappingMessage(errors.events[name])}
                nameLabel={t("agentDetail.outcomes.eventName", "Event type")}
                placeholder={t("agentDetail.outcomes.eventPlaceholder", "e.g. order.placed")}
                disabled={disabled}
                empty={t("agentDetail.outcomes.eventsEmpty", "No event types yet.")}
                testId="outcome-events"
              />
              {errors.tooManyEvents && <SettingsError testId="outcome-events-too-many">{tooMany(HEALTH_LIMITS.maxOutcomeEvents)}</SettingsError>}
            </div>
          </SettingsGroup>

          <AdvancedSettings
            label={t("agentDetail.outcomes.windows", "When a quiet conversation counts as over")}
            defaultOpen={Object.keys(windows).length > 0}
            forceOpen={Object.keys(errors.windows).length > 0}
            testId="outcome-windows"
          >
            <SettingsHint>
              {t(
                "agentDetail.outcomes.windowsHint",
                "Hours without a message, by where the conversation takes place ({{min}} to {{max}}). Empty follows the deployment, which uses 24 hours, and 72 for email, unless your operator changed it.",
                { min: HEALTH_LIMITS.minWindowHours, max: HEALTH_LIMITS.maxWindowHours },
              )}
            </SettingsHint>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              {origins.map((origin) => {
                const error = errors.windows[origin];
                return (
                  <label key={origin} className="block min-w-0 text-[10px] text-muted-foreground">
                    {enumLabel(t, "origin", origin)}
                    <input
                      type="number"
                      min={HEALTH_LIMITS.minWindowHours}
                      max={HEALTH_LIMITS.maxWindowHours}
                      step={1}
                      className={settingsFieldClass}
                      value={Number.isNaN(windows[origin]) ? "" : (windows[origin] ?? "")}
                      placeholder={t("agentDetail.outcomes.deploymentDefault", "Deployment default")}
                      onChange={(e) => setWindow(origin, e.target.value)}
                      disabled={disabled}
                      aria-invalid={!!error}
                      aria-describedby={error ? `${id}-window-${origin}` : undefined}
                      data-testid={`outcome-window-${origin}`}
                    />
                    {error && (
                      <SettingsError id={`${id}-window-${origin}`} testId={`outcome-window-error-${origin}`}>
                        {error === "origin"
                          ? t("agentDetail.outcomes.errOrigin", "Not a known source of conversations. Clear this value.")
                          : t("agentDetail.outcomes.errWindow", "A whole number from {{min}} to {{max}}.", {
                              min: HEALTH_LIMITS.minWindowHours,
                              max: HEALTH_LIMITS.maxWindowHours,
                            })}
                      </SettingsError>
                    )}
                  </label>
                );
              })}
            </div>
          </AdvancedSettings>
        </div>
      </EditorSection>
    </div>
  );
});

/**
 * Actions that end many conversations and are not mapped yet, one click to add.
 * A help, not a requirement: while it loads, on an error (no permission, health
 * switched off) and with nothing to suggest it shows nothing.
 */
function SuggestedActions({
  agentId,
  mapped,
  onAdd,
}: {
  agentId: string;
  mapped: Record<string, string>;
  onAdd: (action: string, outcome: string) => void;
}) {
  const { t } = useTranslation();
  const suggestions = useOutcomeSuggestions(agentId);
  const declarable: readonly string[] = DECLARABLE_OUTCOMES;
  const open = (suggestions.data?.items ?? []).filter((s) => !Object.keys(mapped).includes(s.action) && actionNameError(s.action) === null);
  if (open.length === 0) return null;
  return (
    <div className="space-y-1.5 rounded-md bg-muted/50 p-2" data-testid="outcome-suggested">
      <p className="text-[10px] font-medium text-foreground">{t("agentDetail.outcomes.suggested", "Often the last action of a conversation, not mapped yet")}</p>
      <ul className="flex flex-wrap gap-1.5">
        {open.map((s) => {
          const outcome = s.suggested && declarable.includes(s.suggested) ? s.suggested : "";
          return (
            <li key={s.action} className="min-w-0">
              <button
                type="button"
                onClick={() => onAdd(s.action, outcome)}
                className="inline-flex max-w-full flex-wrap items-center gap-1 rounded-md border border-input bg-background px-2 py-1 text-start text-[11px] text-foreground hover:bg-secondary focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                data-testid={`outcome-suggested-${s.action}`}
              >
                <Plus className="h-3 w-3 shrink-0" aria-hidden="true" />
                <code dir="ltr" className="break-all">
                  {s.action}
                </code>
                {outcome && <span>→ {enumLabel(t, "outcome", outcome)}</span>}
                <span className="text-muted-foreground">
                  {t("health.count.sessions", { count: s.sessionsEndingWith, defaultValue: "{{count}} sessions" })}
                </span>
              </button>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
