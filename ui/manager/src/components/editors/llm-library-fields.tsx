import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { ChevronRight, Plus } from "lucide-react";
import { ChipInput } from "@eddi/app-kit/components/shared/chip-input";
import type { DocumentsConfig } from "@eddi/app-kit/components/editors/llm/types";
import { useMyTeams } from "@eddi/app-kit/hooks/use-document-library";
import { cn } from "@eddi/app-kit/lib/utils";
import { documentsValue, type DocumentsNumberPath } from "@/lib/documents/documents-config";
import { isLiveDocumentsKey } from "@/lib/documents/live-keys";

/** The `documents.library` keys this group renders. */
// eslint-disable-next-line react-refresh/only-export-components -- the section's list of rendered paths, kept beside its controls
export const LLM_LIBRARY_PATHS = [
  "library.enabled",
  "library.promote",
  "library.scopes",
  "library.teams",
  "library.memoryCard",
  "library.maxCardsRecalled",
  "library.retentionDays",
] as const;

const SCOPES = ["self", "global", "team"] as const;

const selectCls =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-70";

interface LlmLibraryFieldsProps {
  documents: DocumentsConfig | undefined;
  set: (path: string, value: unknown) => void;
  readOnly?: boolean;
  errorFor: (path: string) => string | undefined;
  fieldError: (path: string) => ReactNode;
  numberField: (path: DocumentsNumberPath) => ReactNode;
}

/**
 * The LLM task's `documents.library` block: whether the agent works with the
 * user's document library, whether it may save files itself and for whom, and
 * how long. As in the rest of the section, a field left at its default writes
 * nothing, and a stored value without a control is shown and kept.
 */
export function LlmLibraryFields({ documents, set, readOnly, errorFor, fieldError, numberField }: LlmLibraryFieldsProps) {
  const { t } = useTranslation();
  const uid = useId();
  const { teams: myTeams } = useMyTeams();
  const [pendingTeam, setPendingTeam] = useState("");
  const [open, setOpen] = useState(() =>
    LLM_LIBRARY_PATHS.some((p) => documentsValue(documents, p) !== undefined && documentsValue(documents, p) !== null),
  );
  const shown = open || LLM_LIBRARY_PATHS.some((p) => errorFor(p) !== undefined);

  const enabled = documentsValue(documents, "library.enabled");
  const promote = documentsValue(documents, "library.promote");
  const memoryCard = documentsValue(documents, "library.memoryCard");
  const strings = (path: string) => {
    const value = documentsValue(documents, path);
    return Array.isArray(value) ? value.filter((v): v is string => typeof v === "string") : [];
  };
  const scopes = strings("library.scopes");
  const teams = strings("library.teams");
  // A stored list, even an empty one, replaces the deployment default.
  const teamsListed = Array.isArray(documentsValue(documents, "library.teams"));
  const offered = SCOPES.filter((s) => isLiveDocumentsKey("library.scopes", s));
  // A scope this form does not know keeps its place: shown, and removable.
  const scopeChoices: string[] = [...offered, ...scopes.filter((s) => !(offered as readonly string[]).includes(s))];

  const setList = (path: string, values: string[]) => set(path, values.length > 0 ? values : undefined);
  const toggleScope = (scope: string, on: boolean) =>
    setList(
      "library.scopes",
      scopeChoices.filter((s) => (s === scope ? on : scopes.includes(s))),
    );

  const scopeLabel = (scope: string) =>
    scope === "self"
      ? t("llmEditor.documents.libraryScopeSelf", "The user, through this agent only")
      : scope === "global"
        ? t("llmEditor.documents.libraryScopeGlobal", "The user, through all their agents")
        : scope === "team"
          ? t("llmEditor.documents.libraryScopeTeam", "A team and administrators (the user confirms each one)")
          : scope;

  const hint = (text: string) => <p className="text-[10px] text-muted-foreground">{text}</p>;

  /** A yes/no key with the deployment default as its third state. */
  const booleanField = (path: string, label: string, value: unknown, defaultLabel: string, testId: string, help: string) => (
    <div className="space-y-0.5">
      <label htmlFor={`${uid}-${path}`} className="mb-0.5 block text-xs font-medium text-foreground">
        {label}
      </label>
      <select
        id={`${uid}-${path}`}
        value={typeof value === "boolean" ? String(value) : ""}
        onChange={(e) => set(path, e.target.value === "" ? undefined : e.target.value === "true")}
        disabled={readOnly}
        aria-invalid={errorFor(path) ? true : undefined}
        className={selectCls}
        data-testid={testId}
      >
        <option value="">{defaultLabel}</option>
        <option value="true">{t("llmEditor.documents.libraryOn", "On")}</option>
        <option value="false">{t("llmEditor.documents.handlingOff", "Off")}</option>
      </select>
      {hint(help)}
      {fieldError(path)}
    </div>
  );

  const suggestions = myTeams.filter((team) => !teams.includes(team.id));

  return (
    <div className="space-y-3 rounded-md border border-border bg-card/30 p-3">
      <button
        type="button"
        onClick={() => setOpen(!shown)}
        aria-expanded={shown}
        aria-controls={`${uid}-library`}
        className="inline-flex items-center gap-1 text-xs font-semibold text-foreground"
        data-testid="documents-library-toggle"
      >
        <ChevronRight className={cn("h-3 w-3 transition-transform rtl:-scale-x-100", shown && "rotate-90")} aria-hidden="true" />
        {t("llmEditor.documents.libraryGroup", "Document library")}
      </button>
      {shown && (
        <div id={`${uid}-library`} className="space-y-3" data-testid="documents-library">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 *:min-w-0">
            {booleanField(
              "library.enabled",
              t("llmEditor.documents.libraryEnabled", "Work with the user's library"),
              enabled,
              t("llmEditor.documents.handlingDefault", "Deployment default (Off unless set)"),
              "documents-library-enabled",
              t(
                "llmEditor.documents.libraryEnabledHint",
                "The agent can list, open and remove the documents its signed-in user saved, in every conversation.",
              ),
            )}
            <div className="space-y-0.5">
              <label htmlFor={`${uid}-promote`} className="mb-0.5 block text-xs font-medium text-foreground">
                {t("llmEditor.documents.libraryPromote", "Saving files")}
              </label>
              <select
                id={`${uid}-promote`}
                value={typeof promote === "string" ? promote : ""}
                onChange={(e) => set("library.promote", e.target.value || undefined)}
                disabled={readOnly}
                aria-invalid={errorFor("library.promote") ? true : undefined}
                className={selectCls}
                data-testid="documents-library-promote"
              >
                <option value="">{t("llmEditor.documents.libraryPromoteDefault", "Deployment default (the agent may save unless set)")}</option>
                <option value="TOOL">{t("llmEditor.documents.libraryPromoteTool", "The agent may save files itself")}</option>
                <option value="NEVER">{t("llmEditor.documents.libraryPromoteNever", "Only the user saves files")}</option>
                {typeof promote === "string" && !["", "TOOL", "NEVER"].includes(promote) && (
                  <option value={promote}>
                    {t("llmEditor.documents.storedValue", "{{value}} (stored; not offered in this version)", { value: promote })}
                  </option>
                )}
              </select>
              {hint(t("llmEditor.documents.libraryPromoteHint", "When the agent saves a file, it tells the user."))}
              {fieldError("library.promote")}
            </div>
          </div>

          <fieldset className="space-y-1" disabled={readOnly}>
            <legend className="text-xs font-medium text-foreground">
              {t("llmEditor.documents.libraryScopes", "Who can see what the agent saves")}
            </legend>
            {scopeChoices.map((scope) => (
              <label key={scope} className="flex items-center gap-2 text-xs text-foreground">
                <input
                  type="checkbox"
                  className="accent-primary"
                  checked={scopes.includes(scope)}
                  onChange={(e) => toggleScope(scope, e.target.checked)}
                  data-testid={`documents-library-scope-${scope}`}
                />
                {scopeLabel(scope)}
              </label>
            ))}
            {hint(
              t(
                "llmEditor.documents.libraryScopesHint",
                "With nothing checked the deployment default applies (this agent only, unless set).",
              ),
            )}
            {fieldError("library.scopes")}
          </fieldset>

          <div className="space-y-1" data-testid="documents-library-teams">
            <label htmlFor={`${uid}-teams-mode`} className="mb-0.5 block text-xs font-medium text-foreground">
              {t("llmEditor.documents.libraryTeams", "Teams whose shared documents it may use")}
            </label>
            <select
              id={`${uid}-teams-mode`}
              value={teamsListed ? "listed" : ""}
              onChange={(e) => set("library.teams", e.target.value === "listed" ? teams : undefined)}
              disabled={readOnly}
              className={selectCls}
              data-testid="documents-library-teams-mode"
            >
              <option value="">{t("llmEditor.documents.libraryTeamsDefault", "Deployment default (no team unless set)")}</option>
              <option value="listed">{t("llmEditor.documents.libraryTeamsListed", "Only the teams listed below (none if the list is empty)")}</option>
            </select>
            <ChipInput
              values={teams}
              onChange={(values) => set("library.teams", values)}
              pending={pendingTeam}
              onPendingChange={setPendingTeam}
              inputLabel={t("llmEditor.documents.libraryTeams", "Teams whose shared documents it may use")}
              placeholder="team:engineering"
              readOnly={readOnly}
              testId="documents-library-team"
              ltr
            />
            {!readOnly && suggestions.length > 0 && (
              <div className="flex flex-wrap gap-1">
                {suggestions.map((team) => (
                  <button
                    key={team.id}
                    type="button"
                    onClick={() => set("library.teams", [...teams, team.id])}
                    className="inline-flex items-center gap-1 rounded border border-dashed border-border px-1.5 py-0.5 text-[10px] text-muted-foreground hover:text-foreground"
                    data-testid={`documents-library-suggest-${team.id}`}
                  >
                    <Plus className="h-3 w-3" aria-hidden="true" />
                    {team.label}
                  </button>
                ))}
              </div>
            )}
            {hint(
              t(
                "llmEditor.documents.libraryTeamsHint",
                "Only for users who are in the team. To let the agent add documents, also check the team option above.",
              ),
            )}
            {scopes.includes("team") && teams.length === 0 && (
              <p className="text-[10px] text-warning" role="note" data-testid="documents-library-no-team">
                {t("llmEditor.documents.libraryNoTeam", "Name at least one team, or the agent cannot add to any shared documents.")}
              </p>
            )}
            {fieldError("library.teams")}
          </div>

          {booleanField(
            "library.memoryCard",
            t("llmEditor.documents.libraryMemoryCard", "Remind the agent of saved documents"),
            memoryCard,
            t("llmEditor.documents.libraryMemoryCardDefault", "Deployment default (On unless set)"),
            "documents-library-memory-card",
            t(
              "llmEditor.documents.libraryMemoryCardHint",
              "Names and titles of saved documents are loaded into the property document_library when a conversation starts. The prompt has to use it.",
            ),
          )}
          {numberField("library.maxCardsRecalled")}
          <div className="space-y-0.5">
            {numberField("library.retentionDays")}
            {hint(
              t(
                "llmEditor.documents.libraryRetentionHint",
                "Counted from the last time it was opened. It can only shorten the deployment's own retention; 0 keeps documents until they are removed, where the deployment allows it.",
              ),
            )}
          </div>
        </div>
      )}
    </div>
  );
}
