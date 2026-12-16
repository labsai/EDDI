## 🐛 fix(ui): conversation, Workforce and shared-package fixes, and follow-ups to #1465 and #1470 (2026-12-12)

**Repo:** EDDI (`fix/ui-workforce-chat-packages`)

Corrections to conversations, Workforce and the shared packages, and what was still
open in the merged pull requests #1465 and #1470. Each fix comes with a test,
against fixtures that answer the way the backend does where the shared mock API is
more lenient. Several of those tests live under `ui/manager/src/**/__tests__/`
because they test `@eddi/app-kit` code the Manager renders.

### Deliberate behaviour changes

- **Stop keeps checking for about five minutes**, in the Manager, Workforce and the
  Chat widget alike: after Stop, the conversation controller re-reads the
  conversation for about five minutes (`STOP_VERIFY_DELAYS_MS`, was 6.5 s) before it
  settles what became of the stopped turn. See "The mark holds until the cancel
  settles" below.
- **Typing in a dialog turns off close-on-outside-click**
  ([`accessible-dialog.tsx`](../../ui/packages/app-kit/src/components/ui/accessible-dialog.tsx)):
  once its panel has been edited, a click beside an `AccessibleDialog` no longer
  closes it; Escape, Close and Cancel still do.

### What changed and why

**Conversations (`@eddi/conversation`, `@eddi/core`, the Manager and Workforce chat, the Chat UI)**

- **A stopped turn the server discarded is no step.** The backend stores nothing of
  a cancelled turn and settles the conversation over the step before it. The
  question and the partial reply stayed on screen as if stored, so Try again,
  Regenerate, Edit and Undo all addressed the turn *before* it, and live reply
  ratings were numbered one step too high. `AgentConversation` now marks such a
  turn's messages `discarded` at Stop, `retry()` sends it again as a new turn,
  undo takes it off the screen, ChatPanel's Edit puts its text back in the
  composer without an `/undo`, and `stepIndexes()` gives it no step. A notice
  says it was not saved once the cancel has settled
  ([`agent-conversation.ts`](../../ui/packages/conversation/src/controller/agent-conversation.ts),
  [`rating-steps.ts`](../../ui/packages/core/src/rating-steps.ts),
  [`chat-panel.tsx`](../../ui/packages/app-kit/src/components/chat/chat-panel.tsx)).
- **The mark holds until the cancel settles.** `/cancel` only raises a flag the
  pipeline checks between tasks; a model call already streaming runs to its end,
  so a long reply settles EXECUTION_INTERRUPTED well after Stop. The controller
  re-reads for about five minutes (`STOP_VERIFY_DELAYS_MS`, was 6.5 s) and takes
  the mark back only when a read shows the turn was stored after all, or, at the
  end, that it is still running. The follow ends early on a new send, or once the
  stopped turn's question has left the screen (an undo, a transcript rebuilt by a
  history move), so a later step is not taken for it. A send refused after a
  stopped turn no longer drops the controller's record of it, and ChatPanel offers
  neither Edit nor Regenerate on a turn flagged discarded that the controller holds
  no record of. Regenerate of a stopped turn starts the resend without holding the
  panel, so it can be stopped like any turn.
- **A turn the server cancelled before any reply arrived** reads as discarded. Since
  `main` follows every unknown outcome (a 408, a connection dropped right after the
  send), the follow can prove such a turn discarded; it now ends with the not-saved
  notice instead of "the agent may still be working".
- **A pause approved elsewhere shows its reply.** The chat and the Workforce member
  thread now re-read the conversation when the pause notice reports it resolved,
  and follow the resumed turn with the input held while it still runs
  (`followResolvedPause`, `clearChatPause`). `clearChatPause` acts once per pause:
  the pause notice and the decision made from the same page both report it, and
  the second report no longer starts a second follow of the same turn. In a
  Workforce member thread, a resumed turn that pauses again raises the pause notice
  at once, as a turn that pauses in the thread does, instead of only when the next
  send is refused.
- **Reopening a chat whose reply still streams in the background follows it.** A say
  turn never persists IN_PROGRESS, so the reopened read looked settled; the
  controller now reports conversations with a draining detached stream
  (`isDraining`), and the chat follows them, with the composer held, until a newer
  step is stored. The question itself appears only with that step.
- **Team boards:** a start or continuation refused by a first `group_error` frame is
  no longer taken for accepted; a board adopts only the caller's own running
  discussion after a reload (`mine=true`); the persisted task board files a task by
  its status, not by the presence of a reviewer's note.

**Shared editors and dialogs (`@eddi/app-kit`)**

- **The HTTP-call editor:** comma-separated status code fields can be typed, and
  HTTP, MCP and LLM property instructions offer the vaulted `secret` scope again.
- **Prompt viewer:** "Rerun the last turn" is offered on the last step only, runs
  the chat's own rerun, and reports a refusal. When the last turn was stopped and
  the rerun sends it again as a new turn, the viewer no longer reports a
  re-executed step or re-reads the audit trail.
- **The secret picker** shows a vault chip for a finished `${vault:…}` only and
  braces an unbraced reference on blur.

**Workforce**

- The agent editor reads the agent at its version, resolves the prompt only once
  that version is known, finds the LLM step under every spelling of its type, and
  disables the System Prompt field for an agent without one; it reports unsaved
  changes only once its fields hold the agent it loaded, so Close pressed as the
  agent arrives no longer asks to discard edits nobody made; team-wizard ids no
  longer need a secure context; a member thread shows a templated output-set answer
  once; the author dashboard lists every task force.

**Follow-ups to merged pull requests**

- **#1465, turn failures.** A "busy" answer to a resent message is read as "the first
  attempt may still be running" only when an earlier attempt of that submission
  ended as an unknown outcome (`mayRun` on the submission). A submission that was
  only refused before (paused, 429, 503) and is resent into a busy conversation is
  an ordinary refusal: withdrawn, draft handed back. In Workforce an
  `awaiting_approval` stream error after part of the reply keeps the question and
  the partial reply. `BearerEventSource` also counts a connection healthy after two
  byte arrivals at least 10 s apart (`BEARER_HEALTHY_BYTE_GAP_MS`), so an idle
  stream cut between the 15 s heartbeat and 30 s keeps its retry budget; one
  arrival is still no proof.
- **#1470, dialogs.** An `AccessibleDialog` whose form was edited stays open on a
  click beside its panel; Escape, Close and Cancel still close it.

### Design decisions

- A discarded turn stays on screen, marked, rather than being removed: what the
  user typed and what had arrived are still worth seeing, and the Workforce guide
  describes the bubble staying. What changed is which step the follow-up actions
  address.
- The Workforce dashboard's task-force list stops paging when a page is empty *or*
  brings nothing new, so a server that ignores the page index cannot loop it.
- A dialog notices an edit itself, from the input and change events of its panel,
  rather than each of about thirty callers reporting a dirty state. Typing a search
  and clicking beside the dialog therefore keeps it open too; it errs towards
  keeping input.

### Review follow-ups

- Secret picker: only a paste is trimmed; a space typed inside a vault key name stays.
- Author dashboard paging decides from the raw descriptor page (all versions), not from group ids already seen, so later groups still load.
- Dropping, withdrawing or resending a stopped turn removes only that turn's bubbles, not an earlier stopped turn's.
- A continuation whose worker fails after the server took it sends `group_error` with `admitted: true`; the client counts it as accepted and no longer offers the question for resending.
- Agent editor: the per-agent reset runs before the prompt sync, so a reopened cached agent keeps its stored prompt.

### Known limitations

- `BearerEventSource` refills its retry budget for any connection that proves
  itself by heartbeats or uptime, so a server that keeps closing the stream after
  two heartbeats is reconnected to without end. From the client this looks the
  same as a quiet stream behind a proxy that cuts connections early, which must
  keep reconnecting; a bound needs a signal from the server that tells the two
  apart.
- The author dashboard reads one group configuration per task force on every load;
  enriching only the cards on screen is left for later.

- **Secret picker paste detection.** `SecretKeyPicker` trims a pasted reference from the input's paste event instead of comparing value lengths, so a replacement paste one character longer no longer reaches the parent with a trailing newline; typing is unchanged (spaces inside key names survive). Regression test in `secret-key-picker.test.tsx`.

- **Review follow-ups (conversation controller, agent editor).** A stopped turn is confirmed as discarded only when the step before it is known, so an unverifiable stop no longer offers a discard-only retry that could resend a stored turn. Dropping a stopped turn that superseded an earlier stopped turn restores the earlier one, so undo no longer reaches the server for it. The Workforce agent editor refreshes an untouched prompt when a newer agent version lands, instead of writing the stale prompt back on save.

- **Edit notice names the edited turn's tools.** When the last turn was stopped and discarded, the note beside Edit reads the step that turn would have been (the one after the last stored step), the same step Edit itself uses, instead of the previous turn's tools.
