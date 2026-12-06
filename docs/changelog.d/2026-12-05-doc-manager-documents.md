## Manager: Documents section on the LLM task (WP-2a.7) (2026-12-05)

**Repo / branch:** EDDI, `feat/doc-manager-documents` (into `integration/pdf-documents-wave5`)

**What changed:** an agent designer can now set an LLM task's `documents` block in the Manager instead of editing JSON. The new **Documents (PDF)** section (`ui/manager/src/components/editors/llm-documents-section.tsx`) has these controls:

- **Handling** sets `structure` to *Off* or *On demand*.
- **May hand files to delegates** sets `sharing.delegation`.
- **Advanced**, collapsed, holds `split.strategy` (Auto, Outline, Headings or Pages), the four `split.*` numbers and the three `sharing.*` caps.

`ui/manager/src/lib/documents/live-keys.ts` is the one list of keys the Manager renders. It mirrors the backend's `DocumentsConfigValidator.LIVE_KEYS`, and `live-keys.test.ts` reads the Java file and fails on a UI key the backend refuses. The reverse is deliberately not checked: a backend package makes a key live before the UI package that owns its control lands. On this base, the image keys are live in the backend but have no control yet; WP-2b.5 owns them.

`LlmTask` in `@eddi/app-kit` gains a typed `documents?: DocumentsConfig`. Strings are under `llmEditor.documents.*` in all eleven locales.

The Platform Operator prompt has a short `PDF documents` section. It covers what `structure` and `sharing.delegation` do, units as pages, the "not available in this version" and operator-bound refusals, and mandatory approvals. It points at the `document-handover` page. The operator revision is bumped, and the allow-list is unchanged. [`docs/document-handover.md`](../document-handover.md) has a new "In the Manager" section.

**Design decisions:**

- **Untouched means absent.** Every control has a "Deployment default" state that leaves the key out, because an unset key takes `eddi.documents.defaults.<path>`, not the built-in default. For that reason the delegation control is a three-state select rather than the plan's switch. A cleared field is deleted, and only the objects that deletion empties are pruned. Keys the form does not render, and empty objects the server sent, are carried through unchanged, so an untouched task saves byte-identical.
- **Stored values the form does not offer are kept.** A stored value the select does not offer, such as `structure: AUTO_EXPAND`, is shown as "(stored; not offered in this version)" and kept, never coerced.
- **Refusals next to the field.** A server refusal is shown next to the field it names. `ConfigEditorLayout` now provides its save error to form editors through `EditorSaveErrorContext` (`editor-save-error.ts`). The section reads the `langchain.task[<i>].documents.<path>` refusals for its own task index and puts each one next to its field, or at the top of the section for a key it does not render.
- **Plan deviations:** the split numbers include `split.pagesPerUnit` and `split.minUnitTokens`, which are live since WP-2a.6 but absent from the plan's UI spec. The strategy select offers `HEADINGS`. The i18n namespace is `llmEditor.documents.*`, the existing convention, rather than `llm.documents.*`.

**Next:** WP-2b.5 appends the image keys to `live-keys.ts`. Its plan list names `images.mode`, `images.maxPerUnit` and `images.maxEdgePx`, but `images.minEdgePx` is live too.
