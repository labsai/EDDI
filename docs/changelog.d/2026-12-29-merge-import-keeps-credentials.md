## fix(backup): a merge import keeps the credentials stored here (2026-12-29)

**Repo:** EDDI (`fix/merge-import-keeps-credentials`)

### What changed and why

An export replaces the credentials it recognizes with the placeholder `${vault:REDACTED}`. An import with
`strategy=merge` wrote that placeholder over the credential of the existing resource and only warned
about it, so an agent stopped working after the import until someone entered its keys again. The
instance sync and `strategy=upgrade` already kept the stored value.

- `RestImportService`: every merge update (agent, workflow, configurations, snippets, schedules) now
  writes the stored value where the archive has the placeholder. The rollback of a failed import is
  unchanged. The save-time warnings of LLM configurations and workflows describe the document that was
  written.
- `ExistingCredentials` (new): combines the two documents. If that fails, the resource is not updated:
  the import fails, or, for a prompt snippet, goes on without that snippet.
- `ScrubbedSecrets`, `WorkflowOnTarget`: the matching and the check for a changed destination are
  shared with the sync.
- Import, upgrade and sync: under a changed destination a stored value is kept only if it is made of
  vault references alone. `Bearer ${vault:key}` now counts as such; a value with a literal beside the
  reference does not any more.
- Docs: [Credentials on an Import](../import-export-an-agent.md#credentials-on-an-import).

### Design decisions

- **Only the placeholder yields.** A vault reference written in the archive is still applied. A merge
  is also used to roll out configurations kept in version control, where a new reference is a
  deliberate change. The sync keeps the target's reference, because it joins two instances that each
  have a vault of their own.
- **A credential in plain text does not follow a changed host or provider**, as in the sync.
- **Text around a credential stays as stored**, and a warning names the field. The warning is decided
  on the archive's text alone, so that it says nothing about the stored value.
