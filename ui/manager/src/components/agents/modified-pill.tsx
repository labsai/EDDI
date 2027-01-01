import { useTranslation } from "react-i18next";

/** The "Modified" marker the config sections show — see `EditorSection`. */
export function ModifiedPill() {
  const { t } = useTranslation();
  return (
    <span
      className="inline-flex items-center gap-1 rounded-full bg-warn-100 px-2 py-0.5 text-[10px] font-medium text-warn-800 dark:bg-warn-900/30 dark:text-warn-400"
      data-testid="section-modified"
    >
      <span className="h-1.5 w-1.5 rounded-full bg-warn-500" aria-hidden="true" />
      {t("editor.modified", "Modified")}
    </span>
  );
}
