import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { api } from "../../lib/api-client";
import { changeHeaders, newChange, type ChangeClient } from "../../lib/api/change-note";
import type { ChangeNoteDialog } from "./change-note-dialog";

/**
 * How long an answer also covers the writes that follow it. One action can write
 * several resources, one request after another (a wizard creates a config, then
 * the workflow, then the agent), and asking for each would be asking the same
 * question. Counted from the end of the last write that used it.
 */
const REUSE_MS = 3000;

function notMade(t: TFunction): Error {
  return new Error(t("changeNote.cancelled", "This change was not made: this deployment asks for a reason with every change."));
}

interface PendingAnswer {
  promise: Promise<Record<string, string>>;
  resolve: (headers: Record<string, string>) => void;
  reject: (reason: Error) => void;
}

/**
 * Asks for a reason when the server refuses a configuration write for lack of
 * one (`eddi.config-changes.note.mode=required`). The Manager's editors ask in
 * their save bar; this covers every other write: create, delete, duplicate, the
 * wizards, and everything Workforce writes.
 *
 * Mounted once per app, outside its layouts, so a route without the usual chrome
 * has it too. Only the provider is part of first load: the dialog is fetched at
 * the first refusal, and most deployments never have one.
 */
export function ChangeNotePrompt({ client }: { client: ChangeClient }) {
  const { t } = useTranslation();
  const [refusal, setRefusal] = useState<string | null>(null);
  const pending = useRef<PendingAnswer | null>(null);
  /** What was typed last, to correct rather than type again after a refusal. */
  const typed = useRef("");
  const last = useRef<{ headers: Record<string, string>; until: number } | null>(null);
  const [Dialog, setDialog] = useState<typeof ChangeNoteDialog | null>(null);
  /** For the provider, which is registered once and must still speak the current language. */
  const translate = useRef(t);
  translate.current = t;

  useEffect(() => {
    api.setChangeNoteProvider({
      ask(reason, again) {
        if (pending.current) return pending.current.promise;
        // An answer the server has just refused is never given twice.
        if (again) {
          last.current = null;
        } else {
          if (last.current && Date.now() < last.current.until) return Promise.resolve(last.current.headers);
          typed.current = "";
        }
        let resolve!: PendingAnswer["resolve"];
        let reject!: PendingAnswer["reject"];
        const promise = new Promise<Record<string, string>>((res, rej) => {
          resolve = res;
          reject = rej;
        });
        pending.current = { promise, resolve, reject };
        setRefusal(reason);
        import("./change-note-dialog").then(
          (module) => setDialog(() => module.ChangeNoteDialog),
          // No dialog, no reason: the write fails like a cancelled one, so whoever
          // sent it reports that and keeps what the user had entered.
          () => {
            if (pending.current?.promise !== promise) return;
            pending.current = null;
            setRefusal(null);
            reject(notMade(translate.current));
          },
        );
        return promise;
      },
      accepted() {
        if (last.current) last.current.until = Date.now() + REUSE_MS;
      },
    });
    return () => api.setChangeNoteProvider(null);
  }, []);

  const cancel = useCallback(() => {
    pending.current?.reject(notMade(t));
    pending.current = null;
    setRefusal(null);
  }, [t]);

  const confirm = useCallback(
    (note: string) => {
      typed.current = note;
      const headers = changeHeaders(newChange(note), client)!;
      last.current = { headers, until: Date.now() + REUSE_MS };
      pending.current?.resolve(headers);
      pending.current = null;
      setRefusal(null);
    },
    [client],
  );

  return Dialog && <Dialog refusal={refusal} typed={typed} onCancel={cancel} onConfirm={confirm} />;
}
