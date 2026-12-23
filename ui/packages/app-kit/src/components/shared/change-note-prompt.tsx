import { useCallback, useEffect, useRef, useState, type RefObject } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { useTranslation } from "react-i18next";
import { Button } from "@eddi/ui";
import { api, isMissingChangeNote } from "../../lib/api-client";
import { changeHeaders, newChange, type ChangeClient } from "../../lib/api/change-note";
import { changeNoteProblemText, noteLength } from "../../lib/change-note-state";
import { ChangeNoteField } from "./change-note-field";

/**
 * How long an answer also covers the writes that follow it. One action can write
 * several resources, one request after another (a wizard creates a config, then
 * the workflow, then the agent), and asking for each would be asking the same
 * question. Counted from the end of the last write that used it.
 */
const REUSE_MS = 3000;

/** The server's default, for a refusal that names no limit. */
const DEFAULT_MAX_LENGTH = 280;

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
 * has it too. A Radix dialog because it can open over another one that is still
 * waiting for its request: only a nested Radix layer gets focus and clicks there.
 */
export function ChangeNotePrompt({ client }: { client: ChangeClient }) {
  const { t } = useTranslation();
  const [refusal, setRefusal] = useState<string | null>(null);
  const pending = useRef<PendingAnswer | null>(null);
  /** What was typed last, to correct rather than type again after a refusal. */
  const typed = useRef("");
  const last = useRef<{ headers: Record<string, string>; until: number } | null>(null);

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
        return promise;
      },
      accepted() {
        if (last.current) last.current.until = Date.now() + REUSE_MS;
      },
    });
    return () => api.setChangeNoteProvider(null);
  }, []);

  const cancel = useCallback(() => {
    pending.current?.reject(
      new Error(t("changeNote.cancelled", "This change was not made: this deployment asks for a reason with every change.")),
    );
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

  return (
    <DialogPrimitive.Root open={refusal !== null} onOpenChange={(open) => !open && cancel()}>
      <DialogPrimitive.Portal>
        <DialogPrimitive.Overlay className="fixed inset-0 z-[110] bg-black/50" />
        <DialogPrimitive.Content
          className="fixed inset-x-0 top-[50%] z-[110] mx-auto max-h-[calc(100dvh-2rem)] w-[calc(100%-2rem)] max-w-md translate-y-[-50%] overflow-y-auto rounded-xl border border-border bg-card p-5 shadow-lg"
          // A click that missed the panel must not throw away what was typed, nor the change.
          onInteractOutside={(e) => e.preventDefault()}
          data-testid="change-note-prompt"
        >
          <DialogPrimitive.Title className="text-lg font-semibold text-foreground">
            {t("changeNote.promptTitle", "Why are you making this change?")}
          </DialogPrimitive.Title>
          <DialogPrimitive.Description className="mt-1 text-sm text-muted-foreground">
            {t("changeNote.promptText", "This deployment records a reason with every configuration change.")}
          </DialogPrimitive.Description>
          {refusal !== null && <PromptBody refusal={refusal} typed={typed} onCancel={cancel} onConfirm={confirm} />}
        </DialogPrimitive.Content>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}

function PromptBody({
  refusal,
  typed,
  onCancel,
  onConfirm,
}: {
  refusal: string;
  typed: RefObject<string>;
  onCancel: () => void;
  onConfirm: (note: string) => void;
}) {
  const { t } = useTranslation();
  const [value, setValue] = useState(() => typed.current);
  const [refused, setRefused] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);
  const maxLength = Number(/(?:at most|longer than) (\d+) characters/.exec(refusal)?.[1]) || DEFAULT_MAX_LENGTH;
  const length = noteLength(value);
  const problem = length === 0 ? "missing" : length > maxLength ? "tooLong" : null;

  function submit() {
    if (problem) {
      setRefused(true);
      inputRef.current?.focus();
      return;
    }
    onConfirm(value);
  }

  return (
    <div className="mt-4 space-y-4">
      {!isMissingChangeNote(refusal) && (
        <p className="text-sm text-destructive" role="alert" data-testid="change-note-refused">
          {refusal.includes("credentials")
            ? t("changeNote.refusedCredential", "That reason looks like it contains a password or key. Describe the change without it.")
            : refusal.includes("longer than")
              ? changeNoteProblemText(t, { problem: "tooLong", maxLength })
              : refusal}
        </p>
      )}
      <ChangeNoteField
        note={{
          mode: "required",
          maxLength,
          value,
          setValue,
          problem,
          showProblem: problem === "tooLong" || (problem === "missing" && refused),
          inputRef,
        }}
        onEnter={submit}
      />
      <div className="flex justify-end gap-2">
        <Button variant="outline" onClick={onCancel}>
          {t("common.cancel", "Cancel")}
        </Button>
        <Button onClick={submit} data-testid="change-note-confirm">
          {t("changeNote.promptConfirm", "Continue")}
        </Button>
      </div>
    </div>
  );
}
