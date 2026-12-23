## 🔀 feat(manager): Mail control onto main; send-out conflicts, removed targets and the summary's answer rule (2026-12-22)

**Repo:** EDDI (`feat/email-mail-control`) — the branch now targets `main`, after the send-out change it was stacked on was squash-merged.

- **Merge.** The page keeps both behaviours: the per-card keys that carry an applied approval policy, and the form that
  stays up while a saved version loads. Another channel type still adopts no `emailControl`; `senderRoles`,
  `rolePolicies` and `sendOut` stay store-owned. Gate settings and approval fields are also edited in Settings, so they
  are merged field by field, not taken from the store.
- **A send-out edit no longer overwrites another administrator's change.** A refetch re-applied the edit and sent the
  newest version, so a recipient revoked meanwhile could be written back. The editor sends the version the edit started
  from until the change has been shown (409).
- **A target removed by someone else is reported.** Adopting a newer version keeps an edited routing whole, so saving
  could bring such a target back; the page now says which.
- **The policy summary names the condition for answers to earlier send-outs:** the agent that sent the mail must still be
  a target of the integration.
