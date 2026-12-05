## Plan: record who changed a configuration version, and why (2026-12-05)

**Repo:** EDDI · **Branch:** `docs/config-change-tracking-plan`

**What changed:** added [`planning/config-change-tracking-plan.md`](../../planning/config-change-tracking-plan.md). No code changed.

**Why:** a new configuration version does not record who made it or why.
- `ResourceDescriptor.createdBy` / `lastModifiedBy` exist but are never set.
- The admin-action ledger has the principal but not the version a write produced.
- No reason is captured anywhere.

**Design decisions:**
- **An append-only change log** (`IConfigChangeStore`, with MongoDB and PostgreSQL twins), keyed by resource version. The first draft put the record on the descriptor version. A critical review showed why that fails:
  - descriptors are copied forward, so a missed stamp misattributes the next version;
  - deletes, renames and sharing changes rewrite descriptors in place;
  - descriptor and resource versions drift;
  - neither backend can index nested fields over history.
- **Signed loopback context.** The change context travels across the internal loopback in a header signed with a per-process key, so origins such as MCP, cascade, import or agent are server-established and cannot be claimed by an outside client.
- **Compiler-enforced coverage.** Every descriptor mutation must name a `ChangeKind`, so no writer can skip the record.
- **Notes and access.** Notes are optional by default and capped. They are refused when they look like a credential, never templated, and labelled untrusted wherever a model reads them. Viewers see an actor label; editors see notes.
- **Derived changesets.** An agent version's changeset is derived from the versions it references, not from a client-chosen id.

**What's next:** phase 1 (record, verified live on both databases), then the read endpoints, then the Manager and Platform Operator. The plan's §15 lists the open decisions.
