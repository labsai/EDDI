## Follow-ups to merged security and GDPR fixes: credentials, OpenAPI references, cluster signing, tool results, sync bounds, erasure records, httpcall tool arguments (2026-12-08)

**Repo / branch:** EDDI, `fix/review-followups-security`

Fixes for defects left in pull requests that were already merged (#1392, #1393, #1396, #1405, #1409, #1434, #1491, #1529,
#1540). Each paragraph says what failed and what changed.

### Credentials

- **A hidden LLM key is judged on the cascade steps that inherit it.** A `modelCascade` step of the task's own provider is
  built from the task's `parameters` with its own merged over them. The destination check of JSON Patch and of the
  upgrade/sync restore compared only the objects enclosing the credential, so a non-admin patch (or an upgrade ZIP) that
  added a step with its own `baseUrl` kept the task's hidden `apiKey` and the next turn sent it there; a changed task
  `baseUrl` reached a step's hidden key the same way. Both paths now compare the model each step really builds
  (`CredentialDestinations.cascadeStepModel` / `changedCascadeDestination`). A step whose `type` literally names another
  provider inherits no credential at run time (`CascadeCredentialPolicy`) and is not held to the task's key; a `type` that is
  still a variable or template may resolve to the task's provider and is judged as inheriting. Only a step that inherited
  the key authorises the destinations it reached. See [security.md](../security.md).
- **Agent and group label maps are no longer redacted by key name.** An agent's `hitlConfig.review.reasonCodes` and
  `capabilities[].attributes`, and a group's review `reasonCodes` and `phaseCategories`, are keyed by names the designer
  chooses. A reason code such as `LEAKED_SECRET` came back to non-admins as the redaction marker, and every editor save of
  that agent or group was then refused. Both stores skip these paths (`NOT_CONFIGURATION`), as does the upgrade preview.

### OpenAPI import

- **A `$ref` on another origin must be public.** With `eddi.security.ssrf-protection.enabled=false` (the shipped default) a
  third-party spec imported by URL could name `http://127.0.0.1:8500/…` or `http://10.0.0.12/…` in a `$ref`, and EDDI
  fetched it and inlined it into the generated tool definitions. A reference that a document on another origin names must
  now be a public address, an `allowed-hosts` entry or this deployment, whatever the switch says
  (`OutboundTargetPolicy.validatePublisherChosenUrl`). One on the same origin as its document keeps the deployment's
  policy only when that document is itself on an internal address, so a multi-file spec on an internal host still
  resolves; a public document's same-origin reference is checked like any other, since the origin is compared by host
  name and that name can resolve to a private address by the time the reference is fetched. Every reference is judged
  again after its fetch, redirected or not, at the URL its content was read from, before anything of it is used. The
  spec's own URL and the redirect hops in between follow the deployment's policy: set
  `eddi.security.ssrf-protection.enabled=true` to hold them to public addresses as well.

### HITL

- **The pre-send decision guard judges the path only, and where it ends.** It matched `agents/…/resume` and
  `groups/…/conversations/…/approve|human-input` anywhere in an approved outgoing URI, host included, so a call a human had
  approved to `http://agents/api/jobs/7/resume` or `…/agents/42/resume/now` was refused as a decision-endpoint write. The
  scheme and host are no longer read, and the decision segment must end the path (or precede a final `/stream`). Two
  spellings keep the wider reading because the path the server routes is not the one written: a path with a `.` or `..`
  segment, and a decision segment with matrix parameters. Both entry points share the rule
  (`AgentOriginatedRequests.pathNamesDecision`).
- **A schedule an administrator created starts continuation chains that run.** The fire's turn has no caller, so its chain
  was booked as an ordinary one and its first continuation was re-checked against the user the schedule runs as
  (`system:scheduler`, or the configured `userId`): on an agent that user may not use, the chain stopped with
  `access_revoked` while the schedule itself went on firing there. Such a fire now books its chain as an administrator's
  (`bookedByAdmin`), on the same `creatorAdmin` snapshot the schedule's own fire-time check admits it by. A schedule
  anybody else created is unchanged and stays re-checked against the conversation's owner. The crash-recovery outbox
  record of such a turn says `admin`, so a continuation the recovery sweep arms keeps the booking (pinned by a test).
  Not covered: a continuation that the `CONVERSATION_START` turn of a conversation the fire starts books itself. See
  [long-jobs.md](../long-jobs.md) and [scheduling.md](../scheduling.md).

### Cluster signing

- **Events cannot starve RPCs of nonce capacity.** One nonce cache serves events (remembered for about an hour) and RPCs
  (60 seconds), so a steady stream of cache-evict events could fill it and leave an admin drain or a GDPR stop refused with
  `NONCE_CAPACITY`. Events may fill nine tenths of `eddi.cluster.signing.max-remembered-nonces`; the rest is kept for RPCs.
- **A restarted node refuses messages signed before it started.** Its remembered nonces died with the restart, so a
  captured event was accepted again for the rest of its window. A message signed more than
  `eddi.cluster.signing.max-age` before the process started is now refused as expired. A starting node subscribes to
  events from then on and loads its state from the database, so it needs none of them. A peer whose clock is further
  behind than that allowance has its events refused by a fresh node until its clock catches up, as its RPCs already are.
  See [clustering.md](../clustering.md).

### Tool results and caches

- **A tool result's closing line carries an id.** `mark()` closed every tool result on the fixed `[end of tool result]`,
  so a fetched page or an MCP answer that spelled the delimiter with a double space or a line break could end the data
  block for the model. Header and closing line now carry a 12-hex id, as a retrieved-context block does.
- **Block ids are keyed hashes, stable for the same text.** The id is the first 6 bytes of an HMAC-SHA256 of the block's
  labels and text under a key drawn at random once per process. A document cannot know it, and the same block gets the
  same id on every turn: the random id drawn per call changed the system message on every turn for an agent with a
  rolling conversation summary, which defeated provider prompt-prefix caching.
- **The paginated tool responses are bounded by characters.** That cache holds whole oversized tool responses (up to
  500,000 characters each) and was bounded only by its 1,000 entries. It now has the tool-result cache's character bound
  (`eddi.tools.cache.max-total-chars`).

### Sync

- **One sync reads its source for at most ten minutes.** How long a sync or sync preview ran was the source's to decide (up
  to 10,000 reads of up to 30 seconds each), and it holds one of the node's four import slots all the while, so four slow
  sources denied every import, preview and remote listing on the node. `eddi.backup.sync.max-duration` (default `PT10M`)
  is a deadline from when the sync starts: past it no further request is sent, a request in flight is cut off at it, and
  the sync fails with `502`. A batch preview shares it across its mappings, like the byte budget.
- **The default byte budget follows the heap.** `eddi.backup.sync.max-total-response-bytes` defaulted to 256 MiB whatever
  the heap. Unset, it is now the lower of 256 MiB and 1/32 of the maximum heap, never below 16 MiB. A configured value is
  used as it is. See [agent-sync-guide.md](../agent-sync-guide.md) and
  [configuration-reference.md](../configuration-reference.md).

### GDPR

- **The erased-subject record is written once more after the participants.** Its cut-off was taken before they
  pseudonymise the stored rows, so a decision stamped in between was pseudonymised in the store but not covered by the
  record, and a rebuild stored the raw id again.
- **People erased before the record existed are found through the audit ledger.** Every erasure wrote a `GDPR_ERASURE`
  compliance entry under the person's pseudonym. When `gdpr_erased_subjects` has no row for an identity, the ledger is
  searched under the pseudonyms an erasure can have used (`AuditLedgerService.lastRecordedErasure`) and the time found is
  recorded, so the first approval-analytics backfill or rebuild after an upgrade no longer stores the raw id of a decider
  erased earlier. That the ledger has no entry is remembered per node for ten minutes. Keep a rotated audit signing key
  in `eddi.audit.hmac-previous-keys`: a rebuild covers the decisions it writes, not rows already stored, so completing
  one is not a reason to retire a key; erase such a person again to scrub rows an earlier rebuild already settled.
- **A tie-break decider's name is masked in the export.** `No decision from <name> …` and the prefix of
  `Tie broken by <name>: …` were exported verbatim with the speaker masked beside them. Both texts are now built and
  masked from one definition (`HumanTieBreakNotes`); the choice and the rationale are what the person wrote and stay. An
  unanswered tie-break also counts as evidence that its speaker is a person.
- **The subject's own review edit is theirs.** A synthesis edit is written under `hitl:<reviewer>`, which no rule
  recognised, so the subject's own edit was exported as another person's.
- **Docs: where the skipped address comes from.** The procedure for `unverifiedDirectoryEmail` said to look the address up
  in the user directory, which the same erasure had just deleted. It now says to export first (the export raises the same
  notice without erasing) or to take the address from the identity provider. See
  [gdpr-compliance.md](../gdpr-compliance.md).

### httpcall tool arguments

- **Computed text is judged by its position.** The structure check refused legitimate calls whose text differs between
  its two renders although no argument left its place: a body with `{json:serialize(encoder:base64Url(…))}` for any
  message containing a comma, colon or line break, and every body with `"{uuidUtils:generateUUID()}"`. The inert render
  now marks a lone `json:serialize` outside a string and a helper call inside one; the check reads the first as one JSON
  value and the second as one string leaf. Text that leaves its slot or its string still changes the tree and is refused.
- **A model-chosen argument name cannot redirect an author expression.** On an untyped call a key such as
  `properties.userId` was matched whole against the author's own `{properties.userId}` and rewritten to a read of an entry
  the model could supply as a second argument. A non-plain name is matched as an expression root only when Qute reads it
  as one identifier, and keys spelled like the guard's own bindings (`eddiJsonVal_…`, `eddiJsonRaw_…`) are dropped at the
  merge and never bound in a guarded render.
- **Smaller ones.** The unescaped-splice warning stays for `{userInput}` even when the call declares it (an LLM task's
  httpCall RAG binds it raw). A JSON `Content-Type` among the call's headers guards the body like `contentType` does. The
  refusal metric is counted once per refused call, where the refusal becomes the tool's answer, not at every render. See
  [httpcalls.md](../httpcalls.md).

### Organisation binding (follow-ups to #1529)

- **The branded MCP `serverInfo` is read under the request's org.** `BrandedMcpServerInfo`, the MCP `InitialResponseInfo`
  hook that reads the stored brand on every `initialize`, ran outside any `@OrgBound` method and read the brand with no
  org bound. It now reads it under `OrgRequest.callBound`; an org that cannot be resolved keeps the default server name,
  as any other failure there already did, and the brand is not read.
- **The entry-point guard covers the MCP hook interfaces.** `OrgEntryPointBindingTest` now also matches classes that
  implement `InitialResponseInfo` or `ToolFilter`, so a new hook must bind the org or carry a marker. `McpToolFilter` is
  `@OrgNeutral` (a fixed whitelist of tool names).
- **The "no org" debug line of `DocumentDescriptorFilter` sanitizes the request path** (CWE-117).

### Organisation hand-offs (follow-ups to #1540)

- **RAG ingestion carries the org to its thread.** `RagIngestionService.ingest` started its virtual thread with
  `Thread.startVirtualThread`, which the hand-off ratchet did not match, so the ingestion wrote the knowledge base's stores
  with no org bound. The thread's body now runs under `OrgPropagation.wrap`; a test shows the request's org on that thread.
- **The hand-off ratchet sees virtual threads and timeouts.** `OrgHandOffGuardTest` now also matches
  `Thread.startVirtualThread`, `Thread.ofPlatform`, `orTimeout`, `completeOnTimeout` and `delayedExecutor`. Two classes it
  newly sees are pinned in `NOT_YET_PROPAGATING` and not changed: `DeploymentListener` (a timeout that removes its own map
  entry) and `TurnIdempotencyService` (a timeout-driven continuation), the second to be decided in the package that gives
  the idempotency store an org. The other classes the wider pattern matches were already on the list.
- **Still open, written into the test's Javadoc:** `ClusterConversationCoordinator`'s dead-letter forwarder (periodic pass,
  reconnect callback, retry scheduler) runs `forwardLocalDeadLetters()` unbound on the NATS scheduler, while the class
  counts as propagating for its turn path. It needs platform scope for the job and a per-entry org bind once dead letters
  carry their org (organizations package 5b).

### Review follow-ups (2026-12-13)

- **An erasure lookup that hits its scan bound is unknown, not "never erased".** `AuditLedgerService.lastRecordedErasure`
  now throws when every page up to the bound was full, instead of answering "none", which `ErasedSubjects` would cache.
- **A genuine event refused as expired resyncs.** `JetStreamEventBus` treats an authenticated `EXPIRED` refusal (signed
  before this node started, or older than the window) like a nonce-capacity one: one rate-limited local resync, never one
  flush per replayed copy.
- **A failed final erased-subject record keeps the user directory.** Step 8b is written ahead of the `LAST` participants, so
  its failure keeps them and a retry still finds the account instead of reading the id as an email address.
- **OpenAPI `$ref` redirect hops are judged before they are requested**, against the publisher-reference rule, and the
  same-origin exemption rests on the classification recorded when the referring document was fetched
  (`FetchedSpec.internal`), not on a fresh DNS lookup.
- **An administrator schedule's startup turn books as the administrator's.** `IConversationService.startConversation`
  takes the schedule authority as a parameter, so a continuation `CONVERSATION_START` arms is not re-checked against the user
  the schedule runs as. An edit of an administrator-created schedule by a non-administrator that changes its agent or message
  drops its `creatorAdmin`.
- **A serialised argument used as a JSON object key** (`{json:serialize(key)}:`) is accepted by the structural check.

### Upgrade notes

- A sync that reads its source for more than ten minutes now fails; raise `eddi.backup.sync.max-duration` for a very
  large agent over a slow link.
- On a heap under 8 GiB the default sync byte budget is smaller than 256 MiB; set
  `eddi.backup.sync.max-total-response-bytes` to keep a fixed one.
- Tool results in new turns carry an id in their header and closing line. Nothing parses that text.
- In a signed cluster, keep node clocks within `eddi.cluster.signing.max-age` of each other (NTP), as RPCs already
  required.

**Verification:** unit tests for each change; the repo-wide documentation, import and changelog guard tests pass. Container integration
tests were not run.
