## `delegate_to_group`: a member agent starts another group's discussion, with files (2026-12-17)

**Repo:** EDDI · **Branch:** `feat/delegate-to-group` → `main` · PDF-documents plan WP-7.5 (design D§10 "Starting it", D§21 Q1)

### What changed

- New LLM tool `delegateToGroup(groupId, instruction)` (whitelist slug `delegate_to_group`, approval source
  `dynamic`): `DelegateToGroupTool`, plus `DelegateToGroupAndFilesTool` with a third, optional `attachments`
  argument. `DynamicAgentToolsProvider` assembles exactly one of the two, mirroring `converseWithAgent` (WP-1.2).
- New field `AgentGroupConfiguration.DynamicAgentConfig.allowedGroupTargets` (`null` default). `null` or empty means
  **no** group, so the tool is absent; at most 50 entries and no blank id, checked at save (`AgentGroupStore`). A
  stored group without the field loads unchanged on MongoDB and PostgreSQL (one document model for both).
- `GroupDiscussionLauncher` (narrow seam) is wired in `AgentOrchestrator` from `GroupConversationService` through an
  `Instance`; it runs the existing `discuss(…, attachmentSourceConversationId)` overload with the tool's bound
  conversation as the trusted source, carrying the caller identity and the turn-origin taint onto the worker thread.
  `GroupConversationService.maxDepth()` exposes `eddi.groups.max-depth`.
- `AttachmentShareService.vet` runs every check of `share` without granting (the group conversation does not exist
  until the start creates it and grants what it takes), and `recordDelivered` counts, meters and audits what the
  start took. `AttachmentShareBinding.vetForGroup` / `recordGroupDelivered` wrap them. New `ShareReason.GROUP_DELEGATION`
  (metric tag `group_delegation`).
- Docs: new section in [`docs/group-conversations.md`](../group-conversations.md#delegating-to-a-group-delegate_to_group)
  (appended, existing text untouched), a row in [`docs/langchain.md`](../langchain.md)'s availability table, the new
  path tag in [`docs/attachments-guide.md`](../attachments-guide.md) and [`docs/metrics.md`](../metrics.md).

### Design decisions

- **Only under a group policy.** `DynamicAgentConfig` lives on the group, and a standalone conversation gets the
  permissive default, whose `allowedGroupTargets` is empty — so a standalone agent never gets the tool. Giving the
  default a list would hand an unconfigurable capability to every standalone agent. Whether a standalone agent should
  reach it (the user-driven use case of Q1) is an open question for the owner.
- **"Not offered inside a member turn unless nested groups are allowed there"** is read as depth headroom: the tool is
  assembled only when `context:groupDepth` is readable (exact-key read, current step then earlier steps) and one more
  level fits `eddi.groups.max-depth`. No separate nested-groups flag exists.
- **Guards in order:** enabled and `allowDelegation` (a group that switched delegation off gets neither delegation
  tool) → allow-list (exact match; empty refuses) → not the turn's own group → USE check on the
  group as the bound user (the same `principalMayUse` predicate `converseWithAgent` uses: own, directly shared and
  published groups; a team share does not count) → depth →
  `maxDelegationsPerTask` (counted together with `converseWithAgent`) → files → start.
- **Files: names only (I1).** Names are resolved against the conversation's own listing and vetted under the
  delegation share policy (withheld, `maxFilesPerShare`, `maxSharesPerTurn`, `maxDepth`, MIME, part resolution);
  only vetted references go to the start, whose binder checks again that the source can read them. The result
  compares what the discussion holds with what was handed and names anything it did not take.
- **Cost:** the discussion's own `protocol.maxCostPerDiscussion` and, when the target group has a `teamBudget`, that
  team's admission, ceiling and charging; the caller's ceiling is not handed down and the
  spend is not charged back to the caller (plan: "cost ceiling is the group's own"). Unlike a GROUP member's nested discussion,
  the calling discussion's remaining budget, turn limit and cancel are not inherited either.
- **Timeout:** the tool waits `delegationTimeoutSeconds`, cut to end before the task's tool execution timeout (5 s
  margin, at most half), then answers with the `groupConversationId` and `IN_PROGRESS`; the discussion keeps
  running (no tool fetches the late answer; REST/MCP do). The wait runs inside the member's own turn, so
  `delegationTimeoutSeconds` must stay below the calling group's `protocol.agentTimeoutSeconds` (180 s default) —
  documented, not enforced. Paused, failed, rejected and cancelled discussions are reported as statuses, never as
  answers.

- **Review follow-ups:** the discussion's worker thread is wrapped with `OrgPropagation` so the turn's org binding
  survives the hand-off (`OrgHandOffGuardTest`). A discussion that fails after its start event now returns its
  `groupConversationId` with status `FAILED` and no longer says no file was handed on.
- **Team budget:** a delegated discussion (`GroupConversation.delegated`, set by the new
  `GroupConversationService.discussDelegated`) is admitted against, capped by and charged to its target team like a
  root discussion; a refusal comes back to the tool as text. A GROUP member's nested discussion stays uncharged inside
  its parent. Known limit, tracked as a follow-up: the source's attachment share depth is not carried to the receiving
  members.

### What's next

- Platform Operator: no prompt or allow-list change in this PR (the operator text for phase 7 is a later WP).
- Manager/Workforce: an editor for `allowedGroupTargets` (the Workforce settings editor already preserves unknown
  `dynamicAgents` keys on save).

**Schema:** `GroupConversation.CURRENT_SCHEMA_VERSION` is now 8 (identity hop from 7) because `delegated` is resume-consumed: a pod that predates it now refuses such a document instead of re-saving it without the flag and dropping the team-budget charge.

**File hop limit across groups:** `delegate_to_group` now hands the consumed share depth and the inherited `maxDepth` ceiling to the discussion (`GroupConversation.inheritedShareDepth` / `inheritedShareDepthMax`, part of schema 8); every member turn, and those of its sub-groups, carries them in `attachmentShareDepth` / `attachmentShareDepthMax`, so `documents.sharing.maxDepth` holds across group hops as it does for `converse_with_agent`. Replaces the earlier documented-limit wording.

**Instruction size:** `delegate_to_group` refuses an instruction over the same question limit REST and MCP apply (`IRestGroupConversation.MAX_QUESTION_CHARS`, 50,000 characters) before anything is stored or started.
