## 🔐 fix(stores, audit, gdpr): credentials, limits, audit verdicts and exports say what is true (2026-12-25)

**Repo:** EDDI (`fix/store-audit-export-consistency`)

### What changed

- **Workflow and parser documents hide plaintext credentials from editors**, like the other configuration
  types. An administrator still reads them as stored. A document that carries the marker is not stored; the
  Manager says before saving which step to take: paste a `${vault:…}` reference, or ask an administrator.
  Moving a workflow to a new version of one of its resources works without touching the credential.
- **Conversation logs and approval details** show compiled prompts and audit data only to people who may see
  the agent's configuration. The user of the conversation and an approver without that right get the rest.
- **The agent limit of a tenant is exact**, also when several agents are deployed at once or on several nodes.
  The refusal says how many agents are allowed and in use, and what to do.
- **Audit verification reports `SIGNATURE_REMOVED`** for an entry without a signature that was written while
  the deployment was already signing. It counts as tampering. The Manager explains it.
- **A GDPR erasure and export now cover** agent test runs, spending-control changes and the version 5 user data
  in `properties` and `properties_migrated_v6`.
- **An export names what is missing**: `failedCategories` covers every section, and `auditEntriesTruncated` says
  that only the newest 10,000 audit entries are included.
- Group ids are compared as text when group workspaces, group conversations and shared artifacts are looked up.

### Decisions

- The stored credential is never merged back into a document an editor saves: that would let an editor move it
  to a host of their choice.
- A place under the agent limit is reserved first and the agents are counted afterwards. The reservation ends
  with the deployment, or after 10 minutes if the server died.
- An erasure withdraws a pending spending-control proposal of the person, because the rule that nobody approves
  their own proposal compares the name. It also stops a test run of theirs that is still executing.
- Who last saved a deployment setting stays recorded; the GDPR page lists it and how to replace it.

### After upgrading

- **Move plaintext credentials out of workflow steps and parser documents** into the secrets vault. Editors
  cannot save such a document until its credential is a reference.
- **Give every node the same audit signing key.** An entry written by a node without it is reported as
  `SIGNATURE_REMOVED`. The moment signing began is recorded at the first start of this release.
- **Repeat an erasure** that was done before this release if the person started test runs, proposed or decided
  spending changes, or used version 5.
- PostgreSQL gets the table `tenant_agent_reservations` by itself.

**Docs:** [Security](../security.md), [Audit ledger](../audit-ledger.md), [GDPR](../gdpr-compliance.md),
[Tenant quotas](../tenant-quotas.md)
