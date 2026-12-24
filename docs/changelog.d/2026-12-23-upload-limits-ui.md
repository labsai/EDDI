## feat(ui): large PDFs, PDFs by link and the server's real upload limits in every chat (2026-12-23)

**Repo:** EDDI (`feat/upload-limits-ui`, the UI for the large uploads of #1766)

### What changed and why

The UIs had 20 MB and five files per message built in. Large PDF uploads could therefore not be used from any of them, and a limit the operator had changed was ignored.

- **`GET /conversations/attachment-limits`** (new, read-only) reports the ordinary limit, the large limit with its types, the files per message and whether files can be added by link, and the largest request body an endpoint taking files inline accepts. The sizes are capped by the HTTP body limit, so no client is told a size that ends in a bare `413`.
- **Workforce, the Manager's chats (test chat, chat drawer, operator) and the chat widget** use these limits. Uploads from 256 KB show progress and can be cancelled in all of them, and failures (too large, wrong type, quota, `411`, `413`, `429`, `503`, a lost connection) are explained in all eleven languages instead of repeating the server's English sentence.
- **"Add PDF by link"** beside the paperclip, where the server offers it. The server fetches the file.
- **"Being read · 300 of 1200 pages"** on a large document's chip, before and after the message is sent.
- **On a phone and in the chat drawers** the message field takes a line of its own where the link button is shown, instead of being squeezed between the buttons.
- **Group discussions** use the server's ordinary file limit. Large files are not offered there, because that endpoint takes the bytes inline. All files together must also fit the request body as base64; before, files the pickers accepted could end in a bare `413` (two 15 MiB files under the defaults).
- **Nothing is sent without a picked file:** Send waits while a file still waits for the server's limits or for the Operator's conversation to be created, and a group discussion cannot be submitted while files are being read. In the chat widget such a file shows as a chip that can be cancelled, and files picked meanwhile count against the per-message cap; the other chats show the chip once the limits (at most 5 seconds) and the conversation are there.
- **Limits follow the server:** the widget forgets them when `apiServer` changes, and a server that no longer has the endpoint gets the defaults again.
- **A pick is checked against current limits:** unknown or expired ones are asked for before the per-message cap and the sizes are applied, and a request without an answer is given up after 5 seconds. The link button is disabled with the rest of the composer, and cancelling an upload leaves the focus on an enabled control.

With large uploads off, the pickers behave as before, apart from the cancel button and the clearer texts.

### Design decisions

- **A new endpoint**, because nothing reported any limit. It carries no quotas and nothing about a user.
- **Fallback:** a server without the endpoint gets the backend's defaults (20 MiB, 5 files, no large files, no links).
- **Cancelling:** while bytes go up the request is aborted. Once they have all arrived the file is stored regardless, so the client waits for the answer and deletes it. A download by link cannot be aborted and is always handled that way, and so is a file below 256 KB: `fetch` cannot say whether the server has it already.
- **Polling, not events:** `attachment_progress` exists only inside a turn, so the chip asks `…/structure` every 3 to 15 seconds, not in a hidden tab, and stops when the reading ends, or makes no progress for about 30 minutes.
- **The widget's showcase script** (`/chat/demo/showcase`) loads only on that route. That pays for this feature within the widget's 180 KB budget.
- **Workforce's message composer** now uses the staging and the chip the Manager uses, instead of its own copy.

**Files:** [`RestAttachmentUpload.java`](../../src/main/java/ai/labs/eddi/engine/memory/rest/RestAttachmentUpload.java), [`attachment-limits.ts`](../../ui/packages/core/src/attachment-limits.ts), [`document-processing.ts`](../../ui/packages/core/src/document-processing.ts), [`use-attachment-staging.ts`](../../ui/packages/app-kit/src/hooks/use-attachment-staging.ts), [`Composer.tsx`](../../ui/packages/conversation/src/components/Composer.tsx), [`workforce-thread.tsx`](../../ui/workforce/src/pages/workforce/workforce-thread.tsx), [attachments guide](../attachments-guide.md#large-uploads)
