## readDocumentUnit names pages a job could not read (2026-12-19)

Repo: EDDI, branch `feat/doc-card-forwarding`.

- `readDocumentUnit` on a large document no longer reports pages of a window the background job could not read as "no extractable text". The result says which pages were not read, and still shows the text of the windows that were.
- `DocumentParts.unreadWindows` lists the unread windows of a page range from the stored scan parts.

## Card forwarding: review fixes (2026-12-19)

Repo: EDDI, branch `feat/doc-card-forwarding`.

- A document card checks the store-resolved withheld set, so a sibling view or the root of a withheld file gets no card and starts no processing.
- A completion note for a document read in the background appears once per turn: the current step's processing rows are read before the earlier steps'.
- `describeDocument` describes a library PDF in the turn when no background job can be requested for it and it fits the memory guard, instead of answering that processing is unavailable.
- The OpenAPI operations snapshot lists `GET /conversations/{conversationId}/attachments/{storageRef}/structure`.

## Card forwarding: merged with main, stream event type (2026-12-19)

Repo: EDDI, branch `feat/doc-card-forwarding`.

- Merged `origin/main`: the `large.*` and `audio.*` keys sit side by side in the supported-key list and the keys table.
- `@eddi/core`: `SSEEventType` names the `attachment_progress` event the stream now sends, so `stream-events.review.test.ts` (which compares the type to the Java) passes.

## Card forwarding: unfinished windows (2026-12-21)

Repo: EDDI, branch `feat/doc-card-forwarding`.

- `readDocumentUnit` no longer certifies a window as read when the job has stored its text but not yet its scan (the outcome record), or when the scan parts cannot be looked up: the stored text is not used, and the answer is the state or an in-turn read. `DocumentParts.unreadWindows` returns an optional: empty means unknown.
