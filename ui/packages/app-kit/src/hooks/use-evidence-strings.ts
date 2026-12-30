import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { renderedLanguage } from "@eddi/ui";

type LazyStringLoaders = Record<string, () => Promise<{ default: Record<string, unknown> }>>;

/**
 * The strings of the evidence sheets (`evidence.*`, `groups.evidence.*` and the
 * board's `Workforce.board.evidence*`). Only a team that has sheets, or an author
 * editing a team, sees them, so they are not part of what the apps load at the start.
 */
const LOADERS: LazyStringLoaders = {
  de: () => import("../lib/evidence-strings/i18n/locales/de.json"),
  fr: () => import("../lib/evidence-strings/i18n/locales/fr.json"),
  es: () => import("../lib/evidence-strings/i18n/locales/es.json"),
  ar: () => import("../lib/evidence-strings/i18n/locales/ar.json"),
  zh: () => import("../lib/evidence-strings/i18n/locales/zh.json"),
  th: () => import("../lib/evidence-strings/i18n/locales/th.json"),
  ja: () => import("../lib/evidence-strings/i18n/locales/ja.json"),
  ko: () => import("../lib/evidence-strings/i18n/locales/ko.json"),
  pt: () => import("../lib/evidence-strings/i18n/locales/pt.json"),
  hi: () => import("../lib/evidence-strings/i18n/locales/hi.json"),
};

/** Whether the strings of the current language are there; until then a view shows nothing, not English. */
export function useEvidenceStrings(enabled = true): boolean {
  return useLazyStrings(LOADERS, "evidence.title", enabled);
}

/**
 * The same loading as `useApprovalStrings`, copied on purpose: a hook shared by
 * the two becomes a chunk of its own, which adds to what Workforce loads at the
 * start (ui/bundle-budget.json).
 *
 * Loads a bundle of strings on first use. English needs no file at run time: it
 * is the default next to every `t()`. `probeKey` is any key of the bundle.
 *
 * Returns whether the strings of the current language are there; until then a
 * view shows nothing, not English.
 */
function useLazyStrings(loaders: LazyStringLoaders, probeKey: string, enabled = true): boolean {
  const { i18n } = useTranslation();
  const language = renderedLanguage(i18n);
  const [failed, setFailed] = useState<string | null>(null);
  const [, setLoaded] = useState<string | null>(null);
  const ready = !(language in loaders) || i18n.exists(probeKey, { lng: language, fallbackLng: [] }) || failed === language;

  useEffect(() => {
    if (ready || !enabled) return;
    let current = true;
    loaders[language]!()
      .then((strings) => {
        // Another view may have added them already; adding them twice changes nothing.
        i18n.addResourceBundle(language, "translation", strings.default, true, false);
        if (current) setLoaded(language);
      })
      // English is better than an empty view.
      .catch(() => current && setFailed(language));
    return () => {
      current = false;
    };
  }, [i18n, language, ready, enabled, loaders]);

  return ready;
}
