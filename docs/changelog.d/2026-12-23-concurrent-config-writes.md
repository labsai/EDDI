## fix(sharing): a descriptor write no longer undoes a revoke or an erasure (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1736

Sharing changes, the descriptor `PATCH` and the version advance on every save read a descriptor,
changed the copy and stored it unconditionally. A write that started before a revoke or a GDPR
erasure and finished after it put the grant, or the erased name, back.

- **Every descriptor write is conditional on the row it read**, on MongoDB and PostgreSQL, and is
  worked out again on the new row when that one changed. That includes the archive copy a version
  advance leaves behind, a change of a historic version, and the archive row and tombstone a storage
  delete writes ([`ModifiableHistorizedResourceStore`](../../src/main/java/ai/labs/eddi/datastore/ModifiableHistorizedResourceStore.java)).
- **Owner, space, visibility and shares come from the stored row** on every write that is not about
  sharing ([`DocumentDescriptorStore`](../../src/main/java/ai/labs/eddi/configs/descriptors/mongo/DocumentDescriptorStore.java)).
- **A sharing change checks the caller's permission again** on the row it ends up changing, so an
  owner replaced meanwhile gets the refusal rather than the write.
- A descriptor `PATCH` that loses against a new version answers `409` and changes nothing.

Not covered: name and description are still last-write-wins between two editors.
[GDPR compliance](../gdpr-compliance.md) names what an erasure can still miss, a configuration newly
created for or shared with the erased user.

## fix(gdpr): an erasure no longer hangs behind a stalled log write (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1574

Erasure waited without limit for the log flush in progress, so one stalled database connection held
it open. [`BoundedLogStore`](../../src/main/java/ai/labs/eddi/engine/runtime/BoundedLogStore.java) now
waits up to 8 seconds, below the 10 seconds a replica has to answer the cluster stop. After that the
entries still in memory are rewritten, the user is marked as erased, and the step is reported:
`logBuffer` in `failedSteps`, or `clusterStop` for another replica. Re-run the erasure once the
database answers.

## fix(agents): a refused agent delete ends no conversations (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1571

`DELETE /agentstore/agents/{id}?endAllActiveConversations=true` ended the conversations and then
deleted. An update committing in between made the delete answer `409` with the conversations already
gone. [`RestAgentStore`](../../src/main/java/ai/labs/eddi/configs/agents/rest/RestAgentStore.java) now
deletes first, which the store refuses for a stale version, and ends the conversations afterwards,
including those of a version deployed while the delete ran.

**Behaviour change:** conversations that cannot be ended no longer stop the delete. It completes and
the response carries `X-Conversations-Left-Open: true`, also when the deployments cannot be listed
again after the delete. MCP `delete_agent` answers `conversationsLeftOpen: true`, and the Manager shows
a warning, for a single agent and for the members of a group; the header is exposed through CORS.
`AgentDeleteEndsConversationsParityTest` runs the delete as a non-admin owner with workspace
enforcement on, against MongoDB and PostgreSQL. See
[Deployment management](../deployment-management-of-agents.md).

Ending after the delete keeps the caller's authority: the delete keeps the agent's descriptor, marked
deleted, so the `EDIT` check on the agent still answers for its owner, both inside the delete and for
`GET /conversationstore/conversations/active/{agentId}` and `POST …/end` afterwards. The parity test
now covers the second case too. The Manager warnings name those two calls (the Conversations page can
only delete) and stay open until they are closed, and a permanent group delete that fails after its members are gone still reports the
members whose conversations were left open.

Merged with organization scoping (#1771): the conditional update and the archive-on-delete read,
write and delete only the caller's org and stamp the rows they write, on MongoDB and PostgreSQL
([`ResourceStorageOrgIsolationTest`](../../src/test/java/ai/labs/eddi/datastore/ResourceStorageOrgIsolationTest.java)).

```decision-log
| 2026-12-23 | An agent delete with `endAllActiveConversations=true` deletes first and ends the conversations after | Ending first could not be undone when the delete was then refused for a version saved meanwhile (issue 1571) | A cluster-wide lock on the agent for the length of the delete |
```

## fix(signing): deleting a superseded key no longer races a deployment (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1746

A superseded signing key was deleted after one look at what is deployed, so an older version deployed
between the look and the delete lost its key.
[`RetiredSigningKeys`](../../src/main/java/ai/labs/eddi/configs/agents/RetiredSigningKeys.java) now
looks again after the delete and puts back every key a deployment has started to use, or all of them
when the second look fails. A key revoked, or whose agent was deleted, in the meantime is not put back;
that is checked before and after. Still open, and listed in [Agent signing](../agent-signing.md): an older
version that another node is loading during both looks, or that is deployed after the key is gone, and a
crash or a vault refusal while the key exists only in memory.

A deploy request registers before it is queued, and the runtime lists it only once it starts, so both
looks now count the registered versions too. The signing-key endpoints build their own copy of the
cleanup, which was also missing the cluster's deployment records (since the class was added); it gets
both now.

## feat(alerts): alert rules carry a version, and a stale save is refused (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1743

Two people editing one alert rule silently overwrote each other; an editor left open could switch a
rule back on that a colleague had switched off.

- `AlertRule` has a `version`, set by the server and counted up on every save in one conditional
  write on MongoDB and PostgreSQL. A `PUT /alerts/rules/{ruleId}` from an older version answers
  `409 RULE_MODIFIED`.
- **Existing clients keep working:** a `PUT` without `version` replaces whatever is stored, as before.
  Rules stored by an older release read as version `0`; nothing is migrated.
- A GDPR erasure that takes a name off a rule counts the version up, so an update in flight cannot
  bring the name back.
- The Manager's rule editor, for every source including agent health, sends the version. On the `409`
  it keeps the edits on screen and offers **Load the current rule**
  ([`alert-rule-editor.tsx`](../../ui/manager/src/components/alerts/alert-rule-editor.tsx)).

Not covered: a server of the previous release drops the version when it saves a rule, so the check
restarts at `0` there; [Alerts](../alerts.md) says what to do during a rolling upgrade or rollback.

See [Alerts](../alerts.md).

```decision-log
| 2026-12-23 | An alert-rule `PUT` without a `version` keeps replacing the stored rule | API clients written before the field existed send none and must keep working (issue 1743) | Refusing it with `400` or `409`; an `If-Match` header as the model price catalog has: the rule is read and sent back whole, so the field travels with it |
```
