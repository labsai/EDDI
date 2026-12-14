## ✨ feat(a2a): files to A2A peers, behind a mandatory egress approval (WP-7.3) (2026-12-04)

**Repo:** EDDI (`feat/a2a-outbound-files`). Branched from `integration/pdf-documents-wave2` (contains WP-7.2, WP-0.2 and WP-2a.5a); PR into it.

### What changed and why

An agent could send an A2A peer text only. Work package 7.3 of the PDF-documents plan lets it send the conversation's files — and because a file sent to a peer leaves the deployment, every such send is an egress decision that a human approves.

- **Per-peer opt-in.** `LlmConfiguration.A2AAgentConfig` gains `files: { allow, mimeTypes, maxBytesPerCall }` (`allow` defaults to `false`; `null` is off). `maxBytesPerCall` may only lower the new operator bound `eddi.a2a.files.outbound.max-bytes-per-call` (10 MB): a higher value is refused at save by `A2AFilesConfigValidator` (called from `LlmStore`, so every write path is covered) and clamped with one WARN when a stored config carries one. Media types are exact (`application/pdf`), no wildcards.
- **The argument exists only with an approval gate.** A peer's skill tools gain an optional `attachments` argument (names of the conversation's files) only when the peer opted in **and** the agent's effective tool-approval config — `TaskToolApprovalsResolver.resolve(agent, task)`, as the tool loop combines them — has a non-empty `requireApproval`, tool HITL is on, the turn is not a group member's, and the peer is not reached in the pre-0.2 dialect. Otherwise the schema is unchanged (design Q5: unavailable).
- **Every file-carrying call pauses.** `A2AToolsProvider.mandatoryApprovals` returns a WP-0.2 rule: a call whose `attachments` is non-empty — or unreadable — needs `ANY_PERMITTED_APPROVER` approval, reason code `file-egress`, with a server-written summary naming the peer's host. `exempt`, an empty task `requireApproval`, timeout policies and earned autonomy do not apply.
- **`EgressGate` (new, `engine/attachments`)** is the one place the decision is made and the only source of the bytes: senders take `EgressGate.ClearedFile`s, which only the gate can construct. It requires designer opt-in, an active approval gate and that the call runs as an **approved mandatory execution** (`ApprovedCallScope.attribution()`), then per file: an exact listed name (never a listing number), a whole file (a root or a stored view), not withheld, readable, and a root owned by this conversation or its own user; a **team** root only with the team's `allowExternalShare` (`TeamExternalShare`; no implementation exists yet, so every team file is refused). Owner and withholding are evaluated on the root, so a view of a team document is a team document. Then the peer's media types, `eddi.attachments.max-per-turn` files and the byte cap. One refusal refuses the call: nothing is sent, not even the message.
- **https only.** A call carrying files to an `http://` peer is refused before anything is sent (`eddi.a2a.files.outbound.allow-cleartext=true` lifts it for a local or test peer), so file bytes and the peer credential never cross the network in the clear.
- **Inline bytes only.** A 1.0 peer gets `{raw, filename, mediaType}`, a 0.3 peer `{kind: file, file: {name, mimeType, bytes}}`; there is no field that could carry a URL. A pre-0.2 peer gets no files.
- **Audit and metric.** Each egress is an `attachment.egress` entry in the conversation's ledger (destination without query, media types, sizes, `approvedBy`/`onBehalfOf`/`actingAs`; no names, refs or bytes), and `eddi_a2a_files_total{direction="outbound"}`.

Files: `engine/attachments/EgressGate.java` (new), `TeamExternalShare.java` (new), `modules/llm/model/LlmConfiguration.java`, `A2AFilesConfigValidator.java` (new), `configs/llm/mongo/LlmStore.java`, `modules/llm/impl/A2AToolProviderManager.java`, `A2AToolsProvider.java`, `A2AFileArguments.java` (new), `AgentOrchestrator.java`; tests `EgressGateTest`, `A2AToolsProviderFilesTest`, `A2AOutboundFilesTest`, `A2AFileEgressLoopTest` (pause → approve → resume → send through the real tool loop), `A2AFilesConfigValidatorTest`, a propagation case in `ToolExecutionTimeoutTest`, a docs case in `DocumentationAccuracyTest`, an owner override on `InMemoryAttachmentStore`; docs [`a2a-protocol.md`](../a2a-protocol.md#sending-files-to-a-peer), [`hitl.md`](../hitl.md#mandatory-approvals), [`security.md`](../security.md#egress-needs-an-approval-the-designer-cannot-switch-off), [`configuration-reference.md`](../configuration-reference.md), [`metrics.md`](../metrics.md), the dashboard (and its split Kubernetes copy), `application.properties`.

### Decisions

- **Parts of a file are refused, not widened.** The plan sends a page range as its slice (WP-2a.5b's builder), which is not in this base. A selector with pages or a unit is refused with "a part of a file cannot be sent; send the whole file"; stored views (an extracted image) are whole blobs and may go.
- **Team files are refused until the team library exists.** `allowExternalShare` is defined by WP-5b.1; until a bean implements `TeamExternalShare`, every `TEAM` root is refused (the setting's default, `false`).
- **"Another owner's file never leaves."** Beyond the plan's list, a root owned by another user (a grant from a group with a HUMAN member, say) is refused; a file of another conversation of the same user, or the user's own library, may go — and only when the user id is `VERIFIED` (I2): a self-asserted conversation sends only its own files.
- **Exact names only.** Listing numbers are not accepted for egress: the listing can change between the pause and the approval.
- **One strict parser** (`A2AFileArguments`, duplicate keys refused) for the rule and the executor, so the paused and the executed call cannot be read differently. A tool not offered files refuses a call that passes some rather than sending the text alone.
- **File count** reuses `eddi.attachments.max-per-turn`; the inbound `eddi.a2a.files.max-per-message` keeps its meaning.
- **`mimeTypes` empty means any type the store accepted** (the design left the default open) — open question for review.
- **Platform Operator:** no change here. Per the plan, the Manager's peer toggle, the operator text for `eddi.a2a.files.*` and the revision bump are a separate UI PR, `feat/manager-a2a-files`.

### What's next

`feat/manager-a2a-files` (Manager toggle + operator text + revision bump); WP-2a.5b's slice builder, after which parts can be sent as slices; WP-5b.1 implements `TeamExternalShare`; WP-9.6 (`httpcalls` `attachmentBody`) reuses `EgressGate`.

Review follow-up: `A2AFilesConfigValidator` accepts a `maxBytesPerCall` above the operator bound while a lenient write (import, sync, copy) is active, logging a warning (clamped at use); interactive saves still refuse. A text-only A2A tool now refuses a call whose `attachments` cannot be read instead of sending the message without them.

Review follow-up: the outbound `eddi.a2a.files{direction=outbound}` count and the egress record now require the request to have been dispatched. A request the facade refuses (SSRF or redirect policy) is reported as not sent; a failure after dispatch (timeout, I/O) still counts, because the files may have left.

`OutboundBlockedException` now carries `afterDispatch()`: the post-connect peer refusals and the post-exchange re-check set it, and an outbound A2A file call counts as sent for them (only pre-dispatch refusals leave it unsent).

- **Engine configuration failures are not counted as sent.** A missing or broken named TLS configuration (an `IllegalStateException` thrown while the engine builds its client, before any request exists) now leaves `sent=false`, so no egress is recorded and `eddi_a2a_files_total{direction="outbound"}` is not incremented. Timeouts and I/O failures after dispatch still count as sent.
