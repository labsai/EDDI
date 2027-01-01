/* ──────────────────────────────────────────────
   AttachLinkRow — add a file by link

   One labelled field above the composer. The server fetches the file; the
   browser never opens the link. Shown only where the server offers it.
   ────────────────────────────────────────────── */

import { useEffect, useId, useRef, useState } from "react";
import { isAttachableUrl } from "@eddi/core";
import { useConversationText } from "../react/hooks";
import { isImeComposing } from "./ime";

export function AttachLinkRow({ onAdd, onClose }: { onAdd: (url: string) => void; onClose: () => void }) {
  const t = useConversationText();
  const [url, setUrl] = useState("");
  const [invalid, setInvalid] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);
  const id = useId();
  useEffect(() => inputRef.current?.focus(), []);

  const add = () => {
    if (isAttachableUrl(url)) {
      onAdd(url.trim());
      return;
    }
    setInvalid(true);
    inputRef.current?.focus();
  };

  return (
    <div
      className="chat-link"
      data-testid="attach-link-form"
      onKeyDown={(e) => {
        if (e.key !== "Escape") return;
        e.stopPropagation();
        onClose();
      }}
    >
      <label htmlFor={id} className="chat-link__label">
        {t("conversation.attach.linkField")}
      </label>
      <div className="chat-link__row">
        <input
          ref={inputRef}
          id={id}
          type="url"
          dir="ltr"
          autoComplete="off"
          placeholder="https://"
          className="chat-link__input"
          value={url}
          onChange={(e) => {
            setUrl(e.target.value);
            setInvalid(false);
          }}
          onKeyDown={(e) => {
            if (e.key !== "Enter" || isImeComposing(e)) return;
            e.preventDefault();
            add();
          }}
          aria-invalid={invalid}
          aria-describedby={`${id}-note`}
          data-testid="attach-link-input"
        />
        <button
          type="button"
          className="chat-link__button chat-link__button--add"
          onClick={add}
          disabled={!url.trim()}
          data-testid="attach-link-add"
        >
          {t("conversation.attach.linkAdd")}
        </button>
        <button type="button" className="chat-link__button" onClick={onClose}>
          {t("conversation.attach.linkCancel")}
        </button>
      </div>
      <span
        id={`${id}-note`}
        role={invalid ? "alert" : undefined}
        className={invalid ? "chat-link__note chat-link__note--error" : "chat-link__note"}
      >
        {t(invalid ? "conversation.attach.linkInvalid" : "conversation.attach.linkHint")}
      </span>
    </div>
  );
}
