## 📝 docs(release): upgrade-guide gaps and stale feature docs found in the 6.8 pre-release test (2026-12-19)

**Repo:** EDDI (`docs/release-6.8-corrections`)

### What changed and why

A live upgrade from 6.7.1 and a feature-by-feature test of `main` found behaviour that works as designed but
that the documentation either omits or describes as it was before. Docs only; the statements were checked
against the code, the existing reference pages or `git` (tags `6.7.0` and `6.7.1`).

- **[Upgrading from 6.5](../upgrading-from-6.5.md), "Changes after 6.7.0"** gains four entries:
  - *Vault grants are checked at every resolution* (#1616–#1618): knowledge-base endpoints, ingestion,
    scheduled source runs and the other work that runs without an agent admit only keys open to every agent;
    a narrowed grant now cuts off deployed agents as soon as it reaches the node's cache; how to find the
    affected keys. A 6.7.1 deployment with an agent-restricted embedding key loses knowledge-base search
    (`403`) and ingestion (`202`, then a failed status) on upgrade.
  - *Start-up needs the database; this release is the floor for organizations* (#1527): exit non-zero after
    `eddi.org.layout-guard.wait`.
  - *Export again*: 6.7.1's scrubber wrote `${vault:REDACTED}` into template paths, relative request paths
    and body templates of exports (fixed by #1675); the stored configs are intact.
  - *The Chat UI widget shows HTML as text unless the agent enables it*: `conversationControls` and the
    widget's `rawHtml` handling are not in 6.7.0 or 6.7.1, although two pages said "from 6.7.0".
- The section *Slack channels still declared on an agent* moves from "Changes in 6.7" to "Changes after
  6.7.0" and says "first 6.8 start": #1335 is not in the 6.7.1 tag. The intro names 6.8.
- **[Release notes](../release-notes.md):** the missing 6.7.1 row (tag date 2026-11-23, headline from its
  GitHub notes), and the upgrade-guide row now covers 6.7.x to 6.8. No 6.8 row: rows are written at release
  time. The guide on `main` has no "Behaviour changes in 6.7.1" section (it exists only on the `6.7.1` tag),
  so the intro, the guide row and the 6.7.1 row point at the 6.7.1 GitHub notes for those.
- **[langchain.md](../langchain.md):** the `documents` keys listed as "6.7.0" are 6.8.0 (no `documents`
  block exists in 6.7.x); `extractDocumentImages` is also assembled by `images.pageRender` / `tables.image`
  (`DocumentForwardPlanner.withImages`); retrieved-context and tool-activity block ids are a keyed hash under a
  per-process key (#1648), not random per block.
- **[document-handover.md](../document-handover.md):** the Manager paragraph no longer calls
  `images.pageRender` and `tables.image` unaccepted keys; the server accepts them, the section has no control
  for them yet.
- **[security.md](../security.md):** `/v1` permit mode checks the router-normalised path, so `//v1/models` and
  `/v1/./models` are served as `/v1/models`.
- **[agent-health.md](../agent-health.md):** H5 (business join) is available; greeting-only sessions get an
  outcome row but stay out of the outcome rates. **[scheduling.md](../scheduling.md):** Dream contradiction
  resolution exists (`contradictionResolution`). **[alerts.md](../alerts.md):** `enabled` defaults to
  `false`; `HEALTH` is a source. **[group-conversations.md](../group-conversations.md):** read, update and
  delete of a group need `?version=`. **[workspaces.md](../workspaces.md):** a non-owner reading a legacy
  resource's sharing state gets an empty grant list, not a refusal.
- **[agent-config-authoring.md](../agent-config-authoring.md),
  [chat-ui-embedding.md](../chat-ui-embedding.md):** the widget honours `rawHtml`, from 6.8.

### Left open

- The plaintext-to-remote-host refusal for restricted secrets (`eddi.vault.allow-plaintext-remote-hosts`)
  shipped in 6.7.0 and is not mentioned in the guide's "Changes in 6.7".
- The 6.7.1 tag's "Behaviour changes in 6.7.1" section was never brought to `main`'s guide; porting it needs
  each item checked against `main`, since some 6.7.1 fixes were made on the release branch.
- The `DocumentToolsProvider` Javadoc still says `extractDocumentImages` needs `images.mode`; the langchain.md
  "Available since" table has no row for `library.memoryCard` / `library.maxCardsRecalled`.
