## feat(manager): page-render controls switched on; the operator explains them (2026-12-19)

**Repo:** EDDI (`feat/manager-page-render-keys`, PR into `main`). Follow-up of WP-2b.4 ([#1706](https://github.com/labsai/EDDI/pull/1706)), which made `images.pageRender`, `images.renderDpi` and `tables.image` live on the backend, and of WP-2b.5 ([#1702](https://github.com/labsai/EDDI/pull/1702)), which built their controls in the LLM task's "Documents (PDF)" section but kept them hidden.

### What changed

- `ui/manager/src/lib/documents/live-keys.ts`: a WP-2b.4 block appends the three keys, so the section shows "Render pages as images", "Render resolution (DPI)" and "Tables as images". No control code changed: they were built and tested in WP-2b.5.
- `live-keys.test.ts` asserts the three keys are available; the section test, which already counted these controls by whether their keys are live, now expects them; comments that said "hidden until WP-2b.4" are updated.
- Platform Operator (`system-prompt.ts`): the line that said page rendering works "only when this version accepts" the keys now names `images.pageRender` and `tables.image`, and says when nothing is rendered: for a model without vision, and for a server whose font system cannot start. The startup-log WARN that identifies the font failure is described in `document-handover.md` (Fonts), not in the prompt. Kept to one short sentence because the prompt sits at its 125,000-character budget; the values, `renderDpi` and the render caps are in `document-handover.md`. Revision note `revisions/2026-12-19-manager-page-render-keys.txt`, prompt-lineage fragment of the same name.

### Not in this change

- `tables.image: LOW_CONFIDENCE` still behaves like `ALWAYS` on the backend until WP-8.3 adds table detection.
