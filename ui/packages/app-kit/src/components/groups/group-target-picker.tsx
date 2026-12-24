import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, RefreshCw, Users, X } from "lucide-react";
import { useGroupOptions } from "../../hooks/use-group-options";
import { isApiError } from "../../lib/api-client";
import { MAX_ALLOWED_GROUP_TARGETS } from "../../lib/group-targets";

/**
 * One team by name. A stored id outside the list stays selectable and is marked;
 * where the list cannot be read (refused, failed) or is cut off, the id can still
 * be typed.
 */
export function GroupSelect({
  value,
  onChange,
  selfGroupId,
  className,
}: {
  value: string;
  onChange: (groupId: string) => void;
  /** Never offered: a team cannot hand work to itself. */
  selfGroupId?: string;
  className?: string;
}) {
  const { t } = useTranslation();
  const { data, isLoading } = useGroupOptions();
  const options = data?.teams;
  const idInput = (testClass?: string) => (
    <input
      value={value}
      onChange={(e) => onChange(e.target.value)}
      placeholder={t("teamHandoff.config.groupIdPlaceholder", "target group id")}
      aria-label={t("teamHandoff.config.groupIdPlaceholder", "target group id")}
      className={testClass}
      data-testid="group-select-id"
    />
  );
  if (isLoading) {
    // Not the text field below: it would be swapped for a list under the reader's hands.
    return (
      <select
        value={value}
        disabled
        aria-label={t("groups.groupTargets.team", "Team")}
        className={className}
        data-testid="group-select-loading"
      >
        <option value={value}>{t("groups.groupTargets.loading", "Loading teams…")}</option>
      </select>
    );
  }
  if (!options) return idInput(className);
  const offered = options.filter((o) => o.id !== selfGroupId || o.id === value);
  const names = offered.map((o) => o.name);
  const select = (
    <select
      value={value}
      onChange={(e) => onChange(e.target.value)}
      aria-label={t("groups.groupTargets.team", "Team")}
      className={className}
      data-testid="group-select"
    >
      <option value="">{t("groups.groupTargets.choose", "Choose a team…")}</option>
      {value && !offered.some((o) => o.id === value) && (
        <option value={value}>
          {data?.incomplete ? value : `${value} (${t("groups.groupTargets.unknown", "Not among the teams you can see")})`}
        </option>
      )}
      {offered.map((o) => (
        <option key={o.id} value={o.id}>
          {names.filter((n) => n === o.name).length > 1 ? `${o.name} (${o.id})` : o.name}
        </option>
      ))}
    </select>
  );
  if (!data?.incomplete) return select;
  return (
    <>
      {select}
      {idInput(className)}
    </>
  );
}

/**
 * The teams a group's members may start a discussion with
 * (`dynamicAgents.allowedGroupTargets`, the `delegate_to_group` tool), picked
 * from the teams the caller can list.
 *
 * "None" is off here: unlike the agent allow-list beside it, an empty list never
 * means "any", and the text says so. A stored id that is not in the list (deleted,
 * or not visible to this person) stays, marked, until somebody removes it.
 */
export function GroupTargetPicker({
  value,
  onChange,
  selfGroupId,
  waitSeconds,
  turnSeconds,
}: {
  value: readonly string[];
  onChange: (next: string[]) => void;
  /** The group being edited: never offered, because the backend refuses it. */
  selfGroupId?: string;
  /** `delegationTimeoutSeconds`: how long a member waits for the other team. */
  waitSeconds?: number;
  /** `protocol.agentTimeoutSeconds`: when the waiting member's own turn ends. */
  turnSeconds?: number;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const { data, isLoading, isError, error, refetch } = useGroupOptions();
  const options = data?.teams;
  const [typed, setTyped] = useState("");
  const nameOf = new Map((options ?? []).map((o) => [o.id, o.name]));
  const addable = (options ?? []).filter((o) => o.id !== selfGroupId && !value.includes(o.id));
  const names = addable.map((o) => o.name);
  // Two teams may share a name; only then is the id worth reading.
  const optionLabel = (o: { id: string; name: string }) =>
    names.filter((n) => n === o.name).length > 1 ? `${o.name} (${o.id})` : o.name;
  const forbidden = isError && isApiError(error) && error.status === 403;
  const full = value.length >= MAX_ALLOWED_GROUP_TARGETS;
  const addTyped = () => {
    const id = typed.trim();
    if (!id || id === selfGroupId || value.includes(id)) return;
    onChange([...value, id]);
    setTyped("");
  };
  const answerTooLate =
    value.length > 0 && waitSeconds != null && turnSeconds != null && turnSeconds > 0 && waitSeconds >= turnSeconds;

  return (
    <div className="space-y-2" data-testid="group-target-picker">
      <p id={`${uid}-label`} className="text-xs font-medium text-foreground">
        {t("groups.groupTargets.label", "Teams members may start")}
      </p>
      {value.length === 0 ? (
        <p className="text-xs text-muted-foreground" data-testid="group-target-none">
          {t("groups.groupTargets.none", "No team listed, so members cannot start another team's discussion.")}
        </p>
      ) : (
        <ul className="space-y-1" aria-labelledby={`${uid}-label`}>
          {value.map((id, i) => {
            const name = nameOf.get(id);
            return (
              <li
                key={`${id}-${i}`}
                className="flex items-center gap-2 rounded-md border border-border bg-background px-2 py-1.5"
                data-testid={`group-target-${id}`}
              >
                <Users className="h-3.5 w-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
                <div className="min-w-0 flex-1">
                  <p className={`truncate text-xs text-foreground ${name ? "font-medium" : "font-mono"}`} title={id}>
                    {name ?? id}
                  </p>
                  {id === selfGroupId ? (
                    <p className="text-[10px] text-warn-600 dark:text-warn-400">
                      {t(
                        "groups.groupTargets.self",
                        "This is the team itself: members cannot start it from inside its own discussion.",
                      )}
                    </p>
                  ) : (
                    options &&
                    !data?.incomplete &&
                    !name && (
                      <p
                        className="text-[10px] text-warn-600 dark:text-warn-400"
                        data-testid={`group-target-unknown-${id}`}
                      >
                        {t("groups.groupTargets.unknown", "Not among the teams you can see")}
                      </p>
                    )
                  )}
                </div>
                <button
                  type="button"
                  onClick={() => onChange(value.filter((_, j) => j !== i))}
                  aria-label={t("groups.groupTargets.remove", "Remove {{name}}", { name: name ?? id })}
                  className="rounded p-1 text-muted-foreground hover:bg-secondary hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                  data-testid={`group-target-remove-${id}`}
                >
                  <X className="h-3.5 w-3.5" aria-hidden="true" />
                </button>
              </li>
            );
          })}
        </ul>
      )}

      {isLoading ? (
        <p className="text-xs text-muted-foreground" role="status">
          {t("groups.groupTargets.loading", "Loading teams…")}
        </p>
      ) : isError ? (
        <div className="flex flex-wrap items-center gap-2 text-xs text-destructive" role="alert" data-testid="group-target-error">
          <span>
            {forbidden
              ? t("groups.groupTargets.forbidden", "You are not allowed to list teams, so none can be added here.")
              : t("groups.groupTargets.error", "The list of teams could not be loaded.")}
          </span>
          {!forbidden && (
            <button
              type="button"
              onClick={() => void refetch()}
              className="inline-flex items-center gap-1 rounded font-medium text-primary hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              data-testid="group-target-retry"
            >
              <RefreshCw className="h-3 w-3" aria-hidden="true" />
              {t("common.retry", "Retry")}
            </button>
          )}
        </div>
      ) : full ? (
        <p className="text-xs text-muted-foreground">
          {t("groups.groupTargets.limit", "At most {{max}} teams.", { max: MAX_ALLOWED_GROUP_TARGETS })}
        </p>
      ) : (
        <select
          value=""
          onChange={(e) => e.target.value && onChange([...value, e.target.value])}
          disabled={addable.length === 0}
          aria-label={t("groups.groupTargets.add", "Add a team…")}
          className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
          data-testid="group-target-add"
        >
          <option value="">
            {addable.length === 0
              ? t("groups.groupTargets.noMore", "No other team to add")
              : t("groups.groupTargets.add", "Add a team…")}
          </option>
          {addable.map((o) => (
            <option key={o.id} value={o.id}>
              {optionLabel(o)}
            </option>
          ))}
        </select>
      )}

      {data?.incomplete && !full && (
        <div className="space-y-1">
          <p className="text-[11px] text-muted-foreground">
            {t("groups.groupTargets.incomplete", "Not every team is listed. Type the id of a team that is missing.")}
          </p>
          <div className="flex gap-1.5">
            <input
              value={typed}
              onChange={(e) => setTyped(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  addTyped();
                }
              }}
              aria-label={t("teamHandoff.config.groupIdPlaceholder", "target group id")}
              placeholder={t("teamHandoff.config.groupIdPlaceholder", "target group id")}
              className="h-8 min-w-0 flex-1 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="group-target-typed"
            />
            <button
              type="button"
              onClick={addTyped}
              className="rounded-md border border-input px-2 text-xs text-foreground hover:bg-secondary focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              data-testid="group-target-typed-add"
            >
              {t("common.add", "Add")}
            </button>
          </div>
        </div>
      )}

      {answerTooLate && (
        <p
          className="flex items-start gap-1.5 text-[11px] text-warn-600 dark:text-warn-400"
          data-testid="group-target-wait-warning"
        >
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" />
          {t(
            "groups.groupTargets.wait",
            "Members wait up to {{wait}} seconds for the other team, but their own turn ends after {{turn}} seconds. Set the delegation timeout below the turn timeout, or the answer comes too late.",
            { wait: waitSeconds, turn: turnSeconds },
          )}
        </p>
      )}
      <p className="text-[11px] text-muted-foreground">
        {t(
          "groups.groupTargets.needs",
          "Each member agent also needs built-in tools switched on, with delegate_to_group among them, and the person in the conversation must be allowed to use the other team.",
        )}
      </p>
    </div>
  );
}
