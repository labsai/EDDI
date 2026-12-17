/**
 * Let the field that has focus commit what is typed in it, before a keyboard
 * save reads the document.
 *
 * Several editor fields hold a local draft and hand it to the document only on
 * blur (the tool-approvals patterns, caps and timeout, among others). A
 * Ctrl/Cmd+S pressed with the caret still in such a field does not blur it, so
 * without this the save would go out without the text just typed there.
 *
 * Blurring and refocusing the field runs its blur handler (a focusout is
 * dispatched synchronously) and leaves the caret where it was. The caller then
 * saves on the next task, once React has applied what the blur committed.
 *
 * @param container Only a field inside it is committed: a shortcut meant for
 *   this editor must not touch focus elsewhere.
 */
export function commitFocusedField(container?: Element | null): void {
  const el = document.activeElement;
  if (!(el instanceof HTMLElement) || el === document.body) return;
  if (container && !container.contains(el)) return;
  el.blur();
  el.focus({ preventScroll: true });
}

/** Run `save` after the current task, so state committed by a blur is in place. */
export function afterCommit(save: () => void): void {
  setTimeout(save, 0);
}
