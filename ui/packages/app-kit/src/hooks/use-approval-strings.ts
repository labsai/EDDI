import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { renderedLanguage } from "@eddi/ui";

type Loader = () => Promise<{ default: Record<string, unknown> }>;

/**
 * The strings of the approval of an agent for a personal knowledge base
 * (`kbApproval.*`). Few people ever open one of these views, so their strings are
 * not part of what both apps load at the start. English needs no file at run
 * time: it is the default next to every `t()`.
 */
const LOADERS: Record<string, Loader> = {
  de: () => import("../lib/approval-strings/i18n/locales/de.json"),
  fr: () => import("../lib/approval-strings/i18n/locales/fr.json"),
  es: () => import("../lib/approval-strings/i18n/locales/es.json"),
  ar: () => import("../lib/approval-strings/i18n/locales/ar.json"),
  zh: () => import("../lib/approval-strings/i18n/locales/zh.json"),
  th: () => import("../lib/approval-strings/i18n/locales/th.json"),
  ja: () => import("../lib/approval-strings/i18n/locales/ja.json"),
  ko: () => import("../lib/approval-strings/i18n/locales/ko.json"),
  pt: () => import("../lib/approval-strings/i18n/locales/pt.json"),
  hi: () => import("../lib/approval-strings/i18n/locales/hi.json"),
};

/** Whether the strings of the current language are there; until then a view shows nothing, not English. */
export function useApprovalStrings(): boolean {
  const { i18n } = useTranslation();
  const language = renderedLanguage(i18n);
  const [failed, setFailed] = useState<string | null>(null);
  const [, setLoaded] = useState<string | null>(null);
  const ready = !(language in LOADERS) || i18n.exists("kbApproval.title", { lng: language, fallbackLng: [] }) || failed === language;

  useEffect(() => {
    if (ready) return;
    let current = true;
    LOADERS[language]!()
      .then((strings) => {
        // Another view may have added them already; adding them twice changes nothing.
        i18n.addResourceBundle(language, "translation", strings.default, true, false);
        if (current) setLoaded(language);
      })
      // English is better than an empty question.
      .catch(() => current && setFailed(language));
    return () => {
      current = false;
    };
  }, [i18n, language, ready]);

  return ready;
}
