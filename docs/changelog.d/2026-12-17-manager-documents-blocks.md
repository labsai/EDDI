## ✨ feat(manager): Documents section gains Auto expand, the unit form and image options; operator text for phase 2b (2026-12-17)

**Repo:** EDDI (`feat/manager-documents-blocks`, PR into `main`) · PDF-documents plan WP-2b.5

The LLM task's **Documents (PDF)** section now covers the keys WP-2b.2b and WP-2b.3 made available on the
backend, so a designer can turn on ordered blocks and embedded images without editing JSON.

### What changed and why

- **Live keys** ([`live-keys.ts`](../../ui/manager/src/lib/documents/live-keys.ts)): appended `structure=AUTO_EXPAND`,
  `unitForm`, `images.mode`, `images.maxPerUnit`, `images.maxEdgePx` and `images.minEdgePx`, in a WP-2b.5 block. The
  list still mirrors `DocumentsConfigValidator.LIVE_KEYS`, which `live-keys.test.ts` checks.
- **Section** ([`llm-documents-section.tsx`](../../ui/manager/src/components/editors/llm-documents-section.tsx)):
  - **Handling** offers *Auto expand* as a third option, with a hint saying what it adds.
  - A new **Form** select sets `unitForm`: deployment default, *Auto* or *Blocks*.
  - **Advanced → Images** holds `images.mode` (deployment default or *Embedded images*) and the three image numbers.
    Their built-in defaults (20, 1568, 48) are shown as placeholders.
  - The hints and the handover guide say that figures are sent only when images are on, and that leaving images.mode at the deployment default inherits ddi.documents.defaults.images.mode (no images only when that is unset too).
  - A hint says that an image extracted with `extractDocumentImages` is not visible to the model in the same turn.
  - The controls for `images.pageRender`, `images.renderDpi` and `tables.image` are built but stay hidden until WP-2b.4
    appends those keys. A separate test turns them on through a mock, so they are tested before then.
- **Unchanged rules:** a field left at its default stays absent from the JSON, and an untouched task saves byte for byte as
  stored. A new test covers a task that sets every WP-2b.5 key, an empty object and keys that are not live yet, with
  Advanced open.
- **Locales:** the new strings are in all eleven locales, each translated.
- **Platform Operator** ([`system-prompt.ts`](../../ui/manager/src/lib/operator/system-prompt.ts)): the documents section
  now explains:
  - `AUTO_EXPAND`, `unitForm` and `images.mode`;
  - the placeholders that stand in for a figure that is not sent;
  - why an extracted image is not visible in the same turn;
  - that page or table rendering works only once this version accepts those keys.

  Its example of a refused key no longer names `AUTO_EXPAND` and `library.*`, which both ship now. The operator revision is
  bumped.
- **Docs:** [`document-handover.md`](../document-handover.md#in-the-manager) → "In the Manager".

### Design decisions

- **No "Native" form**, although the plan listed one: the backend's `unitForm` values are `AUTO` and `BLOCKS`, so a Native
  option could only produce a refused save. *Auto* already sends a PDF of the pages to a model that reads PDFs.
- **`images.minEdgePx` is rendered too.** The plan's list named three image keys, but the backend makes four live, and
  `minEdgePx: 0` (keep every image) is a meaningful value that differs from the default.
- **The image numbers are not disabled while `images.mode` is unset**, because a deployment default may set the mode.
- **The pending number default (`images.renderDpi`, 110) is kept apart** from the live defaults
  (`DOCUMENTS_PENDING_DEFAULTS`), so the rule that every live default belongs to a live key still holds. The placeholder
  reads both maps.
- **WP-2b.4 needs only its one-line append.** The tests derive which of the hidden controls must show from
  `isLiveDocumentsKey`, so appending the three keys to `live-keys.ts` turns them on without a red test.

### What's next

WP-2b.4 appends `images.pageRender`, `images.renderDpi` and `tables.image` to `live-keys.ts`; their controls, labels and
the `renderDpi` placeholder (110) exist already.
