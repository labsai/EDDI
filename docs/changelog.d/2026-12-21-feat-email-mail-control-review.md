## 🐛 fix(manager): Mail control keeps applied policies across a save, and the policy summary is redacted (2026-12-21)

**Repo:** EDDI (`feat/email-mail-control`) — review follow-up to the Mail control tab and the policy summary.

- **An applied approval policy survives the next Settings save.** `channel-detail.tsx` moved the baseline to what a save
  stored but kept the target-card keys from before it, so after an edit made during that save a later Approval Apply
  was not merged into a renamed target and the next save wrote the old policy back. Baseline and keys now move together.
- **A policy does not follow a card to another agent.** Changing a card's agent while an Approval Apply runs keeps the
  card's own policy; the one stored for the old agent was not decided for the new one.
- **The policy summary is redacted like the document.** `GET .../email-policy` (and `read_email_policy`) is built from
  the copy the caller may read, so what the document read hides from a non-administrator (a target name that is a URL with
  a credential in it) is hidden there too. The shared redactor sees a URL only at the start of such a value.
