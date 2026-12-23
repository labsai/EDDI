## ✨ feat(manager): forms for agent settings that needed raw JSON (2026-12-23)

**Repo:** EDDI (`feat/agent-settings-ui`)

### What changed and why

Several fields of the agent document had no form in the Manager, so they could only be set by editing JSON. They now have one, on the agent detail page, with the checks the server makes on save.

- **Conversation outcomes** (`healthConfig`, new section): what the agent's actions mean, whether a quiet ending counts as resolved, the self-report tool, business references and event types, hashing of references, and the inactivity window per origin. The actions that end most conversations and are not mapped yet can be added in one click. The Health panel's *Map outcomes* dialog now leads to this section (`#outcomes`) instead of describing the JSON.
- **Review and oversight** (`hitlConfig.review` and `hitlConfig.oversight`, new section): whether reviewers may correct an answer, whether corrections pass the output guardrails, the agent's own reason codes, spot checks of ungated tool calls, and the conditions under which a category earns autonomy. The tool calls the agent gates today are offered as categories. The Oversight page's empty states name this section instead of the JSON path.

### Design decisions

- `lib/health-config.ts` mirrors `HealthConfigValidator`, including its list of names that look like personal data. A name typed into an add box and refused blocks the save, because a save would otherwise drop it without a word.
- A newly added action has no outcome until one is chosen; a newly added event type starts as *Count only*, which decides nothing.
- `review` and `oversight` share `hitlConfig` with the pause settings. Switching **Human-in-the-Loop** off used to delete the whole object; it now keeps these two.
- `lib/hitl-oversight-config.ts` mirrors `HitlReviewConfigValidation` and `OversightConfigValidation`. Shares are entered as percentages, durations as a number and a unit. Switching a block off and on again before saving restores it.
- Every section keeps fields it does not know.

**Files:** [`health-config-section.tsx`](../../ui/manager/src/components/editors/health-config-section.tsx), [`outcome-mapping-editor.tsx`](../../ui/manager/src/components/editors/outcome-mapping-editor.tsx), [`settings-fields.tsx`](../../ui/manager/src/components/editors/settings-fields.tsx), [`hitl-oversight-section.tsx`](../../ui/manager/src/components/editors/hitl-oversight-section.tsx), [`hitl-oversight-fields.tsx`](../../ui/manager/src/components/editors/hitl-oversight-fields.tsx), [`hitl-oversight-config.ts`](../../ui/manager/src/lib/hitl-oversight-config.ts), [`health-config.ts`](../../ui/manager/src/lib/health-config.ts), [`agent-detail.tsx`](../../ui/manager/src/pages/agent-detail.tsx)
