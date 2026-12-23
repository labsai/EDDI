## ✨ feat(manager): the resource editors cover settings that were JSON-only (2026-12-23)

**Repo:** EDDI (`feat/editor-gaps-ui`)

### What changed and why

Several configuration fields could only be set in an editor's JSON tab. They now have form controls, each with one sentence that says what it does and what an empty field means. Untouched fields still write nothing, and a stored field without a control is kept.

- **API calls**: timeout and stored response size, one request per item (`forEach`), background batches (`preRequest.batchRequests`), the argument schema with its policy for undeclared arguments, argument escaping, query parameters left out when empty, the longest retry wait, and the group description a model sees when it loads tools on demand. The editor blocks Save for the combinations `ApiCallsConfigurationValidator` refuses; that includes Save Response without an object name, which used to be a 400.

### Design decisions

- `openApiOrigin` (with `authHeader`) stays without a control: `setup-api` stamps it, and sync decides by it which configurations it may regenerate.
- A background batch is offered only on a fire-and-forget call, because the engine ignores it on any other. A stored one on another call is shown with a note that says so.

**Files:** [`apicalls-advanced.tsx`](../../ui/packages/app-kit/src/components/editors/apicalls-advanced.tsx), [`apicalls-validation.ts`](../../ui/packages/app-kit/src/components/editors/apicalls-validation.ts), [`apicalls-editor.tsx`](../../ui/packages/app-kit/src/components/editors/apicalls-editor.tsx), [`httpcalls.md`](../httpcalls.md)
