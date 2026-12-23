## ✨ feat(manager): forms for agent settings that needed raw JSON (2026-12-23)

**Repo:** EDDI (`feat/agent-settings-ui`)

### What changed and why

Several fields of the agent document had no form in the Manager, so they could only be set by editing JSON. They now have one, on the agent detail page, with the checks the server makes on save.

- **Conversation outcomes** (`healthConfig`, new section): what the agent's actions mean, whether a quiet ending counts as resolved, the self-report tool, business references and event types, hashing of references, and the inactivity window per origin. The actions that end most conversations and are not mapped yet can be added in one click. The Health panel's *Map outcomes* dialog now leads to this section (`#outcomes`) instead of describing the JSON.
- **Review and oversight** (`hitlConfig.review` and `hitlConfig.oversight`, new section): whether reviewers may correct an answer, whether corrections pass the output guardrails, the agent's own reason codes, spot checks of ungated tool calls, and the conditions under which a category earns autonomy. The tool calls the agent gates today are offered as categories. The Oversight page's empty states name this section instead of the JSON path.
- **User Memory** (extended): who may see what the model remembers, which categories it may write, replacing global keys, how Dream treats contradictions, its summaries (grouping, sizes, source check, what a failed check does), the API key and model parameters Dream needs, prices for the cost limit, cross-agent maintenance and the instructions. The settings now also show for an agent without memory tools, because they apply to its long-term properties.
- **Response time and disconnects** (`turnDeadlineMs`, `turnDeadlineReserveMs`, `streamingClientDisconnect`, new section): the longest time for one answer, the part kept for the fallback answer, and whether a streamed answer is finished or discarded when the person leaves. The server refuses no value here, so the form warns where one has no effect or leaves the model no time.

### Design decisions

- `lib/health-config.ts` mirrors `HealthConfigValidator`, including its list of names that look like personal data. A name typed into an add box and refused blocks the save, because a save would otherwise drop it without a word.
- A newly added action has no outcome until one is chosen; a newly added event type starts as *Count only*, which decides nothing.
- `review` and `oversight` share `hitlConfig` with the pause settings. Switching **Human-in-the-Loop** off used to delete the whole object; it now keeps these two. The defaults the server adds to a stored `hitlConfig` (`timeoutPolicy`, `onRejection`) no longer count as pause settings next to them, or the switch would turn itself on for an agent that only has spot checks.
- `lib/hitl-oversight-config.ts` mirrors `HitlReviewConfigValidation` and `OversightConfigValidation`. Shares are entered as percentages, durations as a number and a unit. Switching a block off and on again before saving restores it.
- The Dream model field showed `claude-sonnet-5-5` as the default while the backend uses `claude-sonnet-4-6`; it now shows the backend's. `dream.schedule` is only a note to the engine, and the form says so.
- Every section keeps fields it does not know.

**Files:** [`health-config-section.tsx`](../../ui/manager/src/components/editors/health-config-section.tsx), [`outcome-mapping-editor.tsx`](../../ui/manager/src/components/editors/outcome-mapping-editor.tsx), [`settings-fields.tsx`](../../ui/manager/src/components/editors/settings-fields.tsx), [`hitl-oversight-section.tsx`](../../ui/manager/src/components/editors/hitl-oversight-section.tsx), [`hitl-oversight-fields.tsx`](../../ui/manager/src/components/editors/hitl-oversight-fields.tsx), [`hitl-oversight-config.ts`](../../ui/manager/src/lib/hitl-oversight-config.ts), [`user-memory-fields.tsx`](../../ui/manager/src/components/editors/user-memory-fields.tsx), [`turn-behaviour-section.tsx`](../../ui/manager/src/components/editors/turn-behaviour-section.tsx), [`health-config.ts`](../../ui/manager/src/lib/health-config.ts), [`agent-detail.tsx`](../../ui/manager/src/pages/agent-detail.tsx)

### Review fixes

- **A refused save no longer carries old Human-in-the-Loop settings over newer ones.** After the version check refuses a save, `hitlConfig` is now merged field by field: what you changed goes over the newest version, everything else comes from it. A field both sides changed is shown with both values, and Save waits for a choice. Before, a change to the review settings took the whole old block with it, including a tool-approval policy somebody had restored meanwhile. Other sections are carried over as before.
- **The autonomy texts say what a flagged spot check does.** Flags count towards the configured number (0 = never); one for a serious reason suspends at once; only categories the policy lists are affected.
- **Switching Human-in-the-Loop on next to review or oversight settings** now says that all-default values are not stored separately, so the switch reads off after a reload.
- A typed but not added outcome counts as an unsaved change; Discard and switching agents also reset User Memory; zero cooldowns are accepted in every spelling the server accepts; the built-in reason codes are translated; Dream entry counts must be whole numbers.
- **A version somebody else saves no longer gets overwritten by an open draft.** A background refetch moved the page to that version while the edits still sat on the old document, so Save wrote it over theirs without a refusal. With unsaved changes the page now stays on the version the edits were made on, and Save goes through the refusal and merge above; an edit undone by hand leaves no draft behind.
