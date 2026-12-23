## ✨ feat(manager): the resource editors cover settings that were JSON-only (2026-12-23)

**Repo:** EDDI (`feat/agent-settings-ui`)

### What changed and why

Several configuration fields could only be set in an editor's JSON tab. They now have form controls, each with one sentence that says what it does and what an empty field means. Untouched fields still write nothing, and a stored field without a control is kept.

- **API calls**: timeout and stored response size, one request per item (`forEach`), background batches (`preRequest.batchRequests`), the argument schema with its policy for undeclared arguments, argument escaping, query parameters left out when empty, the longest retry wait, and the group description a model sees when it loads tools on demand. The editor blocks Save for the combinations `ApiCallsConfigurationValidator` refuses; that includes Save Response without an object name, which used to be a 400.
- **Knowledge bases**: a new Images section (what is stored per image, the caption model, its instructions and limits), the image switch with its confirmations on Files and Google Drive sources, run and day cost ceilings, the embedding price, the cost per image call, hidden text, and the document index flag. Until now `multimodal`, `settings.media` and `documentIndex` had no form at all. Save is blocked, with the reason, for the combinations `MultimodalSettings`, `MediaSourceSettings` and `DocumentIndexEligibility` refuse.
- **MCP calls and property setters**: a switch that gives the agent the two resource tools (`exposeResources`), and one that lets callers set properties (`acceptClientProperties`), folded and with a warning while it is on.
- **Webhook channels**: the header carrying the delivery id (`eventIdHeader`) and the most deliveries in 10 minutes (`maxDeliveriesPerWindow`), folded, with the server's checks before saving. Both keys are also kept or dropped correctly when the channel type changes.
- **Group approvals**: whether approvers may edit the result, the longest edited text, and the approval category per phase (`hitlConfig.review`), folded in the approval settings on the Manager's group page. Workforce keeps the values but has no form for them.

### Design decisions

- `openApiOrigin` (with `authHeader`) stays without a control: `setup-api` stamps it, and sync decides by it which configurations it may regenerate.
- A background batch is offered only on a fire-and-forget call, because the engine ignores it on any other. A stored one on another call is shown with a note that says so.
- The audio and video window settings (`windowSeconds`, `overlapSeconds`, `maxDurationSeconds`, `maxMediaSecondsPerDay`) are not offered: the backend refuses them until those modalities exist.
- The paid-tier confirmation is optional in the form, because whether a deployment requires it is a server property the Manager cannot read. The save names it when it is missing.
- A saved document index shows its switch locked, since the server never lets it be turned off.
- `toolApprovals.suspendedPatterns` is not offered: the engine sets it at runtime and never stores it. The email channel's daily digest (`ownerDigest`) already had its control.

**Files:** [`apicalls-advanced.tsx`](../../ui/packages/app-kit/src/components/editors/apicalls-advanced.tsx), [`apicalls-validation.ts`](../../ui/packages/app-kit/src/components/editors/apicalls-validation.ts), [`apicalls-editor.tsx`](../../ui/packages/app-kit/src/components/editors/apicalls-editor.tsx), [`httpcalls.md`](../httpcalls.md), [`rag-media-section.tsx`](../../ui/manager/src/components/editors/rag-media-section.tsx), [`ingestion-source-extras.tsx`](../../ui/manager/src/components/editors/ingestion-source-extras.tsx), [`rag-config-problems.ts`](../../ui/manager/src/lib/rag-config-problems.ts), [`rag.md`](../rag.md), [`mcpcalls-editor.tsx`](../../ui/manager/src/components/editors/mcpcalls-editor.tsx), [`propertysetter-editor.tsx`](../../ui/manager/src/components/editors/propertysetter-editor.tsx), [`mcp-client.md`](../mcp-client.md), [`agent-config-authoring.md`](../agent-config-authoring.md), [`webhook-settings.tsx`](../../ui/manager/src/components/channels/webhook-settings.tsx), [`webhook-channel.ts`](../../ui/manager/src/lib/webhook-channel.ts), [`webhook-triggers.md`](../webhook-triggers.md), [`group-hitl-review-fields.tsx`](../../ui/packages/app-kit/src/components/groups/group-hitl-review-fields.tsx), [`hitl-group-review.ts`](../../ui/packages/app-kit/src/lib/hitl-group-review.ts), [`hitl-review-and-audit.md`](../hitl-review-and-audit.md)

### Review fixes

- An unfinished argument schema stays with its call: closing the section keeps it, and removing another call no longer moves it. The missing response name error is tied to its field.
- Renaming a query parameter to a number keeps its optional mark.
- Images: choosing *Default* keeps the other entries of a `vectors` map; caption model parameters survive closing the section.
- Webhook delivery limits are also checked for a channel type stored as `WEBHOOK`; a group phase named like an object member (`constructor`) no longer shows a category error.
