## 🛡️ fix(manager): Mail control and Settings keep, hold or announce unsaved edits while a saved version loads (2026-12-22)

**Repo:** EDDI (`fix/mail-control-unsaved-edits`) — follow-up to the Mail control tab (C7, #1711); covers #1759.

- **Sender lists typed right after switching a channel to email are kept.** The version still loading dropped them, and the
  next save could store an empty allowlist, which admits any sender.
- **Emptying the allowlist is always confirmed.** The question compared with a document that is absent while a saved
  version loads; it now compares with what was last stored.
- **The Mail control sections are held while a saved version loads.** They would write against the version before it and be
  refused as someone else's change. No section asks to "save first" when there is nothing to save, and Settings keeps
  its pointer to the tab instead of plain sender inputs.
- **Two silent decisions are now said.** A notice names the target and the approval field when a value set in Settings
  gave way to one stored meanwhile. An unapplied approval edit whose target was removed, renamed or given another agent
  stays visible, with its fields, until it is discarded or those fields are set again on the target that took its place. The notice on targets an edited routing still holds also covers those cases correctly.
- **A stored restriction is not loosened by an unsaved routing edit.** After another editor removed a target, the ones
  behind it were no longer recognised on a second load, so the draft's older approval policy came back on save. Targets
  are now matched by name, type and agent, not by position, and a card renamed to the name of a target that was already
  there does not take over that target's policy. When it is unclear whether a stored target is the card or another one
  given the same new name, the card keeps the policy on screen, and the notice names it. A target's own `allowedSenders` also follow the stored
  version unless they were edited in Settings, so a revoked sender does not return while the target
  is still found in the stored version, and the card shows the list that applies now.
- **A changed channel type can be saved while Mail control holds an unapplied edit.** The tab is hidden then, so the edit
  could be neither applied nor discarded, and another type carries none of its settings.
- **The exemption of a send-out answer is named where the rule is stated:** a target's `allowedSenders` do not apply to a
  recipient's answer. The policy summary says it with its send-out statements, and so do the hint on the target card (11
  languages) and the channel MCP tools' description, as the guide and the mail pipeline already did.
- **Still open:** a save of an edited routing drops, without a notice, a target another editor added, and overwrites their
  changes to the other fields of a kept target (`triggers`, `mentions`, `addresses`, `consultable`) and to the default
  target. When both sides changed one target's `allowedSenders`, the edit made in Settings wins without a notice. A target
  removed in one stored version and added again in a later one is not matched to the draft's card any more.
  When both sides remove a target and give its name to another one, the draft keeps its own policy (the notice names it);
  when both swap the names of two targets of one agent, that cannot be told from swapped policies.
