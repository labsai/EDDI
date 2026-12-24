## Large PDFs in the Manager: reading state, editor controls, Helm values (2026-12-23)

**Repo:** EDDI. **Branch:** `feat/manager-attachment-progress` (WP-4.6 of the PDF-documents plan).

The state of a large PDF's background reading was visible in the chats only, the `documents.large` settings could be edited as JSON only, and the Helm chart had no way to switch large uploads on.

- **Conversation page.** The Attachments section shows where the background reading of each PDF stands and follows it until it ends. It uses the same watcher and the same note as the chat chips. The attachment list does not carry the state, so the page asks `…/attachments/{storageRef}/structure` once per PDF, and never for another file type, which that endpoint refuses. A PDF nobody asked to read (`not_started`) shows nothing: that is every ordinary PDF. `DocumentReadingNote` takes the answer just received (`current`) over the state another chip saw last.
- **LLM task editor.** Documents → Advanced has a "Large documents" group (`large.thresholdPages`, `thresholdBytes`, `processOnUpload`, `onReady`) and a "Summaries of large documents" group (`large.summary.*`). The summary model is picked from the LLM configurations by name and stored without a version, so it follows the configuration; a stored reference that pins a version is kept. The form says that these numbers can only be lowered, and that a model without a known price counts as $0 and is not stopped by the cost limit.
- **Helm chart 3.3.0.** `eddi.attachments.large.*` sets the large limit, the per-user quota, and the size and volume of the work directory. The HTTP body limit and ingress-nginx's `proxy-body-size` follow the large limit. Nothing is rendered until a value is set, and the chart sets no `ephemeral-storage` request or limit: a new limit would evict running pods. A size that overflows fails the render. The work directory must hold the largest file plus the 64 MiB that reading it needs; the values and the docs say so, and so does EDDI's WARN at startup. See [Large uploads (Helm)](../kubernetes.md#large-uploads-helm).
- **Platform Operator.** Knows cards, background reading, summaries and their ceiling, and why an upload above 20 MB is refused. The prompt was at its 125,000-character budget, so the document, knowledge-base and test-chat sections were reworded more tersely to make room; no rule was dropped.

**Design decisions**

- **Polling, not the `attachment_progress` event.** That event is sent only inside a streamed turn and names the file, not its storage reference. The conversation page opens no turn stream, so there is nothing to hook into.
- **The operator does not get the structure endpoint.** It needs a storage reference and answers with the chapter titles of a user's document; the prompt sends the admin to the conversation page instead.
- **The volume is a plain volume source**, not a chart-made claim: a generic ephemeral volume fits several replicas and rolling updates, a claim made once does not.
