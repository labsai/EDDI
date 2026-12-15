## feat(documents): task file parts on group tasks (2026-12-04)

**Repo:** EDDI (`feat/doc-task-selectors`, into `integration/pdf-documents-wave3`). Work package WP-3.1 of the PDF documents plan; it builds on WP-2a.5a (selectors) and WP-2a.5b (the native slice and forwarder). WP-3.2 (`documentSplit`) creates such tasks automatically, one per chapter.

### What changed and why

A TASK_FORCE task could only hand its member the discussion's whole file set, on the member's first turn. It can now carry "pages 12–19 of the discussion's file", and the member executing it receives exactly that part.

- **`tasks[].attachments`** ([group-conversations.md](../group-conversations.md#task-file-parts-tasksattachments)): a list of `TaskAttachmentRef(attachmentIndex, unit, pages)` on `AgentGroupConfiguration.TaskDefinition`. A designer names a file by its 0-based position among the discussion's attachments; the configuration has no storage-reference field. Stored configurations without the key load with an empty list, and a task without parts serializes exactly as before (the key is omitted when empty).
- **Resolved when the task is created.** `TaskForceEngine.materializeConfiguredTasks` asks the new `TaskAttachmentResolver`, which turns each ref into an `AttachmentSelector` through `DocumentStructureService.resolve` under the group's split (the deployment default until WP-3.2 adds `documentSplit.split`), with the discussion's id as the authorizing conversation. The selectors — storage reference, authoritative pages, unit label and split hash — are stored on the new `SharedTaskList.TaskItem.attachments` component, so a restarted or resumed discussion sends the same pages. Every `TaskItem` transition carries them forward.
- **A task whose parts cannot be resolved is created FAILED, never assigned, and never run with the whole file:** index out of range, a hosted `url` attachment, a part of a non-PDF, an unknown unit, pages outside the document, a unit and pages that disagree, a file the discussion cannot read, more parts than `eddi.attachments.max-per-turn`, or no document service. The reason is the task's `verificationNote` and a system `ERROR` transcript entry.
- **The member turn.** A task with parts runs through the new `MemberTurnExecutor.executeTaskTurn`, which grants and injects exactly those parts (`GroupAttachmentBinder.grantAndInjectAttachments(gc, memberConvId, context, only)`) on that turn, first or not, and not the discussion-wide set — also in the fresh conversation that replaces an ended one. Each part travels with its pages, so a member whose agent splits the file differently still gets the task's pages. A part is injected only if the discussion itself can read the file. A nested `GROUP` member hands its sub-group the parts instead of the whole files. A task without parts takes exactly today's call. One consequence of "only those parts": a member whose **first** turn is a task with parts is never given the discussion-wide set, not even on a later turn for a task without parts (see What's next).
- **Idempotence of task creation is unchanged:** an EXECUTE phase materializes the configured tasks only while the task list is empty, so EXECUTE after PLAN never files them twice (now tested). A PLAN phase still files them each time it runs, which is what a continuation round (`continue_group_discussion`) relies on to run them again for its new question.
- **Save-time validation** in `AgentGroupStore`: index present and ≥ 0, `pages` written `first-last`, `unit` written `u3`/`u3.1`, and at most 20 parts per task (a save-time ceiling this package adds; the run-time cap stays `max-per-turn`).
- `AttachmentSelector.isWholeFile()` is `@JsonIgnore` now that a selector is persisted; `SelectorResolver.isUnitLabel` is new.

### Design decisions

- **A unit and pages given together must agree.** That cannot be checked at save time (no document yet), so it is checked when the task is created: the unit is resolved under the group's split and must cover exactly the named pages, or the task fails naming both.
- **More parts than `max-per-turn` fails the task** (naming both numbers) rather than the discussion, like every other part refusal; the run continues with the tasks that can run.
- **No schema-version bump.** An older pod resuming a document with task parts would drop them and run the task with the discussion's files on the member's first turn — files the member is entitled to read anyway. The field fails soft, like the teardown tombstones, so it does not earn a version bump that would make older pods refuse every newer discussion.
- **Whole-file refs are allowed for any stored file;** only a part requires a PDF.
- **Platform Operator, MCP, Manager: no change here.** The Manager's group editors spread the stored configuration, so a saved group keeps `tasks[].attachments`; its types, the document-split panel and the operator text come with WP-3.5. `operator-revision.json` is not bumped.

### What's next

WP-3.2 (`documentSplit`: one task per chapter, assignment, pre-flight estimate) creates these tasks from a document's structure. Open for WP-3.4's per-member "delivered to" tracking: a member whose first turn was a task with parts never receives the discussion-wide set afterwards.

```decision-log
| 2026-12-04 | A configured group task names a discussion file by its index (`tasks[].attachments[].attachmentIndex`), never by storage reference; parts are resolved to pages when the task is created and stored on the task item | WP-3.1 task file parts | A `storageRef` field in the group configuration; resolving the unit on each member turn |
```

## Review fixes: tasks never run on a subset of their parts (2026-12-15)

- A task turn now fails (and its dependents wait) when any selected file part could not be given to the member, instead of running on the parts that were delivered (`GroupAttachmentBinder` reports how many were left out).
- A task attachment that is itself a part handed down by a parent keeps those pages when the child names no part, and a child's explicit pages or unit must lie inside them (`TaskAttachmentResolver`).
- A GROUP member given a task's file parts now fails the task, before the nested group runs, when the nested group could not take every part (`GroupConversationService.requireEveryPartDelivered`); the nested group no longer runs on a subset.
- Stored task selectors are rechecked against the current `eddi.attachments.max-per-turn` before delivery: a task with more parts than the cap now allows is delivered none and fails.
- A discussion whose tasks name files by position is now failed before it runs when a submitted attachment could not be stored, instead of shifting every later file one position earlier (`GroupConversationService.requireSubmittedFilesStored`).
