import { useId } from "react";
import { useTranslation } from "react-i18next";
import { EditorSection } from "../editors/editor-section";
import { NumberInput } from "../editors/number-input";
import type { GroupHitlReviewConfig } from "../../lib/api/hitl";
import { DEFAULT_MAX_EDIT_CHARS, isValidApprovalCategory, MAX_EDIT_CHARS_CEILING } from "../../lib/hitl-group-review";

const INPUT =
  "h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";
const HINT = "mt-0.5 text-[10px] text-muted-foreground";
const ERROR = "mt-0.5 text-[10px] text-destructive";

/** What an approver may change, and what each phase's approvals are recorded as (`hitlConfig.review`). */
export function GroupHitlReviewFields({
  value,
  phases,
  onChange,
}: {
  value: GroupHitlReviewConfig | null | undefined;
  /** The phases that ask for approval, in order. */
  phases: string[];
  onChange: (review: GroupHitlReviewConfig) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const review = value ?? {};
  const categories = review.phaseCategories ?? {};
  const maxInvalid =
    review.maxEditChars != null && (review.maxEditChars < 1 || review.maxEditChars > MAX_EDIT_CHARS_CEILING);
  // A stored category stays visible when its phase is no longer gated, or an
  // invalid one could block Save from a field nobody can see.
  const shown = [...new Set([...phases, ...Object.keys(categories)])];

  return (
    <EditorSection
      label={t("groups.hitlReview", "Editing and reporting")}
      defaultOpen={Boolean(review.allowResultEdits || review.maxEditChars != null || Object.keys(categories).length)}
      toggleTestId="group-hitl-review-toggle"
    >
      <div>
        <label className="flex items-center gap-2 text-xs text-foreground">
          <input
            type="checkbox"
            checked={review.allowResultEdits === true}
            onChange={(e) => onChange({ ...review, allowResultEdits: e.target.checked || undefined })}
            className="h-3 w-3 rounded border-input accent-primary"
            aria-describedby={`${uid}-edits-hint`}
            data-testid="group-hitl-allow-edits"
          />
          {t("groups.hitlAllowResultEdits", "Approvers may edit the result")}
        </label>
        <p id={`${uid}-edits-hint`} className={HINT}>
          {t(
            "groups.hitlAllowResultEditsHelp",
            "While approving, a person can rewrite a task's result or the text of a synthesis phase. Off by default: they can only approve or reject.",
          )}
        </p>
      </div>
      {(review.allowResultEdits || review.maxEditChars != null) && (
        <div>
          <label htmlFor={`${uid}-max`} className="mb-1 block text-[10px] text-muted-foreground">
            {t("groups.hitlMaxEditChars", "Longest edited text (characters)")}
          </label>
          <NumberInput
            id={`${uid}-max`}
            integer
            min={1}
            max={MAX_EDIT_CHARS_CEILING}
            value={review.maxEditChars ?? undefined}
            onChange={(maxEditChars) => onChange({ ...review, maxEditChars })}
            placeholder={String(DEFAULT_MAX_EDIT_CHARS)}
            className={INPUT}
            aria-invalid={maxInvalid || undefined}
            aria-describedby={`${uid}-max-hint`}
            data-testid="group-hitl-max-edit-chars"
          />
          <p id={`${uid}-max-hint`} className={maxInvalid ? ERROR : HINT}>
            {t("groups.hitlMaxEditCharsHelp", "From 1 to {{max}}. Empty means {{value}}.", {
              max: MAX_EDIT_CHARS_CEILING,
              value: DEFAULT_MAX_EDIT_CHARS,
            })}
          </p>
        </div>
      )}
      {shown.length > 0 && (
        <fieldset className="space-y-1.5">
          <legend className="text-[10px] text-muted-foreground">
            {t("groups.hitlPhaseCategories", "Approval category per phase")}
          </legend>
          <p className="text-[10px] text-muted-foreground">
            {t(
              "groups.hitlPhaseCategoriesHelp",
              "The name decisions are recorded under in the audit trail, so that several groups can share one. Empty records them under this group and phase.",
            )}
          </p>
          {shown.map((phase, index) => {
            // Own entries only: a phase may be named like an Object member ("constructor").
            const category = (Object.prototype.hasOwnProperty.call(categories, phase) ? categories[phase] : "") ?? "";
            const invalid = category !== "" && !isValidApprovalCategory(category);
            return (
              <div key={phase}>
                {/* Stacked: the panel this sits in is too narrow for both on one line. */}
                <div className="space-y-0.5">
                  <label htmlFor={`${uid}-cat-${index}`} className="block break-words text-xs text-foreground">
                    {phase}
                  </label>
                  <input
                    id={`${uid}-cat-${index}`}
                    type="text"
                    value={category}
                    onChange={(e) =>
                      onChange({ ...review, phaseCategories: { ...categories, [phase]: e.target.value } })
                    }
                    placeholder="directory.submission"
                    className={`${INPUT} font-mono`}
                    aria-invalid={invalid || undefined}
                    aria-describedby={invalid ? `${uid}-cat-${index}-error` : undefined}
                    data-testid={`group-hitl-category-${phase}`}
                  />
                </div>
                {invalid && (
                  <p id={`${uid}-cat-${index}-error`} className={ERROR}>
                    {t(
                      "groups.hitlPhaseCategoryInvalid",
                      "Use lower-case letters, digits and . _ : / -, starting with a letter or digit, at most 128 characters.",
                    )}
                  </p>
                )}
              </div>
            );
          })}
        </fieldset>
      )}
    </EditorSection>
  );
}
