## 🔀 chore(manager): Agent Health wiring on #1389's final head (2026-12-08)

**Repo:** EDDI (`feat/agent-health-ui-wiring`, PR #1390)

### What changed and why

The branch merges `feat/agent-health-h3` at 4353d6b8, the head #1389 merges into `main` with (it carries `main` through
#1633). The merge had no conflicts and needed no UI change: between the previous base and this one, H3 changed only its
storage, rollup and retention internals, the session views' default origins (read from the window and the baseline, as
the report reads them) and the MCP tool description. No REST path or response field the Manager reads changed.

### Design decisions

- **Operator revision:** this PR does not touch the operator prompt or its allow-list, so the revision is the base's
  (96) with the base's fingerprint and lineage; no bump.

### What's next

Retarget #1390 to `main` once #1389 has merged, so CI and the merge-gate review run on it.
