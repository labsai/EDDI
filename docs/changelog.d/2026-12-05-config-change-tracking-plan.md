## Plan: record who changed a configuration version, and why (2026-12-05)

**Repo:** EDDI · **Branch:** `docs/config-change-tracking-plan`

**What changed:** added [`planning/config-change-tracking-plan.md`](../../planning/config-change-tracking-plan.md). No code changed.

**Why:** a new configuration version does not record who made it or why. `ResourceDescriptor.createdBy` / `lastModifiedBy` exist but nothing sets them. The admin-action ledger has the principal but not the resulting version. No reason is captured anywhere.

**Design decisions:**
- Descriptors are already versioned in step with their resource, so the per-version record (`change`: actor, origin, note, changesetId) goes on the descriptor version. No new collection and no migration on either backend.
- The reason travels in an `X-EDDI-Change-Note` header (or an MCP `changeNote` argument), so no store interface or body changes. The loopback forwards it, so a cascade stays one changeset.
- The note is optional by default (`eddi.config-changes.note.mode`). The ledger gains the resulting version and changeset id but never the note.

**What's next:** phase 1 (capture on both databases), then the read endpoints, then the Manager and Platform Operator. The plan's §7 lists the open decisions.
