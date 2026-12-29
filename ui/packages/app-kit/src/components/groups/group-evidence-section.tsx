import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Plus, X } from "lucide-react";
import { EVIDENCE_MAX_GROUPS, type EvidenceConfig } from "@eddi/core/groups";
import { GroupSelect } from "./group-target-picker";

/** What `EvidenceConfigValidator` accepts as a group id. */
const GROUP_ID = /^[A-Za-z0-9-]{1,64}$/;

export type EvidenceProblem = "badId" | "twice" | "tooMany";

export function evidenceProblem(config: EvidenceConfig | null | undefined): EvidenceProblem | null {
  for (const ids of [config?.sharedWith ?? [], config?.readFrom ?? []]) {
    if (ids.length > EVIDENCE_MAX_GROUPS) return "tooMany";
    if (ids.some((id) => !GROUP_ID.test(id))) return "badId";
    if (new Set(ids).size !== ids.length) return "twice";
  }
  return null;
}

let rowSeq = 0;
const newRowKey = () => `evidence-row-${++rowSeq}`;

function GroupList({
  label, hint, ids, onChange, selfGroupId, testId,
}: {
  label: string;
  hint: string;
  ids: string[];
  onChange: (ids: string[]) => void;
  selfGroupId?: string;
  testId: string;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const [keys, setKeys] = useState<string[]>(() => ids.map(newRowKey));
  if (keys.length !== ids.length) setKeys(ids.map((_, i) => keys[i] ?? newRowKey()));

  return (
    <div className="space-y-1" role="group" aria-labelledby={`${uid}-label`} data-testid={testId}>
      <p id={`${uid}-label`} className="text-[10px] font-medium text-foreground">{label}</p>
      <p className="text-[10px] text-muted-foreground">{hint}</p>
      {ids.map((id, i) => (
        <div key={keys[i] ?? i} className="flex items-center gap-1.5">
          <GroupSelect
            value={id}
            selfGroupId={selfGroupId}
            className="h-7 min-w-0 flex-1 rounded-md border border-input bg-background px-2 text-xs"
            onChange={(next) => onChange(ids.map((other, at) => (at === i ? next : other)))}
          />
          <button
            type="button"
            className="text-muted-foreground hover:text-destructive"
            aria-label={t("groups.evidence.removeTeam", "Remove team {{number}} from {{list}}", { number: i + 1, list: label })}
            onClick={() => {
              setKeys(keys.filter((_, at) => at !== i));
              onChange(ids.filter((_, at) => at !== i));
            }}
          >
            <X className="h-3.5 w-3.5" aria-hidden="true" />
          </button>
        </div>
      ))}
      <button
        type="button"
        className="inline-flex items-center gap-1 text-[10px] font-medium text-primary hover:underline disabled:opacity-50"
        disabled={ids.length >= EVIDENCE_MAX_GROUPS}
        onClick={() => {
          setKeys([...keys, newRowKey()]);
          onChange([...ids, ""]);
        }}
        data-testid={`${testId}-add`}
      >
        <Plus className="h-3 w-3" aria-hidden="true" />
        {t("groups.evidence.addTeam", "Add team")}
      </button>
    </div>
  );
}

/** `evidenceConfig` of a group, mounted in {@link GroupAdvancedEditor} beside the shared artifacts. */
export function GroupEvidenceSection({
  value, onChange, selfGroupId,
}: {
  value: EvidenceConfig | null | undefined;
  onChange: (value: EvidenceConfig | undefined) => void;
  selfGroupId?: string;
}) {
  const { t } = useTranslation();
  const enabled = !!value?.allowEvidenceTools;
  const problem = evidenceProblem(value);

  return (
    <section className="space-y-1.5 border-t border-border pt-2.5">
      <label className="flex items-center gap-2 text-xs font-medium text-foreground">
        <input
          type="checkbox"
          checked={enabled}
          onChange={(e) =>
            onChange(e.target.checked ? { ...value, allowEvidenceTools: true, sharedWith: value?.sharedWith ?? [], readFrom: value?.readFrom ?? [] } : undefined)
          }
          className="h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="adv-evidence-enable"
        />
        {t("groups.evidence.label", "Evidence sheets")}
      </label>
      <p className="text-[10px] text-muted-foreground">
        {t("groups.evidence.hint", "Members record claims with their sources; the sheets stay after the discussion. The agents also need built-in tools enabled.")}
      </p>
      {enabled && value && (
        <div className="space-y-2 ps-5">
          <GroupList
            testId="adv-evidence-shared"
            label={t("groups.evidence.sharedWith", "Shared with")}
            hint={t("groups.evidence.sharedWithHint", "These teams may read this team's sheets, if they also list this team.")}
            ids={value.sharedWith ?? []}
            selfGroupId={selfGroupId}
            onChange={(sharedWith) => onChange({ ...value, sharedWith })}
          />
          <GroupList
            testId="adv-evidence-read"
            label={t("groups.evidence.readFrom", "Read from")}
            hint={t("groups.evidence.readFromHint", "This team wants to read these teams' sheets; each must share with it too.")}
            ids={value.readFrom ?? []}
            selfGroupId={selfGroupId}
            onChange={(readFrom) => onChange({ ...value, readFrom })}
          />
        </div>
      )}
      {problem && (
        <p className="text-[10px] text-destructive" data-testid="adv-evidence-error">
          {problem === "tooMany"
            ? t("groups.evidence.tooMany", "At most 20 teams per list.")
            : problem === "twice"
              ? t("groups.evidence.twice", "A team is listed twice.")
              : t("groups.evidence.badId", "Choose a team in every row.")}
        </p>
      )}
    </section>
  );
}
