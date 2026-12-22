## MCP error answers, documentSplit refusals, channel router refresh, erased owners on descriptors (2026-12-19)

**Repo:** EDDI · **Branch:** `fix/mcp-and-refusal-answers`

Fixes from the pre-release live test (rt681), each replayed before and after on MongoDB and PostgreSQL.

- **An MCP server's own error reaches the model** (llm F1). A tool result with `isError: true` arrives as
  langchain4j's `McpApplicationErrorException`, which `ToolExecutionService.describeFailure` did not know, so
  the model was told "failed with an internal error … Do not retry it" and every refusal was logged at ERROR
  with a stack trace. The server's text is now returned as `Error: the MCP tool '<name>' reported: <text>`,
  capped at 2,000 characters and stripped of control characters, logged at DEBUG; the tool loop redacts,
  screens and wraps it in the provenance envelope like any result. A JSON-RPC protocol error stays generic.
  The generic branch was written for unexpected EDDI-side exceptions (changelog 2026-10-02) and #1488/#1491
  concerned EDDI's own MCP server, so withholding the remote text was not a decision. `docs/mcp-client.md`,
  `docs/langchain.md`.
- **`get_agent` answers an unknown id with `NOT_FOUND`** (llm F2): "Agent not found: <id>", no ERROR trace.
  The store's `ResourceNotFoundException` reaches the tool wrapped in `ArcUndeclaredThrowableException`;
  `McpToolUtils.isNotFound` walks the cause chain.
- **`discover-tools` returns each tool's argument schema** (llm F3) instead of `{}`: `JsonObjectSchema` has
  no bean getters, so it is converted with `JsonSchemaElementUtils.toMap`.
- **The invalid `eddi.tools.websearch.price-per-call` WARN is logged at startup** (llm F5), from a
  `StartupEvent` observer of `ToolCostTracker`, as `docs/configuration-reference.md` already said; the lazily
  run `@PostConstruct` no longer logs it.
- **A documentSplit cost refusal is a 409 with both amounts and the discussion id** (library F4). New
  `IGroupConversationService.DiscussionRefusedException` (a `GroupExecutionException`, so callers that do not
  know it behave as before), thrown by `DocumentSplitSource.refuseOverCeiling`. `GroupConversationService`
  logs it at INFO, streams its text as `group_error`, and rethrows it — only for its own refusal: a nested child's refusal reaching a parent is wrapped as before, so the parent never names the child; REST answers 409 text with `Location`,
  MCP `discuss_with_group` `errorCode: CONFLICT` with `details.groupConversationId`. Only the cost refusal is
  typed: the other "Document split refused" texts name members and stay as they were. Scope: the start of a
  discussion (`POST /groups/{id}/conversations`, its stream, `discuss_with_group`); a refusal on `approve`
  still maps as an execution failure (`continue` is typed too, see the review follow-ups below). The Slack and Discord group listeners do not post
  the error text.
  `docs/group-conversations.md`.
- **A channel integration save signals the router** (channels L2; best effort, see the review follow-up below). `ChannelIntegrationStore` fires
  `ChannelIntegrationsChanged` after every create, update, delete and permanent delete — every writer goes
  through it, REST via `RestVersionInfo`, MCP via the REST store, the connector migration directly — and `ChannelTargetRouter` marks its maps stale under the same lock and generation counter as
  the vault-secret invalidation. Other cluster replicas still pick a change up within their 60 s refresh;
  `docs/slack-integration.md` says so.
- **GDPR erasure pseudonymises the erased person on configuration descriptors** (security F5, decided by the
  owner). New participant `configurationOwnership` (`ConfigurationOwnershipGdprParticipant`): every
  descriptor row — current, history and soft-deleted, MongoDB `descriptors`/`descriptors.history`,
  PostgreSQL `resources`/`resources_history` — that names the person as `ownerId`, personal `spaceId`, grant
  subject or `grantedBy` gets the change log's keyed pseudonym, and `accessIndex` is rebuilt. Rows are
  rewritten in place through the new `DescriptorStore.rewriteMatching` (no version, no change-log row; a
  history row keeps its deleted flag). Administrators keep full access. Grant parties (`grants[].subject`,
  `grantedBy`) are included so that no row names the person; the owner's decision named owner, space and
  index. `docs/gdpr-compliance.md`.

**Not done.** Discord L1 (an outdated card's wording) waits for #1714, which touches the same handler and was
still open. The Platform Operator prompt was not changed for the erasure pseudonym: the prompt is within 50
characters of its cost budget, and the explanation is on `docs/gdpr-compliance.md`.

**Tests.** `ToolExecutionServiceMcpErrorTest`, `McpConversationToolsExtendedTest` (2 new),
`RestMcpCallsStoreTest.toolParametersKeepTheirSchema` (asserts the Jackson-serialised body),
`ToolCostTrackerStartupWarningTest`, `RestGroupConversationTest.discussionRefused_isConflictWithIdAndNumbers`,
`McpGroupToolsTest.discussWithGroup_discussionRefused_isConflictWithTheId`,
`TaskForceEngineDocumentSplitTest.alreadySpent_counts` (asserts the type), `ChannelTargetRouterRefreshTest`
(new case), `ChannelIntegrationStoreChangeEventTest`, `ConfigurationOwnershipGdprParticipantTest`, and
`ConfigurationOwnershipErasureParityTest` against real MongoDB and PostgreSQL containers (current, history,
team-space and soft-deleted rows; a raw scan finds no row naming the person). With every fix disabled at
once (one mutant per fix, 11 together) each of these tests fails. The streaming branch in
`GroupConversationService` is covered by the live replay only.

**Review follow-ups (same branch).**
- The server's `isError` text is redacted (`SecretRedactionFilter.redact`) before the 2,000-character cap:
  capped first, a credential the cut went through could be too short for the tool loop's shape rules, and
  its first part reached the provider. `ToolLoopRunnerMcpErrorResultTest` runs a remote error through the
  real tool loop (redacted, screened, enveloped).
- The refusal text no longer says "recorded as FAILED": a continuation or HITL resume whose earlier round
  answered is stored COMPLETED. It names the discussion ("See group conversation <id>.").
- `DescriptorStore.rewriteMatching` repeats its current-and-history round until one rewrites nothing, so a
  version saved meanwhile by anyone (an edit carries the owner over) is rewritten too; after five rounds
  that still found work it fails, and the erasure step reports itself incomplete.
  `DescriptorStoreRewriteMatchingTest`.
- A continuation whose PLAN phase refuses on the cumulative cost (`DiscussionRefusedException`) is answered
  like `discuss`: REST `continue` returns 409 with the amounts and `Location` (it returned 502), and
  `continue_group_discussion` returns `CONFLICT` with `groupConversationId` (it returned `INTERNAL`). The
  document states that this covers the discussion's own refusal only, not a nested child's.
- Erasure's descriptor rewrite replaces a row, current or history, only while the stored content is still what
  it read (`IResourceStorage.replaceIfUnchanged` / `replaceHistoryIfUnchanged`; whole-document comparison on
  MongoDB, `jsonb` equality on PostgreSQL). A version or `lastModifiedOn` check did not do: two erasures of
  different people named on one descriptor change neither, so the second write restored the first person's
  identifiers. A row that changed is re-read and rewritten in the next round. A share revoked between read and
  write is covered the same way. The pass does not lock out writers: a
  versioned save, delete, rename or share that read a row before the rewrite and lands after the pass's last
  look-up still carries the name (versioned writes check the version only, and the content comes from the
  caller's earlier read, so a compare at the archive step would not close it). `docs/gdpr-compliance.md` says
  so; #1736 tracks the writers.
- The router signal after a channel integration save is documented as best effort: a lookup between the
  resource write and the descriptor write can still serve the previous settings until the next refresh
  (60 s). `docs/slack-integration.md` says so.
