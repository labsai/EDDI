## Approval view: clearer masking of form bodies and vault keys (2027-01-01)

**Repo:** EDDI. **Branch:** `fix/approval-view-form-body`

- **Form bodies.** In the preview of a call that waits for approval, the fields after a credential in a form body (`a=1&b=2`) stay readable. The same applies to a form inside a tool argument (`JsonArgumentRedactor`) and in the context text an agent designer adds to an approval (`ApprovalContextRenderer`).
- **Vault keys.** In the previewed body, a secret that came from the vault or a connection normally reads `${vault:<REDACTED>}`, so the Manager does not warn that it was written into the request.

**Decisions**

- The text rules are unchanged. Only the credentials in a form are taken out before they run, and masked at any length. What those rules read as one (a cookie or digest header, a connection string) is left to them whole, so a form on the same line as a cookie is masked as before.
- The backend tells a vault secret from a written-in one, because only it knows which values it resolved. The Manager's rule is unchanged.
- The fingerprint still covers the raw body, so approvals that wait across an upgrade stay valid. A preview stored before the upgrade keeps its text.
- The copy of a request kept in conversation memory, and logs, are masked as before.
- [hitl.md](../hitl.md) and [hitl-approval-context.md](../hitl-approval-context.md) describe what is masked and what is not recognised.
