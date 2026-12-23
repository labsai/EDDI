## ✨ feat(manager): forms for agent settings that needed raw JSON (2026-12-23)

**Repo:** EDDI (`feat/agent-settings-ui`)

### What changed and why

Several fields of the agent document had no form in the Manager, so they could only be set by editing JSON. They now have one, on the agent detail page, with the checks the server makes on save.

- **Conversation outcomes** (`healthConfig`, new section): what the agent's actions mean, whether a quiet ending counts as resolved, the self-report tool, business references and event types, hashing of references, and the inactivity window per origin. The actions that end most conversations and are not mapped yet can be added in one click. The Health panel's *Map outcomes* dialog now leads to this section (`#outcomes`) instead of describing the JSON.

### Design decisions

- `lib/health-config.ts` mirrors `HealthConfigValidator`, including its list of names that look like personal data. A name typed into an add box and refused blocks the save, because a save would otherwise drop it without a word.
- A newly added action has no outcome until one is chosen; a newly added event type starts as *Count only*, which decides nothing.
- Every section keeps fields it does not know.

**Files:** [`health-config-section.tsx`](../../ui/manager/src/components/editors/health-config-section.tsx), [`outcome-mapping-editor.tsx`](../../ui/manager/src/components/editors/outcome-mapping-editor.tsx), [`settings-fields.tsx`](../../ui/manager/src/components/editors/settings-fields.tsx), [`health-config.ts`](../../ui/manager/src/lib/health-config.ts), [`agent-detail.tsx`](../../ui/manager/src/pages/agent-detail.tsx)
