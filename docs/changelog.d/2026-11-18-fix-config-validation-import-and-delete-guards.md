## fix(configs): save-time validation, in-use delete guards, fail-closed import, whole-or-nothing export, deployment failure reason (2026-11-18)

**Repo:** EDDI (`fix/config-validation-import-and-delete-guards`)

### What changed and why

Findings E4-E9 and F5 of the November 2026 code review (live: L5, L11, I1, I2, OI4), then a fix round answering the branch's independent review (M1-M6, S1-S9).

**Import must not produce a hollow agent silently (E6, E7, E8; I1, I2).** A `strategy=create` import (and the first promotion of `…/sync`, single or batch) whose workflow names a configuration the archive does not contain used to drop the step, log a WARN and answer 201 — an agent that deploys `READY` and cannot answer. It is now refused with `422` listing every missing reference; the archive's workflows are scanned before the first write, so nothing is written and nothing has to be rolled back. `allowIncomplete=true` (a query parameter, and a `SyncRequest` field for batch sync) imports it anyway. A 201 with findings carries `X-Import-Warnings` and a JSON body (`resourceUri`, `warnings`, `dropped`); `UpgradeResult.warnings` carries the same for upgrade and sync. Missing `${vault:…}` secrets are reported only to administrators, the role that may read secret metadata. Two same-name snippet files in one archive no longer create two snippets, and a created RAG config's schedules are removed when the import rolls back. Files: `RestImportService`, `IRestImportService`, `UpgradeExecutor`, `SyncRequest`, `ImportVaultReferences`.

**Save-time validation (E4; L11).** `LlmConfigSaveValidator` and `WorkflowConfigSaveValidator`, called by `LlmStore` / `WorkflowStore`, refuse only what fails at run time; each rule names the runtime code that fails on it. LLM: a task type no builder exists for (when no cascade is configured), a cascade step whose own or inherited type is blank or unknown, a step `timeoutMs <= 0`, a numeric parameter outside the range `model-parameters.json` declares (or NaN) in what the request would carry (after the catalog's model rules drop what the model rejects; see the 2026-12-05 review round below), and the deploy-time cascade and self-hosted endpoint errors. Not checked any more, because the runtime copes: a cascade step without a type (it inherits the task's), `retry.maxAttempts < 1` (clamped to one attempt), a blank model key, a parameter that does not parse, negative backoff values, the judge model. Workflow: a step without a type, an `eddi:` type without a registered host, and a missing or malformed `config.uri` for the steps whose task cannot configure without one (behavior/rules, httpcalls/apicalls, llm/langchain, mcpcalls, rag); a context-only `ai.labs.output` step without a uri is valid again, and the uri is trimmed as the runtime trims it.

**One leniency mechanism (M1, M2, M3).** `ConfigValidationPolicy` is gone; the marker is `ai.labs.eddi.configs.LenientConfigWrite` (a `ScopedValue`, byte for byte the class `fix/pipeline-trust-and-robustness` adds). Inside it the validators only log; outside they throw (400). The rule for the series:
- *strict*: REST create/update/patch, MCP `create_resource`/`update_resource`, the cascade-save (`AgentCascadeService`, MCP `apply_agent_changes`);
- *lenient, in process*: import (create, merge and the rollback compensations), sync and upgrade, every duplicate endpoint (the agent deep copy reaches the REST beans in process), and the API-agent re-sync's rewrite of the stored LLM config and workflow, which now writes through the in-process REST beans inside the marker rather than its loopback HTTP client;
- *valid by construction*: agent setup (`/agentsetup`, MCP `setup_agent`/`create_api_agent`, the Operator bootstrap) writes through loopback HTTP clients the thread-bound marker cannot reach; a test proves everything it generates passes the strict checks.
No request header or parameter makes a save lenient. Warnings shown to the caller are collected explicitly before each write (`problems(...)`), not through the marker. `ConfigWritePathPolicyTest` holds the write-path table and fails when a new class writes LLM configs or workflows without being classified; `ConfigSaveValidatorRegressionNetTest` sweeps `docs/agent-configs/`, every LLM or workflow JSON example in `docs/`, and the setup wizard's output through the strict checks.

**In-use guards on delete (E5; L5, OI4).** `ResourceInUseGuard`, called from `RestVersionInfo.delete`: deleting a workflow or configuration version that something uses answers `409` (`RESOURCE_IN_USE`) unless `force=true`, now a declared query parameter of every guarded delete endpoint (workflow, LLM, behavior, httpcalls, mcpcalls, output, property, dictionary, rag, parser). "Uses" covers what a deployment pins: a workflow version an older, deployed agent version lists, and a config an older workflow version names that a current or deployed agent version lists (S2). The lookups are id-only reverse queries (new `IResourceStorage.find…ContainingAny`, one `$in` / one OR-ed `@?` jsonpath query per 50 URIs on the existing indexes) plus one read of the deployment records; descriptors are read only to name users (S6). Counts and names cover only what the caller may view, with a yes/no `othersNotListed` (S4). A lookup that fails refuses with `503 IN_USE_CHECK_FAILED` instead of deleting unguarded. Deleting a deployed agent with active conversations answers `409` (`AGENT_HAS_OPEN_CONVERSATIONS`) unless the declared query parameter `endAllActiveConversations=true`; the conversations are counted first and ended only after every check that can still refuse has passed (M6), page by page, with the new end reason `agent-deleted`. The guard is constructor-injected into `RestAgentStore`; the cascade bypass is a `ScopedValue` (`callUnguarded`); MCP passes `force` / `endAllActiveConversations` as arguments.

**Export is whole-or-nothing (E9).** An export that cannot serialize or write a configuration, the snippets or the schedules fails (`500`; `422` naming the resource when a stored configuration cannot be serialized) instead of producing an archive that looks complete. A configuration whose descriptor row is missing is exported without it, as before (S7).

**Deployment failure reason (F5), part.** A failed deployment carries a reason code from a closed set (`VAULT_GRANT_MISSING`, `STEP_TYPE_UNKNOWN`, `CONFIG_INVALID`, `REFERENCE_MISSING`, `DEPLOYMENT_FAILED`), classified by the most specific cause in the chain, returned by default as `failure: {code, message}` to everyone who may use the agent, and counted in `eddi.deployment.failed{reason}`.

### Design decisions

- Pinned deployments, not only current versions, protect a resource; the cost stays a constant number of indexed queries per delete. Rejected: reading every deployed agent's configuration (cost grows with deployments).
- A failed in-use lookup refuses (503, retryable, `force=true` as the explicit way past it): the delete is irreversible and the check is what stands between it and an agent that stops working. Rejected: proceeding with a WARN.
- Conversations paused for a human (`AWAITING_HUMAN`) are neither counted nor ended by an agent delete — the rule undeploy and old-version cleanup follow — so a forgotten approval cannot block a delete and a pending human decision is not destroyed as a side effect.
- `importAgent` / `executeSync` gained `allowIncomplete` on the JAX-RS method itself (an overload cannot add a query parameter); the previous signatures stay as default methods.

### Behaviour changes an upgrader will notice

- `strategy=create` imports of archives that name missing configurations answer 422 (add `allowIncomplete=true` for the old behaviour).
- Saving an LLM config or workflow that cannot run is a 400; what the runtime tolerates is accepted as before.
- Deleting a used workflow/config (including one only a deployed older version uses) is a 409; a deployed agent with active conversations is a 409; a store that cannot answer the check is a 503.
- A failed export is a 500 (422 for a configuration that cannot be serialized) instead of a smaller archive.
- **The Manager follow-up ships on this branch** (see the 2026-12-05 "Manager asks before ending a member's conversations" entry below): a deleted agent or group member with active conversations is no longer reported as "could not be deleted" forever; the Manager asks, then retries with `endAllActiveConversations=true`.

### What is left

Persisting the deployment failure reason in the deployment record (both backends) — left out because open PRs #1398 and #1416 change `PostgresDeploymentStorage` and the undeploy ordering. A deployment made with `autoDeploy=false` is not recorded and so does not pin resources for the in-use guard. Manager "used by" confirmation and the `force` option (a UI follow-up; the `endAllActiveConversations` question shipped on this branch, 2026-12-05).

## fix(configs): review round on PR #1492 — in-use check scope, proxy-safe step registry, sync descriptors (2026-11-25)

**Repo:** EDDI (`fix/config-validation-import-and-delete-guards`)

Merged `origin/main` (conflicts: `McpAdminTools` delete tools keep the new `force` / `endAllActiveConversations` arguments behind main's `McpToolTiers` gate; the Full Metrics panel this branch added took id 462, because main's Organizations row took 459). Then the CodeRabbit round and the two red checks:

- **Integration Tests:** `WorkflowCrudIT` saved a rules step without a ruleset, which the save check refuses; the fixture names one, and a new case asserts `400` for an unknown step type and for a rules step without a uri.
- **CodeQL `java/user-controlled-bypass`:** a name heuristic. `ResourceInUseGuard.authorityOf` contains `auth`, so CodeQL took it for an authentication action and the documented `force=true` override for a bypass of it. Renamed `hostOf`; nothing else changed.
- **The step-type check never ran in a deployment.** `WorkflowConfigSaveValidator` read the registry as a field of the CDI client proxy (null there), and the NPE was taken for "no container". It goes through `isKnownStepType` now.
- **In-use check scope.** A soft delete checks the one version; a permanent delete checks every stored version up to the newest, soft-deleted ones included, not up to the version requested. The counter cannot wrap at `Integer.MAX_VALUE`, which used to loop until out of memory. The reverse lookups read from the primary. An agent delete whose deployment discovery failed is a `503` instead of going ahead with a partial list. Workflows store reference URIs trimmed so the exact-match lookup finds them. An agent delete's bulk end skips a conversation that paused for a human after it was listed.
- **API-agent sync** writes the LLM config and workflow in process, which skips `DocumentDescriptorFilter`; it now advances each descriptor itself.
- **MCP** `delete_agent` / `delete_resource` return the guard's refusal body instead of `INTERNAL` or a false `deleted`.
- **Export / import:** a configuration the selection leaves out no longer fails the export when it cannot be serialized; an unrelated unreadable snippet no longer fails it; pruning and detection of missing archive references count depth the same way; an imported knowledge base's schedule cleanup is recorded before the sync that can fail part-way. A disabled model cascade's steps no longer refuse an LLM config save.

- **Agent delete never ends a pending approval.** New `IConversationService.endConversationUnlessAwaitingHuman`: it reads the state and ends the conversation with one conditional update from that state, which also requires that no HITL pause bookmark (`hitlPausedAt`) is set (new `IConversationMemoryStore.endIfStateAndNotPaused`, implemented on MongoDB and PostgreSQL). It retries a lost race a few times and fails rather than forcing. A conversation that pauses between the read and the write is left paused, and so is one whose approval a resume is still working on (`IN_PROGRESS` with the bookmark, including a resume that crashed). A turn the end wins against finds its pause commit refused. The agent delete's bulk end (`RestConversationStore.endActiveConversationsLeavingPaused`, not an endpoint) uses it. The public bulk end no longer treats the `agent-deleted` reason specially. Undeploy is unchanged: with `endAllActiveConversations=true` it ends paused conversations on purpose, and changing that is a behaviour decision of its own.

Left for a decision: the race between the version check and ending conversations on an agent delete (closing it needs a delete reservation or a lock); a dictionary a parser *document* lists is not looked up by the in-use guard; deployments made with `autoDeploy=false` pin nothing; and whether to dismiss the CodeQL alert or keep the rename.

```decision-log
| 2026-11-18 | Lenient config writes use one marker, `LenientConfigWrite` (a ScopedValue), entered in process; writers that go through loopback HTTP (agent setup) generate valid configs instead, proven by a test | Save-time checks for LLM configs and workflows must not break import, sync, duplicate and setup; the marker cannot cross a loopback HTTP request | A thread-local policy of its own (a second mechanism next to the shared marker); a request header or parameter that makes a save lenient (anyone could send it) |
```

## 📝 docs(configs): the delete guards' known limits are written down (2026-12-01)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. Docs only.

`docs/deployment-management-of-agents.md` ("Delete guards (409)") now lists the two limits CodeRabbit found and that
are deferred: a dictionary listed only inside a standalone parser document is not found through that parser, so its
delete is not refused; and an agent update committing between the last version check and the delete, on a request with
`endAllActiveConversations=true`, leaves the conversations ended and the delete answering `409` (a retry with the
current version completes it). The third limit — versions deployed with `autoDeploy=false` pin nothing — was already
stated there.

## 🐛 fix(configs): parser-document dictionaries on a strict import, every running version on an agent delete (2026-12-02)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. Merged `origin/main` and fixed three CodeRabbit findings.

- **Strict create import and a parser document's dictionary.** A dictionary named only by a parser document the archive
  carries, and left out of the archive, used to be written into the new parser under the source's id; `InputParserTask`
  merges that document's extensions at deploy time, so the parser named a dictionary this instance does not have, and the
  import still answered `201`. `RestImportService.dropUnresolvableParserEntries` now records it as missing (the pre-scan
  refuses with `422` before the first write) and, with `allowIncomplete=true`, removes the entry and lists it under
  `dropped`. A merge is unchanged. Documented in [agent-sync-guide.md](../agent-sync-guide.md#incomplete-archives).
- **Agent delete found only the latest running version per agent.** `RestAgentStore.liveDeploymentsOf` asked
  `getAllLatestAgents`; an older version deployed with `autoDeploy=false` (no record) next to a newer recorded one was
  neither counted for open conversations nor undeployed. It asks `getAllDeployedAgents`, every registered version in any
  status; `undeployAgent` removes a version whatever its status.
- **Dashboard.** The "Failed deployments by reason" panel plots a per-second rate; it is now "Deployment failure rate by
  reason" with unit `ops`, and the Kubernetes copy is regenerated.

## 🧪 test(configs): tests brought in line with the save-time checks and the strict parser import (2026-12-03)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. Merged `origin/main`; three tests failed on CI.

- `RestImportServiceRagScheduleCompensationTest` constructs `RestImportService`, so it shares `<working directory>/tmp/`
  and now carries `@SharedWorkingDirTmp` (`SharedWorkingDirTmpGuardTest`).
- `RestImportServiceReviewFixesTest.parserDocumentReferenceIsChecked` relied on a create keeping a parser document's
  reference to a dictionary the archive left out. A create now refuses that with `422`, so the VIEW check is exercised on
  a merge (where the entry is kept), and a new test pins the create's `422` with nothing written.
- `LlmStoreRescueValidationTest`'s fixture had no provider `type`, which the new `LlmConfigSaveValidator` requires. The
  fixture names `openai`; `convertToObject` `"TRUE"` and templated values are still accepted, as on `main`.

## 🧪 fix(configs): two guards main added since the last merge (2026-12-05)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. `Build & Test` failed on two repo-wide guards that
landed on `main` after this branch's panel and MCP error path were written.

- **`MetricsDashboardCoverageTest.panelIdsAreUnique`.** `main` added the "Streaming transport (SSE)" row as panel id 469,
  the id this branch had given "Deployment failure rate by reason". The branch's panel is now 478 in
  `docs/monitoring/eddi-full-metrics-dashboard.json` (477 is taken by PR #1489's "Refused vector-space checks by reason",
  so the two cannot collide when both land), and `scripts/sync-monitoring-assets.py` regenerated the Kubernetes copy.
- **`McpToolErrorLeakScanTest.noExceptionTextInErrorResults`.** `McpAdminTools.inUseRefusal`'s fallback for a body that
  cannot be serialised answered `String.valueOf(body.get("error"))`. It now keeps the guard's message only when it is a
  string and otherwise answers a stable "The resource is in use", so no arbitrary object's text reaches the caller. A
  test in `McpAdminToolsTest` pins both branches.

## 🔧 fix(configs): review round on the import pre-scan, the agent cascade and cascade parameters (2026-12-05)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. Findings of the CodeRabbit review of `9657385`.

- **Agent cascade and deployed older versions.** `RestAgentStore.deleteAgent` with `cascade=true` re-checked a workflow
  against current agent versions only (`getAgentDescriptorsContainingWorkflow` skips an older version), so another agent's
  *deployed* older version that lists it did not keep it. The cascade now also asks
  `ResourceInUseGuard.workflowUsedByOtherAgents` — the direct workflow delete's test, over every version up to the current
  one as the plan walks them, without the deleted agent (whose deployment records still exist then) — and keeps the
  workflow when it answers yes or cannot answer.
- **Strict create pre-scan.** The importer reads every quoted `eddi://` string of a config type, but detection and pruning
  looked only under `uri` keys: a bare reference to a missing file passed the pre-scan and failed later with `400`, with or
  without `allowIncomplete`. `collectMissing`, `referencesMissingFile` and `pruneMissingEntries` now treat any `eddi://`
  string value as a reference (at the same depth limit), and pruning removes a map entry that is itself such a reference (a string, or a map with its own missing
  `uri`), so nothing reported as dropped is left for the importer. A padded reference is trimmed before the check, as the
  workflow store trims it before storing.
- **Snippet merge.** A second archive file with the same snippet name sent the version read before the loop; the store
  refused it as stale and the file's content was lost with a log line. The name map now records the version each update wrote.
- **Cascade parameters at save.** `LlmConfigSaveValidator.checkCascade` checked every task parameter under a step of
  another provider, while `CascadingModelExecutor.mergeParams` passes it only the vendor-neutral ones
  (`CascadeCredentialPolicy`): a gemini `thinkingBudget` of 0 was refused under a qwen step that never receives it.
- **Canonical reference URIs.** The workflow store keeps a versioned step reference as `<path>?version=<n>`: the runtime
  reads only id and version, and `?version=1&extra=x` stored as written was invisible to the in-use guard's exact match.
- **MCP delete refusals.** A delete store's 5xx answer keeps only its status in `delete_agent` / `delete_resource`; the
  shared `McpToolUtils.responseJson` is unchanged (it deliberately keeps resource-authored 503/504 text).
- **Docs.** `agent-sync-guide.md` no longer says the pipeline never loads a parser document, and says what a create does
  with a dictionary only a parser document names; `deployment-management-of-agents.md` describes the cascade's check.

## 🖥️ fix(manager): ask before a delete ends an agent's active conversations (2026-12-05)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. The Manager follow-up this branch's agent-delete guard
needs: a deployed agent with active conversations is refused with `409 AGENT_HAS_OPEN_CONVERSATIONS`, and the group
delete reported such a member as "could not be deleted" with no way on.

- **Group + agents delete** (`@eddi/app-kit` `deleteGroupWithMembers`): a member refused for that code is reported apart
  (`GroupMembersDeleteError.withOpenConversations`, with the count from the body's `openConversationsCount`, and
  `memberNames` from the group). The body's `code` is read from the parsed body (`openConversationsRefusal` in
  `lib/api/agents.ts`); `ApiClientError.code` is set only for an `{error, message}` envelope and would miss it.
  `offerEndMemberConversations` (`hooks/use-end-member-conversations.ts`) puts the question in a small store, and
  `EndMemberConversationsPromptHost` (`components/groups/end-member-conversations-prompt.tsx`, shown by
  `EndMemberConversationsPromptSlot`, mounted once in `AppProviders`, so in both apps) shows a dialog naming those members with their counts and saying their conversations
  will be ended. It is not owned by the page that asked: on the soft path the group is already deleted, and the group page
  and Workforce settings swap to an error state when their refetch of it fails, which would have taken a page-owned
  dialog with them unanswered. **Confirm** runs
  `resumeGroupDeleteEndingConversations`: `endAllActiveConversations=true` only for those members (an id set, never a
  blanket flag, so a member that gains conversations later is asked about again); on the permanent path the whole delete
  runs again (the group is still there, and is purged last), on the soft path only the members still listed (the group is
  already soft-deleted); a member refused again for the same reason is asked about again. **Cancel** deletes nothing more
  and reports them as kept (`describeGroupDeleteError`). Other failures are reported as before. Wired into the Manager's group list (`pages/groups.tsx`), the group page
  (`GroupConfigPanel`, shared with Workforce's board) and Workforce settings, so no entry point still dead-ends.
- **Single agent delete**: `deleteAgent` / `useDeleteAgent` take `endAllActiveConversations`. The agent page's
  `DeleteAgentDialog` treated every `409` as a stale version (Reload only); for this code it now says how many
  conversations are active and offers **End conversations and delete**. The Agents list's dialog does the same.
- **i18n**: eight `groups.*` keys in `@eddi/app-kit`'s locales and three `agents.*` keys in the Manager's, in all eleven
  locales. **Docs**: [deployment-management-of-agents.md](../deployment-management-of-agents.md#delete-guards-409)
  says what the Manager does.
- **Platform Operator**: unchanged. Its allow-list holds no agent or group `DELETE`, and its prompt does not describe
  the Manager's delete dialogs, so there is nothing for it to learn here; no revision bump.
- **Tests**: `groups.test.ts` (refusal reported apart with no flag; a 409 without the code stays an ordinary failure;
  soft and permanent resume send the flag only for the confirmed member, the soft one never deletes the group again);
  `groups-delete-open-conversations.test.tsx` (MSW, the guard's exact body: dialog names the member; confirm retries
  only it with the flag; cancel sends nothing and reports it kept; a 500 is reported as before without the dialog; the
  question survives the page that asked it being unmounted);
  `agent-detail-version-conflict.test.tsx` (agent page asks, confirm sends the flag, cancel sends nothing). Each
  mutation-checked (flag for everyone; prompt not offered; refusal ignored on the agent page).
- **Loaded only while asking** (CI follow-up): mounting the dialog in `AppProviders` put it and the groups API into both
  apps' first load (Workforce 287 KB gz against its 280 KB budget) and made every Manager test that mocks
  `@eddi/app-kit/hooks/use-groups` fail on the missing `useResumeGroupDeleteEndingConversations`. The
  `EndMemberConversationsPromptSlot` (`components/groups/end-member-conversations-slot.tsx`) renders nothing until the
  store holds a question and then lazy-loads the dialog; the store module imports the groups API as types only and
  checks the error by shape. Workforce's first load is back to 273.5 KB gz; the behaviour is unchanged (ask first, end
  conversations only after confirm).

## 🔧 fix(configs): review round on the delete guards' reads, the agent cascade and the save checks (2026-12-05)

Repo: EDDI, branch `fix/config-validation-import-and-delete-guards`. CodeRabbit's review of `288b0232c8`.

- **Agent cascade keeps the in-use check for what it deletes** (`ResourceInUseGuard`, `RestAgentStore`). The cascade's
  workflow delete ran inside `callUnguarded`, and so did the nested delete of each configuration the workflow names: a
  configuration a deployed older version of another agent still used through an older workflow version was deleted.
  `callUnguarded` is replaced by `callInAgentCascade(agentId, …)`: the check runs for every delete in the scope and leaves
  out only the agent being deleted (its deployment records still say deployed while the cascade runs). A configuration it
  refuses is kept and counted in `X-Cascade-Skipped`.
- **Reads the guards act on come from the primary.** The deployment pins (`IDeploymentStore.readDeploymentInfosFromPrimary`,
  Mongo override, the default reads as before), the newest stored version a permanent delete checks up to
  (`HistorizedResourceStore.getNewestVersionIncludingDeleted` through `primaryReads()`), and the conditional end of a
  conversation (`IConversationMemoryStore.getStateAndPauseFromPrimary`, Mongo and Postgres: state and pause bookmark in
  one read). `endConversationUnlessAwaitingHuman` no longer takes two equal state reads for a pending approval: a pause
  bookmark returns "skipped", a missed write is retried against the new state. A newest-version lookup that fails answers
  `503 IN_USE_CHECK_FAILED` with `Retry-After` instead of a 500.
- **Agents store `workflows` canonically** (`AgentStore.canonicalizeWorkflowUris`, reusing
  `WorkflowStore.canonicalReference`): `…?version=1&extra=x` is stored as `…?version=1`, so the guard's exact-match lookup
  finds it. An entry already stored that way is found once the agent is saved again (known limit, documented).
- **API-agent sync rolls back on checked store exceptions**: the in-process REST beans rethrow `ResourceStoreException`,
  `ResourceModifiedException` and `ResourceNotFoundException`; `rewriteStored` wraps them so they reach the sync's
  compensation boundary and its usual failure answer.
- **LLM save checks**: `retry.maxAttempts < 1` is accepted (the runtime clamps it to one attempt). Parameter ranges are
  checked on what the request would carry: `ModelParameterCatalog.adapt` with `eddi.llm.parameter-catalog.drop-rejected`
  first, so `o3` with `temperature: 3` saves under the default (the parameter is dropped) and is refused with
  `drop-rejected=false`. The task's own parameters are checked only when the task model can be built (no cascade, or
  `enableInAgentMode: false`); each cascade step is checked with its merged parameters, so a task value every step
  overrides is accepted and one a step inherits is refused under the step's path. This settles the item deferred on
  2026-11-29; import and upgrade use the same validator. An inherited value is checked under the step's own model
  rules even when the task model is checked too: only one the task check already saw unchanged is not reported twice,
  so an `o3` task's `temperature: 3` (dropped for `o3`) is refused for a `gpt-4o` step that keeps it.
- **Workflow save checks**: a parser step's `config.uri` is checked when set (`InputParserTask.loadParserDocument` loads
  it); a property step's only when it starts with `eddi`, as `PropertySetterTask.configure` loads it (`"unused"` passes).
  A parser step's whitespace-only `config.uri` is refused (the loader hands it to `ResourceUris.require`, which throws
  at deploy); an empty one is still an inline parser.
- **Export**: an empty schedule selection reads no schedule; an agent, workflow, schedule or prompt snippet document
  that cannot be serialized answers `422` naming it, like an extension configuration.
- **Deployments**: a failure after the agent is published READY (the READY callback recording it, or the lint) is no
  longer counted in `eddi.deployment.failed`, does not mark the detached placeholder ERROR, and does not call the
  callback again with ERROR.
- **Manager**: changing agents on the agent page clears the delete dialog and its refusal, and a delete that finishes
  after the page moved on is ignored, so "End conversations and delete" can only follow a refusal for the agent on
  screen. Import (create and merge) shows the findings the `201` body lists (`X-Import-Warnings`) in the outcome step.
  The end-conversations question shows a contained notice with Dismiss and Reload when its dialog chunk cannot be loaded
  (plain `lazy`, not `lazyPage`: an automatic reload would drop the in-memory question unseen); two `groups.*` keys in
  all eleven locales. The group card's Delete item has a `data-testid`.
- **Docs**: [agent-sync-guide.md](../agent-sync-guide.md) (a missing secret is an import finding only; the import
  pre-scan's depth, and that a padded reference nested deeper is kept unreported),
  [deployment-management-of-agents.md](../deployment-management-of-agents.md#delete-guards-409)
  (cascade, primary reads, canonical agent references, the reload limit of the group question, and the known limit
  that a conversation admitted between the open-conversation count and the undeploy is cut off without the override).
- **Tests**: `LlmConfigSaveValidatorTest`, `ConversationServiceHitlCoverageTest`, `HistorizedResourceStoreTest`,
  `RestVersionInfoTest`, `ResourceInUseGuardTest`, `AgentStoreTest`, `ApiAgentSyncServiceTest`,
  `WorkflowConfigSaveValidatorTest`, `RestExportServiceExtendedBranchTest`, `RestExportServiceCleanupTest`,
  `AgentFactoryDeploymentFailureTest`; Manager `agent-detail-version-conflict.test.tsx`,
  `end-member-conversations-slot.test.tsx`, `import-agent-dialog.test.tsx`, `sync-outcomes.test.ts`. Behavioural tests
  mutation-checked.
