/**
 * "Add PDF by link": a button for a composer's row and the small form it opens
 * above it. The server fetches the file; the browser never opens the link.
 *
 * Renders nothing where the server does not offer it. The form is positioned
 * against the composer row, which must be `relative`.
 */
import { useEffect, useId, useRef, useState, type KeyboardEvent } from "react";
import { Link2 } from "lucide-react";
import { Button } from "@eddi/ui";
import { currentAttachmentLimits, isAttachableUrl, largeTypeNames } from "@eddi/core";
import { useConversationTranslate } from "@eddi/conversation/i18next";
import type { AttachmentStaging } from "../../hooks/use-attachment-staging";
import { isImeComposing } from "../../lib/ime";
import { cn } from "../../lib/utils";

/**
 * Classes for a composer row that has the link button: where the row is narrow
 * (a phone, a drawer) its message field takes a line of its own above the
 * buttons, instead of being squeezed between them. The row's parent must be an
 * `@container`. Without the button the row stays as it is.
 */
export function composerRowClasses({ canAddByLink }: Pick<AttachmentStaging, "canAddByLink">) {
  return canAddByLink
    ? { row: "@max-md:flex-wrap", field: "@max-md:order-first @max-md:basis-full", send: "@max-md:ms-auto" }
    : { row: "", field: "", send: "" };
}

export function AttachByLink({
  staging,
  disabled = false,
  className,
}: {
  staging: Pick<AttachmentStaging, "canAddByLink" | "stageUrl">;
  disabled?: boolean;
  /** Classes of the button, to match its neighbours in the row. */
  className?: string;
}) {
  const say = useConversationTranslate();
  const [open, setOpen] = useState(false);
  const [url, setUrl] = useState("");
  const [invalid, setInvalid] = useState(false);
  const buttonRef = useRef<HTMLButtonElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const id = useId();

  useEffect(() => {
    if (open) inputRef.current?.focus();
  }, [open]);
  useEffect(() => {
    if (disabled) setOpen(false);
  }, [disabled]);

  if (!staging.canAddByLink) return null;

  const close = () => {
    setOpen(false);
    setUrl("");
    setInvalid(false);
    buttonRef.current?.focus();
  };
  const add = () => {
    if (!isAttachableUrl(url)) {
      setInvalid(true);
      inputRef.current?.focus();
      return;
    }
    void staging.stageUrl(url);
    close();
  };
  const onKeyDown = (e: KeyboardEvent) => {
    if (e.key === "Escape") {
      // Only this form closes, not the drawer or dialog around the composer.
      e.stopPropagation();
      close();
    }
  };
  const label = say("conversation.attach.byLink", { types: largeTypeNames(currentAttachmentLimits()) || "PDF" });

  return (
    <>
      <button
        ref={buttonRef}
        type="button"
        onClick={() => (open ? close() : setOpen(true))}
        disabled={disabled}
        aria-expanded={open}
        aria-controls={open ? id : undefined}
        aria-label={label}
        title={label}
        data-testid="attach-link-btn"
        className={cn(
          "flex h-10 w-10 shrink-0 items-center justify-center rounded-xl text-muted-foreground transition-colors",
          "hover:bg-muted hover:text-foreground disabled:cursor-not-allowed disabled:opacity-40",
          className,
        )}
      >
        <Link2 className="h-4 w-4" aria-hidden="true" />
      </button>
      {open && (
        <div
          id={id}
          role="group"
          aria-label={label}
          onKeyDown={onKeyDown}
          data-testid="attach-link-form"
          className="absolute inset-x-0 bottom-full z-20 mb-2 max-w-lg rounded-xl border border-border bg-card p-3 text-start shadow-lg"
        >
          <label htmlFor={`${id}-url`} className="mb-1 block text-xs font-medium text-foreground">
            {say("conversation.attach.linkField")}
          </label>
          <div className="flex flex-wrap items-center gap-2">
            <input
              ref={inputRef}
              id={`${id}-url`}
              type="url"
              inputMode="url"
              autoComplete="off"
              dir="ltr"
              placeholder="https://"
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
              className="h-9 min-w-0 flex-1 basis-28 rounded-md border border-input bg-background px-3 text-sm focus:outline-none focus:ring-2 focus:ring-ring"
            />
            <Button type="button" size="sm" onClick={add} disabled={!url.trim()} data-testid="attach-link-add">
              {say("conversation.attach.linkAdd")}
            </Button>
            <Button type="button" size="sm" variant="ghost" onClick={close}>
              {say("conversation.attach.linkCancel")}
            </Button>
          </div>
          <p
            id={`${id}-note`}
            role={invalid ? "alert" : undefined}
            className={cn("mt-1.5 text-xs", invalid ? "text-destructive dark:text-red-400" : "text-muted-foreground")}
          >
            {say(invalid ? "conversation.attach.linkInvalid" : "conversation.attach.linkHint")}
          </p>
        </div>
      )}
    </>
  );
}
