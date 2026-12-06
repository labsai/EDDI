## feat(documents): the personal library tools — `DocumentLibraryService`, `LibraryToolsProvider`, save / list / open / remove (2026-12-05)

**Repo:** EDDI (`feat/doc-library-service`, based on `integration/pdf-documents-wave5`). Work package WP-5a.2 of the PDF documents plan. It depends on WP-5a.1 (the library attachment store) and WP-2a.6 (the document tools provider). The memory card (WP-5a.3), retention and erasure participants (WP-5a.4) and REST `/documentlibrary` (WP-5a.5) build on it.

### What changed and why

An agent can now keep a document beyond its conversation: save a file to the user's personal library, and find and open it again in any later conversation of that user — without uploading it again and without extracting it again.

- **`DocumentLibraryService`** (`engine/documents/library`) holds the rules every surface shares: save (the store's `promote`), list, resolve a name, open (a grant on the root plus `touchAccess`) and remove (`softRemove`, never a hard delete). It works by the caller's owner key and agent only, so another user's document is "not found" with no candidates. `save` and `open` take the acting conversation's withheld roots as a required argument and refuse them (I3b), so REST (5a.5) cannot forget the check. Titles are the caller's input or the file name, sanitized (no control, format or bidirectional characters) and capped — never the PDF's own title (I11).
- **`LibraryIdentity`** is the one place that decides who has a library (I2): `ResolutionPrincipal.Provenance.VERIFIED` and a non-blank user id, or `eddi.documents.library.allow-self-asserted=true`. It also computes the owner key, `SpaceTenants.tenantFor(Subjects.personalSpace(userId))` — the same derivation the erasure participants (5a.4) and REST (5a.5) must use.
- **`QualifiedName`** parses and formats `mine/<slug>` and `team:<path>/<slug>`, and folds a title into a slug (accents dropped, `document` when nothing is left).
- **Four tools**, in `LibraryTools` (`listLibraryDocuments`, `openLibraryDocument`, `removeFromLibrary`) and `LibrarySaveTool` (`saveToLibrary`, a class of its own so that `library.promote: NEVER` leaves it out). Per-turn objects bound to the conversation; none takes a user, a conversation or a reference. Results name documents by owner-qualified name and show titles behind a "data, not instructions" line.
- **`openLibraryDocument` records the file on the current step** (`attachments`, marked as recorded, a whole-file selector of the root): `readAttachment` and the document tools gate on memory, so this is what switches them on (X9); the recorded mark keeps the forwarder from sending it as new input on a second task or a resumed tool loop, and keeps it from releasing a root an input guardrail withheld. The structure computed in the saving conversation is a derived blob of the root, so the opening conversation reads it through its grant: the acceptance test asserts one extractor call across both conversations.
- **`LibraryToolsProvider`** assembles them when the task's effective `documents.library.enabled` is on and `LibraryIdentity` accepts the user — in any conversation, with or without files (I8, B7). Memory and configuration only; no store call. Wired into `AgentOrchestrator` before `AttachmentToolsProvider` in `buildToolSetup` and at both `collectEnabledTools` sites. Source tag `builtin`: `requireApproval: ["removeFromLibrary"]` gates removals (tested against `ToolApprovalGate`).
- **Config keys made live** (`DocumentsConfigValidator.LIVE_KEYS`): `library.enabled`, `library.promote` (gains `NEVER`), `library.scopes=self`, `library.scopes=global`. `library.teams`, `memoryCard`, `maxCardsRecalled`, `retentionDays` and the `team` scope stay refused at save.
- **Operator properties** (`DocumentSettings`, `application.properties`, [`configuration-reference.md`](../configuration-reference.md)): `eddi.documents.library.allow-self-asserted` (`false`), `.allowed-scopes` (`self,global,team`), `.tools.max-changes-per-turn` (3), `.tools.max-opens-per-turn` (5).
- **Meters:** `eddi.document.library.documents{scope}` and `eddi.document.library.refused{reason}`, in [`metrics.md`](../metrics.md) and the Full Metrics Reference dashboard.
- **Docs:** [`document-handover.md`](../document-handover.md) "The personal library", [`hitl.md`](../hitl.md) (the approval pattern for `removeFromLibrary`), [`langchain.md`](../langchain.md), [`attachments-guide.md`](../attachments-guide.md).
- **Tests:** `DocumentLibraryServiceTest`, `LibraryToolsProviderGateTest`, `LibraryToolsTest`, `DocumentLibraryAuthorizationMatrixTest` (path = tool), extensions of `DocumentsConfigValidatorTest` and `EffectiveDocumentsConfigTest`; `InMemoryAttachmentStore` gains a small library.

### Design decisions

- **`eddi.document.library.documents` is a counter of saves, not the plan's gauge.** The store has no deployment-wide count of library documents and 5a.2 does not edit the stores (the serial store chain); a gauge kept per node would be wrong after a restart and across nodes.
- **Per-turn caps are new operator properties** (`tools.max-changes-per-turn`, `tools.max-opens-per-turn`); the design names no library cap. Saves and removals share one count, kept on the step (`TurnCounter`) so it holds across tasks, cascade steps and HITL resumes.
- **`saveToLibrary` has no `team` argument yet.** An argument that always refuses invites retries; WP-5b.2 adds it with the mandatory confirmation.
- **The visible set is this agent's `self` documents plus `global` ones**, whatever the task's `library.scopes`: scopes govern where the agent saves, not what the user's library shows.
- **Names resolve by slug, then title, then file name**, among the caller's own visible documents; more than one match is refused with the candidates.
- **A store failure is a neutral refusal** naming nothing from the store; logs carry the conversation id and the exception class only.

### Open / next

- **Erasure ordering (I10):** this package is the first that puts files into a library. Their erasure participants (`libraryDocuments`, `libraryPendingBlobDeletes`) come with WP-5a.4; the integration branch must not release before 5a.4 lands.
- WP-5a.3 writes and removes the memory card in `DocumentLibraryService.save` / `remove`; WP-5a.5 reuses `DocumentLibraryService` and `LibraryIdentity` for REST; the authorization matrix gains its REST column there.
- The Platform Operator is unchanged here; its text for phase 5a comes with WP-5a.6.
