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
  The refusal says how many agents are allowed and in use, and what to do. At the limit a deployed agent can still
  be updated, and it keeps its place when its earlier version is undeployed while the new one loads. An agent that already serves when its
  deployment cannot be recorded stays in service and keeps its place until it is undeployed or recorded. The log says
  so and what to do: deploy it again once the database answers, or undeploy it. Nothing records it by itself.
  The answer of a waited deploy (`error` beside `READY`), the MCP tools (`deployError`), the Manager and Workforce say
  it, too. When the wait ends while the deployment is still being recorded, `error` says that this is not confirmed yet.
  If the agent was undeployed meanwhile, `error` says instead that it is not in service.
  The Workforce wizard shows such a warning again on every attempt until the workforce is saved.
  Four exceptions: in a cluster, while the
  shared list of deployments with `autoDeploy=false` cannot be read, such an agent on another node is not counted;
  a server that stands still for more than 10 minutes just before a deployment is recorded can exceed it by one;
  an agent that serves without a record is no longer counted by the other nodes once the database took no writes
  for more than 10 minutes; and an update of a deployed agent that overlaps with a new deployment and an undeploy of
  the earlier version can exceed it by one.
- **Listing quotas and reading or resetting the usage report a database that does not answer** with `503` and what
  to do, on both databases. PostgreSQL used to answer with an empty list, zero usage or a reset that was not made.
- **Audit verification reports `SIGNATURE_REMOVED`** for an entry without a signature that was written while
  the deployment was already signing. It counts as tampering. The Manager explains it. A signed entry earlier in
  the conversation is found, too, when it lies outside the range that is verified.
- **A GDPR erasure and export now cover** agent test runs, spending-control changes and the version 5 user data
  in `properties` and `properties_migrated_v6`. An erasure that runs beside an approval, a test run or another
  erasure is not undone by it. The export lists the test runs a person cancelled, too, also when the run
  was closed for another reason before it ended (new field `cancelledBy` on a run). A test run that is closed before
  it ended is remembered until its temporary conversations are deleted, also when its server stops first or its suite is deleted
  meanwhile (new field `conversationCleanup` on a run). Such a run, or one whose record cannot be read, is not removed when old runs are.
- **A permanent delete of a conversation that stops half-way can be finished.** The memory is now deleted last, so the
  retention sweep, an erasure and the clean-up of test runs still find the conversation, and its owner can repeat the
  delete. A GDPR erasure and export now also reach descriptors that earlier releases left without a memory. How an
  administrator finds them is in [GDPR](../gdpr-compliance.md), under "A deletion is all or nothing".
- **A test conversation that could not be deleted when its run ended is deleted later.** The run shows
  `"conversationCleanup": "PENDING"` until then; its result does not change. Removing old runs checks this again in the
  delete itself.
- **A test run that is still running is not removed when old runs are.** A run whose result could not be stored is closed
  as `ABORTED` a few minutes later, also when its server did not restart.
- **Re-pointing a workflow step** (`PUT …/workflows/{id}/updateResourceUri`) matches the resource by its exact store, type
  and id, in the full and the relative spelling. The new URI has to be a complete `eddi://` URI.
  Re-pointing an agent at another version of a workflow (`PUT …/agents/{id}/updateResourceUri`) follows the same rule.
- **A sync or import refuses a new workflow with a hidden credential**, in the workflow itself or in a resource it
  names, before it creates any of its resources. An upgrade does the same for a workflow that exists already: nothing
  in that workflow is changed, and the refusal names the field and what to do. The other workflows are upgraded. A
  resource that is not written anyway, because the workflow has no step for it, does not hold the workflow back, and
  neither does a credential this instance has its own value for. If the source's steps cannot be applied after all,
  because a new resource could not be created, a workflow stored here with a hidden credential stays as it is; the
  report names the resources that were already written.
- **A sync or upgrade keeps the credential inside a workflow step** (a parser step's
  `semanticFallback.embeddingParameters.apiKey`, for example), like the credentials of the other configurations. A
  workflow that differs only there is shown as unchanged and is not written. A placeholder that an earlier sync left
  here is replaced once the source holds a vault reference, in every configuration. Where it is not certain which step a
  credential belongs to, the placeholder is written and a warning names the step that needs its credential.
- **An export names what is missing**: `failedCategories` covers every section, and `auditEntriesTruncated` says
  that only the newest 10,000 audit entries are included.
- Group ids are compared as text when group workspaces, group conversations and shared artifacts are looked up.

### Decisions

- The stored credential is never merged back into a document an editor saves: that would let an editor move it
  to a host of their choice.
- A place under the agent limit is reserved first and the agents are counted afterwards. The reservation is
  extended while the deployment runs and ends with it, or 10 minutes after the last extension if the server died.
  A deployment that lost it asks again before the agent goes into service, and ends in `ERROR` if the limit is full.
- The version 5 collections carry no organisation. Their erasure and export are limited to the caller's
  organisation like every other store; once a deployment tells organisations apart, a document assigned to none is
  reached by nobody's request, and the erasure or export says so in a notice.
- An erasure withdraws a pending spending-control proposal the person made, because the rule that nobody approves
  their own proposal compares the name. It also stops a test run of theirs that is still executing.
- Who last saved a deployment setting stays recorded; the GDPR page lists it and how to replace it.
- A workflow step has no id. The sync matches it by its type, and by its place or its content where a type occurs
  several times. It never guesses: a credential entered again costs less than one in the wrong step.

### After upgrading

- **Finish the upgrade on all servers before you rely on the agent limit.** A server of the previous version reserves
  no place, so agents deployed at the same time through old and new servers can exceed the limit.
- **Repeat every erasure made during the upgrade.** A server of the previous version does not erase agent test runs,
  spending changes and version 5 user data, and it can write back a spending change it had read before the erasure,
  with the erased name.
- **Before you upgrade the first server, start no more agent test runs and wait until the running ones have ended.**
  Start new ones only when all servers run this release. When a run ends on a server of the previous version, it removes the
  agent's oldest run records without looking whether their test conversations still have to be deleted. How to find
  conversations left that way, and what to check before deleting one, is in [GDPR](../gdpr-compliance.md), under
  "Rolling upgrades".
- **Move plaintext credentials out of workflow steps and parser documents** into the secrets vault. Editors
  cannot save such a document until its credential is a reference.
- **Give every node the same audit signing key.** An entry written by a node without it is reported as
  `SIGNATURE_REMOVED`, also when the whole deployment ran without its key for a time. The moment signing began is
  recorded at the first start of this release.
- **Keep the clocks of the servers in agreement**, well under 10 minutes apart. Otherwise the agent limit and the
  spending ceiling can be exceeded, see [Tenant quotas](../tenant-quotas.md#clocks-of-the-servers).
- **Repeat an erasure** that was done before this release if the person started test runs, proposed or decided
  spending changes, or used version 5.
- PostgreSQL gets the table `tenant_agent_reservations` by itself.

The Manager loads the Platform Operator's prompt on demand, which keeps every page's first load within its budget.

### Before going back to the previous version

- **First start no new agent test runs, and wait until the running ones have ended** (status `RUNNING` in
  `GET /agenttests/runs/{runId}` and in the list of an agent's runs). A run that ends later can still leave work behind.
- **Then wait until no closed agent test run has conversations left to delete, and keep this version running until
  then.** The previous version does not find those runs, for example one closed by an erasure, so their temporary
  conversations would stay. A run that still
  has some shows `"conversationCleanup": "PENDING"` in `GET /agenttests/runs/{runId}` and in the list of an agent's
  runs. To check all of them at once, count them in the database: MongoDB
  `db.agenttestruns.countDocuments({conversationCleanup: "PENDING"})`, PostgreSQL
  `SELECT count(*) FROM resources WHERE collection_name = 'agenttestruns' AND data->>'conversationCleanup' = 'PENDING'`.
  A running server deletes them, usually within 20 minutes after the run was closed. If a delete fails, its log says why,
  and it tries again at least once an hour. If the previous version runs already, start a server with this release again
  later: it finds the runs that are still stored and finishes.

**Docs:** [Security](../security.md), [Audit ledger](../audit-ledger.md), [GDPR](../gdpr-compliance.md),
[Tenant quotas](../tenant-quotas.md)
