## fix(operator, manager): adopting an operator shows what it stores, and approvals say whose credentials they use (2027-01-01)

**Repo:** EDDI (`fix/operator-adopt-and-approval-surfaces`)

Five findings of the 2027-01-01 security review in the Manager. No backend change, and nothing
the Platform Operator is provisioned with changed.

### What changed and why

- **Adopt no longer trusts the agent it finds.** The Operator page lists agents by a marker in
  their description, which any `eddi-editor` can write. One click on **Adopt** copied such an
  agent's model endpoint and key name into `platform.operator`, which only administrators may
  write, and showed neither. **Review and adopt** now opens a dialog that lists every value it
  would store, the model endpoint first, with the agent's owner and whether an administrator last
  saved it. What was shown is what is stored; an agent changed in the meantime is refused.
- **With sign-in on, an agent an administrator did not save cannot be adopted**, and is not offered
  *Fix grant and deploy*, which would have granted it a vault key. This reads the server's own
  `callerTokenAuthor` mark on the agent version and its workflows. Where there is no mark (a version
  saved before 6.8, or sign-in off) the administrator has to confirm that they know the agent.
- **The model endpoint and key name are visible** in the status panel, the *Upgrade* confirmation
  and the *Reconfigure* form, for every provider. An endpoint the provider does not need is marked
  as such and can be cleared. Before, the form sent it along without a field for it.
- **"Your identity" is preselected on a first activation only.** A stored configuration without
  credentials, or one that came from an adoption, leaves the choice open.
- **Only `${vault:NAME}` (and the legacy `${eddivault:NAME}`) counts as a vault reference** when the
  operator configuration records a key name. `vault:NAME`, `{vault:NAME}` and `$vault:NAME` are
  plain text to the server and no longer become a reference to that key.
- **Approvals name the requester.** The Approvals list, the approval card and the conversation page
  show the conversation's user. When it is somebody else, the card says that approving sends the
  request with the approver's credentials, or that it may when the header is redacted.
- **Invisible characters are shown.** Bidi controls and zero-width characters in a request are
  written out as escapes (`\u202E`) on the approval card, so it cannot read differently from what is
  sent.
- **An agent export is downloaded from this deployment only.** The download followed the export's
  `Location` header with the user's token wherever it pointed; another origin is now refused.
- The comments beside the operator guards describe what `SelfUngatingGuard` enforces and how a
  task's `toolApprovals` combines with the agent's.

### Design decisions

- An agent marked as not saved by an administrator is refused rather than allowed after a warning: a
  new operator costs one activation. An administrator who wants that agent can read it and its
  workflows and save them.
- The card says "may" for a redacted header because the server hides `Authorization` whatever it
  holds, so the browser cannot tell a caller token from a stored key.
- Escapes are applied where text is rendered, never to what is parsed, compared or sent. The editor
  for amended arguments and the answer editor show the text as it is.

**Files:** [`operator-discovery.ts`](../../ui/manager/src/lib/api/operator-discovery.ts),
[`adopt-operator-dialog.tsx`](../../ui/manager/src/components/operator/adopt-operator-dialog.tsx),
[`operator-settings-list.tsx`](../../ui/manager/src/components/operator/operator-settings-list.tsx),
[`operator-activation.tsx`](../../ui/manager/src/components/operator/operator-activation.tsx),
[`approval-banner.tsx`](../../ui/manager/src/components/hitl/approval-banner.tsx),
[`visible-text.ts`](../../ui/packages/app-kit/src/lib/visible-text.ts),
[`backup.ts`](../../ui/manager/src/lib/api/backup.ts)
