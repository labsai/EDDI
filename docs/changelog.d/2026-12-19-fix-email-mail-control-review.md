## fix(manager): keep a stored approval policy across a rename, and none on a non-email draft (2026-12-19)

**Repo:** EDDI (`feat/email-mail-control`)

### What changed and why

- **A target renamed in Settings while an approval Apply was in flight keeps the stored policy.**
  `withStoredApproval` found the stored target by name, so a renamed one matched nothing and the next
  Save wrote the old approval fields back. When the target list kept its length, the target at the same
  position with the same type and agent is taken to be the renamed one, and its stored approval fields
  carry over.
- **Adopting a stored version onto a non-email draft with unedited routing no longer brings the email
  approval fields along.** The store refuses them on another type, so the next Save of that channel
  failed. The stored targets are stripped with `withoutEmailApproval`, as the type change already does.
- Two tests in `channel-platform-config.test.ts` cover both.
