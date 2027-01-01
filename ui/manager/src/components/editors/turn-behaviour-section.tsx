import { memo, useId } from "react";
import { useTranslation } from "react-i18next";
import { Timer } from "lucide-react";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import type { AgentEdit } from "@/lib/agent-draft";
import { AdvancedSettings, NumberField, SettingsHint, settingsFieldClass } from "./settings-fields";

/** `TurnDeadline` in the backend, which caps larger values instead of refusing them. */
const MAX_BUDGET_MS = 600_000;
const MAX_RESERVE_MS = 60_000;
const DEFAULT_RESERVE_MS = 1500;

/**
 * How long one answer may take, and what happens to it when the person leaves.
 * The save refuses nothing here, so a value that does not do what it says gets
 * a warning instead of blocking the page.
 */
export const TurnBehaviourSection = memo(function TurnBehaviourSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  openByDefault = false,
}: {
  agent: Agent;
  onChange: AgentEdit;
  disabled?: boolean;
  modified?: boolean;
  /** Opens the section on first show, whatever it holds. */
  openByDefault?: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const { turnDeadlineMs: deadline, turnDeadlineReserveMs: reserve, streamingClientDisconnect } = agent;
  // The backend reads it in any case.
  const disconnect = streamingClientDisconnect?.trim().toLowerCase();

  // An absent field follows the default; a stored null would only say so less clearly.
  function set<K extends "turnDeadlineMs" | "turnDeadlineReserveMs" | "streamingClientDisconnect">(key: K, value: Agent[K] | undefined) {
    const next = { ...agent };
    if (value === undefined) delete next[key];
    else next[key] = value;
    onChange(next);
  }
  const ms = (n: number | undefined) => (n === undefined ? undefined : Math.round(n));

  // Zero and less mean "no limit" to the backend; a negative reserve means its default.
  const limited = deadline != null && deadline > 0;
  const effectiveReserve = reserve == null || reserve < 0 ? DEFAULT_RESERVE_MS : Math.min(reserve, MAX_RESERVE_MS);
  let warning: string | null = null;
  if (deadline != null && deadline <= 0) {
    warning = t("agentDetail.turn.warnNoLimit", "0 or less means no limit. Leave the field empty instead.");
  } else if (limited && deadline > MAX_BUDGET_MS) {
    warning = t("agentDetail.turn.warnCapped", "Longer than {{max}} seconds is treated as {{max}} seconds.", { max: MAX_BUDGET_MS / 1000 });
  } else if (limited && deadline <= effectiveReserve) {
    warning = t("agentDetail.turn.warnReserve", "Leaves no time for the model: the reserve for the fallback answer is just as long.");
  }

  const known = ["cancel", "finish"];
  const configured = deadline != null || reserve != null || !!disconnect;

  return (
    <EditorSection
      label={t("agentDetail.turn.title", "Response time and disconnects")}
      icon={Timer}
      accent="text-sky-500"
      variant="card"
      modified={modified}
      defaultOpen={openByDefault || configured}
      toggleTestId="turn-behaviour-toggle"
    >
      <div className="space-y-4" data-testid="turn-behaviour-section">
        <div className="space-y-1">
          <div className="max-w-60">
            <NumberField
              label={t("agentDetail.turn.deadline", "Longest time for one answer (seconds)")}
              value={deadline}
              onChange={(n) => set("turnDeadlineMs", ms(n))}
              factor={0.001}
              placeholder={t("agentDetail.turn.noLimit", "No limit")}
              min={1}
              max={MAX_BUDGET_MS / 1000}
              step="any"
              disabled={disabled}
              describedBy={`${id}-deadline-hint${warning ? ` ${id}-warning` : ""}`}
              testId="turn-deadline"
            />
          </div>
          {warning && (
            <p id={`${id}-warning`} className="text-[10px] text-warn-700 dark:text-warn-400" data-testid="turn-warning">
              {warning}
            </p>
          )}
          <SettingsHint id={`${id}-deadline-hint`}>
            {t(
              "agentDetail.turn.deadlineHint",
              "Retries, cascade steps and API calls then share this time, so the agent still answers, if need be with its fallback, before a caller gives up. A caller can only ask for less. A streamed model answer is not cut off yet.",
            )}
          </SettingsHint>
        </div>

        <div className="space-y-1">
          <label htmlFor={`${id}-disconnect`} className="mb-0.5 block text-xs font-medium text-foreground">
            {t("agentDetail.turn.disconnect", "When someone leaves while the answer is streaming")}
          </label>
          <select
            id={`${id}-disconnect`}
            className={settingsFieldClass}
            value={disconnect ?? ""}
            onChange={(e) => set("streamingClientDisconnect", e.target.value || undefined)}
            disabled={disabled}
            aria-describedby={`${id}-disconnect-hint`}
            data-testid="turn-disconnect"
          >
            <option value="">{t("agentDetail.turn.disconnectDefault", "Deployment default")}</option>
            <option value="finish">{t("agentDetail.turn.disconnectFinish", "Finish the answer, so it is there when they return")}</option>
            <option value="cancel">{t("agentDetail.turn.disconnectCancel", "Stop and discard the message and the answer")}</option>
            {disconnect && !known.includes(disconnect) && (
              <option value={disconnect}>{t("agentDetail.storedValueUnknown", "{{value}} (not a known value)", { value: disconnect })}</option>
            )}
          </select>
          <SettingsHint id={`${id}-disconnect-hint`}>
            {t(
              "agentDetail.turn.disconnectHint",
              "The deployment stops the answer unless your operator changed that. Finishing costs the full answer even if nobody reads it.",
            )}
          </SettingsHint>
        </div>

        <AdvancedSettings label={t("agentDetail.turn.advanced", "Advanced")} defaultOpen={reserve != null} testId="turn-advanced">
          <div className="max-w-60">
            <NumberField
              label={t("agentDetail.turn.reserve", "Kept back for the fallback answer (seconds)")}
              hint={t("agentDetail.turn.reserveHint", "Part of the time above. No model or API call may use it. At most {{max}} seconds.", { max: MAX_RESERVE_MS / 1000 })}
              value={reserve}
              onChange={(n) => set("turnDeadlineReserveMs", ms(n))}
              factor={0.001}
              placeholder={String(DEFAULT_RESERVE_MS / 1000)}
              min={0}
              max={MAX_RESERVE_MS / 1000}
              step="any"
              disabled={disabled}
              testId="turn-reserve"
            />
          </div>
        </AdvancedSettings>
      </div>
    </EditorSection>
  );
});
