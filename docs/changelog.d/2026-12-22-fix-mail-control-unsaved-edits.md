## 🛡️ fix(manager): Mail control and Settings keep, hold or announce unsaved edits while a saved version loads (2026-12-22)

**Repo:** EDDI (`fix/mail-control-unsaved-edits`) — follow-up to the Mail control tab (C7, #1711); covers #1759.

- **Sender lists typed right after switching a channel to email are kept.** The version still loading dropped them, and the
  next save could store an empty allowlist, which admits any sender.
- **Emptying the allowlist is always confirmed.** The question compared with a document that is absent while a saved
  version loads; it now compares with what was last stored.
- **The Mail control sections are held while a saved version loads.** They would write against the version before it and be
  refused as someone else's change. No section asks to "save first" when there is nothing to save, and Settings keeps
  its pointer to the tab instead of plain sender inputs.
- **Silent decisions are now said.** Notices name the target and the policy fields when a stored rule replaced one in the
  unsaved Settings, and when the draft's rule was kept although the store has a different one. An unapplied approval edit
  whose target was removed, renamed or given another agent stays visible, with its fields, until it is discarded or those
  fields are set again on the target that took its place. It cannot be applied, so it does not hold up a save in Settings.
- **A stored restriction is not loosened silently by an unsaved routing edit.** Targets have no id in the store, only a
  name, type and agent, and those can move from one target to another. A target card that was not renamed or given another
  agent follows the stored policy (approval fields and `allowedSenders`) under its name; if a target of its agent is
  missing, what it takes is named. A changed card takes the policy of its old row only if no target of that agent is
  missing and the store has nothing new under the card's name. Otherwise the draft's policy stays, and a notice names it
  if the store has a different one. An unset field and its explicit default, or the same list in another order, are the
  same rule. A test runs through two editors renaming, removing and changing the approval policy or the sender list of two
  targets of one agent.
- **A target card shows the sender list that applies now**, also when a newer stored version changed it under the card.
- **The exemption of a send-out answer is named where the rule is stated:** a target's `allowedSenders` do not apply to a
  recipient's answer. The policy summary says it with its send-out statements, and so do the hint on the target card (11
  languages) and the channel MCP tools' description, as the guide and the mail pipeline already did.
- **Still open:**
  - A save of an edited routing drops, without a notice, a target another editor added (or one they renamed, when a further
    target took its old name), and overwrites their changes to the other fields of a kept target (`triggers`, `mentions`,
    `addresses`, `consultable`) and to the default target.
  - An unchanged card follows whatever is stored under its name. When stored versions swap the names of two targets of one
    agent, or give a removed target's name and agent to a target of another agent, that is not told apart from a changed
    policy.
  - When the store adds a target just like a card renamed in the draft, the card is linked to that one; a later change to
    the card's old row is then not named.
