import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { Button } from "@eddi/ui";
import { api } from "@eddi/app-kit/lib/api-client";
import { changeHeaders } from "@eddi/app-kit/lib/api/change-note";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { useChangeNote, type ChangeNoteState } from "@/hooks/use-change-note";
import { ChangeNoteField } from "./change-note-field";

/**
 * How long an answer also covers the writes that follow it. One action can write
 * several resources, one request after another (a wizard creates a config, then
 * the workflow, then the agent), and asking for each would be asking the same
 * question. Counted from the last write that used it.
 */
const REUSE_MS = 3000;

interface PendingAnswer {
  promise: Promise<Record<string, string>>;
  resolve: (headers: Record<string, string>) => void;
  reject: (reason: Error) => void;
}

/**
 * Asks for a reason when the server refuses a configuration write for lack of
 * one (`eddi.config-changes.note.mode=required`). The editors ask in their save
 * bar; this covers every other write: create, delete, duplicate, the wizards.
 */
export function ChangeNotePrompt() {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const pending = useRef<PendingAnswer | null>(null);
  const last = useRef<{ headers: Record<string, string>; until: number } | null>(null);
  const cancelledText = t("changeNote.cancelled", "Nothing was changed: this deployment asks for a reason with every change.");

  useEffect(() => {
    api.setChangeNoteProvider(() => {
      if (pending.current) return pending.current.promise;
      if (last.current && Date.now() < last.current.until) {
        last.current.until = Date.now() + REUSE_MS;
        return Promise.resolve(last.current.headers);
      }
      let resolve!: PendingAnswer["resolve"];
      let reject!: PendingAnswer["reject"];
      const promise = new Promise<Record<string, string>>((res, rej) => {
        resolve = res;
        reject = rej;
      });
      pending.current = { promise, resolve, reject };
      setOpen(true);
      return promise;
    });
    return () => api.setChangeNoteProvider(null);
  }, []);

  const cancel = useCallback(() => {
    pending.current?.reject(new Error(cancelledText));
    pending.current = null;
    setOpen(false);
  }, [cancelledText]);

  const confirm = useCallback((headers: Record<string, string>) => {
    last.current = { headers, until: Date.now() + REUSE_MS };
    pending.current?.resolve(headers);
    pending.current = null;
    setOpen(false);
  }, []);

  return (
    <AccessibleDialog
      open={open}
      onClose={cancel}
      title={t("changeNote.promptTitle", "Why are you making this change?")}
      testId="change-note-prompt"
    >
      {open && <PromptBody onCancel={cancel} onConfirm={confirm} />}
    </AccessibleDialog>
  );
}

function PromptBody({ onCancel, onConfirm }: { onCancel: () => void; onConfirm: (headers: Record<string, string>) => void }) {
  const { t } = useTranslation();
  const rules = useChangeNote();
  // The server has just said a reason is required, whatever the cached rules say.
  const length = [...rules.value.trim()].length;
  const [refused, setRefused] = useState(false);
  const maxLength = rules.maxLength || 280;
  const problem = length === 0 ? "missing" : length > maxLength ? "tooLong" : null;
  const note: ChangeNoteState = {
    ...rules,
    mode: "required",
    maxLength,
    problem,
    showProblem: problem === "tooLong" || (problem === "missing" && refused),
  };

  function submit() {
    if (problem) {
      setRefused(true);
      note.inputRef.current?.focus();
      return;
    }
    onConfirm(changeHeaders({ ...rules.change(), note: rules.value })!);
  }

  return (
    <div className="space-y-4 p-5">
      <p className="text-sm text-muted-foreground">
        {t("changeNote.promptText", "This deployment records a reason with every configuration change.")}
      </p>
      <ChangeNoteField note={note} autoFocus onEnter={submit} />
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
