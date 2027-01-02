# Multimodal Attachments — Usage Guide

> EDDI's attachment pipeline enables multimodal conversations — users can send images, files, and documents alongside text input. Attachments flow through the lifecycle pipeline and are automatically forwarded to vision-capable LLMs.

## Quick Start

### Send an Image via URL

```bash
POST /agents/{conversationId}
Content-Type: application/json

{
  "input": "What is in this image?",
  "context": {
    "attachment_0": {
      "type": "object",
      "value": {
        "mimeType": "image/png",
        "url": "https://example.com/photo.png",
        "fileName": "photo.png"
      }
    }
  }
}
```

### Send an Image via Base64

```bash
POST /agents/{conversationId}
Content-Type: application/json

{
  "input": "Describe this icon",
  "context": {
    "attachment_0": {
      "type": "object",
      "value": {
        "mimeType": "image/png",
        "data": "iVBORw0KGgoAAAANSUhEUgAAAAE...",
        "fileName": "icon.png"
      }
    }
  }
}
```

The image is automatically forwarded to the LLM as multimodal content. The LLM "sees" the image alongside the text message.

---

## How It Works

```text
Client sends context with attachment_* keys
                          │
                          ▼
        ┌─────────────────────────────────────┐
        │ Conversation.prepareLifecycleData() │
        │                                     │
        │ AttachmentContextExtractor parses   │
        │ attachment_0, attachment_1, ...     │
        │ into List<Attachment> objects       │
        │                                     │
        │ Stored in memory: "attachments"     │
        └───────────────────────┬─────────────┘
                                │
         ┌──────────────────────┼─────────────────────┐
         ▼                      ▼                     ▼
┌──────────────────┐  ┌───────────────────┐  ┌──────────────────┐
│ BehaviorRules    │  │ LlmTask           │  │ Other Tasks      │
│                  │  │                   │  │                  │
│ ContentType-     │  │ AttachmentFor-    │  │ Read from the    │
│ Matcher matches  │  │ warder resolves   │  │ "attachments"    │
│ on MIME type,    │  │ bytes, gates on   │  │ memory key       │
│ so a PDF and an  │  │ ModelCapability-  │  │ directly         │
│ image can take   │  │ Service, emits    │  │                  │
│ different paths  │  │ langchain4j       │  │                  │
│                  │  │ Content           │  │                  │
└──────────────────┘  └───────────────────┘  └──────────────────┘
```

### Pipeline Stages

1. **Context Extraction** — `AttachmentContextExtractor` parses `attachment_*` context keys into `Attachment` objects
2. **Memory Storage** — Attachments are stored as `List<Attachment>` in the `attachments` memory key
3. **Rule Matching** — `ContentTypeMatcher` condition matches on MIME types for routing
4. **LLM Forwarding** — `AttachmentForwarder` resolves each attachment's bytes, gates it on `ModelCapabilityService`, and converts it to the right langchain4j `Content` on the outgoing user message

---

## Input Paths

### Path A: URL Reference (Recommended)

Best for images already hosted somewhere. The URL is passed to the provider when it fetches URLs itself; otherwise EDDI downloads the bytes and inlines them (see [LLM Multimodal Support](#llm-multimodal-support)). Either way the URL is checked first, like every URL EDDI fetches for a user ([SSRF protection](security.md#ssrf-protection--urlvalidationutils)): only `http` and `https`, and a host that does not resolve to a private, loopback, link-local or cloud-metadata address. A URL that fails is not attached, and the turn's `attachments:errors` say why. (The check runs once, on the URL as sent: when a provider fetches the URL itself, its redirects and its own name resolution are outside EDDI's control — another reason to leave `image-url` off for a self-hosted provider.)

```json
{
  "attachment_0": {
    "type": "object",
    "value": {
      "mimeType": "image/jpeg",
      "url": "https://cdn.example.com/photos/sunset.jpg",
      "fileName": "sunset.jpg"
    }
  }
}
```

### Path B: Base64 Inline

Best for small images (< 5MB). Data is sent inline as a base64-encoded string.

```json
{
  "attachment_0": {
    "type": "object",
    "value": {
      "mimeType": "image/png",
      "data": "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk...",
      "fileName": "icon.png"
    }
  }
}
```

> **Note:** `base64Data` is transient — it's never persisted to MongoDB. For large files, use the upload endpoint (Path C below) or URL references.

### Path C: File Upload

For large files, upload them to the storage backend and receive a storage reference:

```bash
POST /conversations/{conversationId}/attachments
Content-Type: multipart/form-data

# Form field: file (the binary file)
```

**Response (201):**
```json
{
  "storageRef": "3f2b9c1e-6d4a-4f0e-9b7a-2c8d5e1f0a93",
  "fileName": "report.pdf",
  "mimeType": "application/pdf",
  "sizeBytes": 524288,
  "conversationId": "…",
  "forwardableInline": true
}
```

`forwardableInline` is `true` when `sizeBytes` is at most `eddi.attachments.max-forward-bytes` (default 10 MB): only then can the blob be sent inline to a model provider on a later turn; `eddi.attachments.max-forward-aggregate-bytes` caps the total forwarded with one message.

**Other endpoints** (all under `/conversations/{conversationId}/attachments`):

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `` | List the conversation's attachments |
| `GET` | `/{storageRef}` | Download one blob |
| `POST` | `/from-url` | Fetch a document from an `http`/`https` URL and store it ([Large uploads](#large-uploads)) |
| `GET` | `/{storageRef}/structure` | A PDF's background-processing state and, once stored, its outline and units ([Large documents: cards](#large-documents-cards)) |
| `DELETE` | `/{storageRef}` | Delete one blob |
| `DELETE` | `` | Delete all of the conversation's attachments |

**What may be uploaded.** `GET /conversations/attachment-limits` reports this deployment's upload limits, the same for every conversation, so a client can check a file before sending it:

```json
{
  "maxSizeBytes": 20971520,
  "maxPerTurn": 5,
  "largeMaxSizeBytes": 536870912,
  "largeMimeTypes": ["application/pdf"],
  "urlUploads": true,
  "maxJsonBodyBytes": 29010604
}
```

`maxSizeBytes` is the largest ordinary file and `largeMaxSizeBytes` the largest file of a `largeMimeTypes` type ([Large uploads](#large-uploads)). Both are what an upload can really have: a configured limit above what `quarkus.http.limits.max-body-size` lets through is reported as the lower number. With large uploads off, `largeMaxSizeBytes` is `0`, `largeMimeTypes` is empty and `urlUploads` is `false`. `maxPerTurn` is how many files one message forwards; `0` means no cap. `maxJsonBodyBytes` is the largest request body an endpoint that takes files inline accepts (base64 in JSON, so about three quarters of it is left for the files). Quotas are not part of the answer.

### Large uploads

Off by default. With `eddi.attachments.large.max-size-bytes` above `eddi.attachments.max-size-bytes` (the switch; `0` is off, and a positive value at or below the ordinary limit fails startup with the reason), a PDF larger than the ordinary limit can be uploaded up to the large limit, by multipart or by URL:

- **Streamed, never in memory.** The file goes from the HTTP layer's temporary file straight into the [blob backend](#storage-backends), with its SHA-256 computed on the way. It is judged by its first bytes, not by its name or declared type: only the types in `eddi.attachments.large.mime-types` (`application/pdf`) are accepted, and a declared type must be one of them too. A refused file is not stored and reserves nothing.
- **Quota.** A large file is exempt from the per-conversation byte quota and counts against its user's byte quota (`eddi.attachments.max-total-bytes-per-user`, 1 GiB by default) and the conversation's file count. The quota is reserved before the first byte is stored, so parallel uploads cannot overshoot it; any failure gives the reservation back and leaves no partial file. A conversation without a known user cannot take a large upload (`400`).
- **Processing.** A large file can only be read through background processing ([cards and status](#large-documents-cards)). When an LLM task of the conversation's agent has the document tools and `documents.large.processOnUpload: true`, processing is requested as soon as the upload is stored; otherwise the first turn or tool that needs it starts it. The upload's answer then carries `processingState` (`not_started`, `queued`, …) and `processingMessage`.
- **Chunked uploads are refused.** The quota reservation needs the file's length before the first byte, so a multipart body without a `Content-Length` (`Transfer-Encoding: chunked`) is refused with `411` on this route, as everywhere else. Browsers and the common HTTP clients send the length for a file part.

**By URL.** `POST /conversations/{conversationId}/attachments/from-url` with `{"url": "https://…", "fileName": "report.pdf"}` (`fileName` optional: the last segment of the URL's path) fetches the file on the server and stores it as an upload — under the large path above `eddi.attachments.max-size-bytes`, the ordinary one below it, PDFs only either way. Only `http` and `https`; the URL and every redirect hop are checked by the server's strict SSRF policy (no private, loopback, link-local or cloud-metadata address — see [security.md](security.md#ssrf-protection--urlvalidationutils)); the body is capped at the large limit and written to the [work directory](#large-documents-how-they-are-read), whose disk budget it reserves first; the response's `Content-Type` is ignored; the URL is logged without its query. Each user may have `eddi.attachments.large.max-concurrent-url-fetches-per-user` (1) fetches running at once on an instance — a second one answers `429` (`URL_UPLOAD_BUSY`); a full work directory answers `503`. A fetch may take `eddi.attachments.large.url-fetch-timeout-seconds` (150 s) per hop and four times that for the body. With large uploads off the route answers `404` (`URL_UPLOAD_DISABLED`). The quota is checked when the downloaded file is stored, so a download over the user's remaining quota is fetched and then refused.

| Answer | When |
| --- | --- |
| `400 ATTACHMENT_TOO_LARGE` | Above `eddi.attachments.large.max-size-bytes` (or above `eddi.attachments.max-size-bytes` with large uploads off) |
| `400 ATTACHMENT_TYPE_NOT_ALLOWED` | A large or fetched file whose first bytes are not an allowed type |
| `400 ATTACHMENT_REJECTED` | A quota (`"quota": "user"`), a content check, or no user on the conversation |
| `500 ATTACHMENT_UPLOAD_FAILED` | The database or the file storage failed. The file was not refused and may be sent again |
| `400 URL_UPLOAD_REFUSED` | A URL that is not `http`/`https`, a refused address or redirect, a status other than `200`, a body over the cap, a timeout |
| `404 URL_UPLOAD_DISABLED` | `from-url` with large uploads off |
| `404 CONVERSATION_NOT_FOUND` | The conversation was deleted while the file was being fetched or stored (a permanent delete that begins during an upload, multipart too, removes the file again) |
| `503 ATTACHMENT_UPLOAD_FAILED` | Whether the conversation is being deleted could not be read after storing; the file is removed again |
| `411` | A chunked body |
| `429 URL_UPLOAD_BUSY` / `503 URL_UPLOAD_BUSY` | The user's fetch limit / the work directory's disk budget |

**In the chats.** Workforce, the Manager's chats and the chat widget read `attachment-limits` and need no setting of their own; against a server without that endpoint they use 20 MB, 5 files and no links.

- A file over the limit is refused before it is sent, with the limit named. Every refusal above is explained in the user's language; where only the server knows the reason (a refused link, a rejected file), its English sentence is added.
- A file from 256 KB up shows its upload progress and can be cancelled. A file that reached the server anyway is deleted again.
- "Add PDF by link" appears beside the paperclip when `urlUploads` is `true`. The server fetches the file; the browser never opens the link. The server cannot be told to stop a download: a cancelled one is deleted when it arrives, and until then it counts against the user's concurrent downloads.
- While a large PDF is read in the background, its chip says so with the pages read, asking `…/structure` every 3 to 15 seconds. It does not ask in a hidden tab, and stops when the reading ends or makes no progress for about 30 minutes. "Not read yet" means nothing has asked for the document so far, for instance because the agent has no document tools.
- A group discussion takes files up to `maxSizeBytes` only: it receives them inline, not as an upload. All of them together must also fit `maxJsonBodyBytes` once base64-encoded, less 1 MiB for the rest of the request; under the defaults that is 20 MiB.

**On the Manager's conversation page**, the Attachments section shows the same state for each PDF that is or was read in the background: waiting, being read with the pages so far, ready, read with gaps, failed or stopped. It asks once per PDF when the page opens and goes on only while one is being read. A PDF nobody asked to read shows no state.

**Raise these together** when you switch large uploads on, or uploads die before EDDI can say why:

| Setting | To at least | Why |
| --- | --- | --- |
| `eddi.attachments.large.max-size-bytes` | The largest file you accept, above `eddi.attachments.max-size-bytes` | The switch |
| `quarkus.http.limits.max-body-size` (60M) | The large limit plus 1 MB | The HTTP layer refuses a larger body with a bare `413` first; a WARN at startup names both settings when it is too small. `RequestBodyLimitGuard` raises the attachment route's own limit to the large limit plus 1 MB of multipart framing, for `POST` on that route only |
| The body limit of the ingress or proxy in front of EDDI. Helm chart with ingress-nginx: `ingress.proxyBodySize` (60 MB) | The same as `quarkus.http.limits.max-body-size`, e.g. `513m` | The proxy refuses a larger body with its own `413`, and EDDI never sees the request. ingress-nginx allows 1 MB where nothing is set |
| `eddi.attachments.max-total-bytes-per-user` (1 GiB) | A few large files | Large files count here |
| `eddi.attachments.large.work-dir-max-bytes` (4 GiB) and the disk behind `eddi.attachments.large.work-dir` | Several large files, never less than one plus 64 MiB | Downloads by URL and processing copy files here, and reading a PDF takes 64 MiB besides the copy; a WARN at startup says so when it holds less |
| The disk behind `quarkus.http.body.uploads-directory` | The large limit × concurrent uploads | The HTTP layer spools every multipart body there **before** EDDI sees it — and before the conversation's owner is checked — outside the work directory's budget. In Kubernetes, size the pod's ephemeral storage for it ([Helm values](kubernetes.md#large-uploads-helm)) |

```properties
eddi.attachments.large.max-size-bytes=536870912
quarkus.http.limits.max-body-size=513M
eddi.attachments.max-total-bytes-per-user=4294967296
```

Every node of a cluster must run this release or later before large uploads are switched on: an older node reads a file in a blob backend as empty.

An unknown `storageRef` answers `404` (`ATTACHMENT_NOT_FOUND`), and so does a blob the conversation may not access — with the identical body, so a caller cannot use the endpoint to learn whether someone else's reference exists, and no response names the owning conversation. The same holds inside a conversation: a `storageRef` that cannot be read is noted in `attachments:errors` and told to the model with one fixed reason ("it does not exist or is not part of this conversation").

When the store fails, listing, downloading, reading the structure and deleting answer `500` (`ATTACHMENT_STORE_ERROR`); when it could not be checked whether the user still belongs to the team a document comes from, downloading and reading the structure answer `503` (`UNAVAILABLE`). A `HEAD` request answers with the headers of the download, `Content-Length` included.

Text the engine inlines from an attachment (text files, extracted PDF text) is third-party data: it is wrapped in the same `[retrieved context …]` envelope as retrieved (RAG) context, and the file name and media type shown in front of it are stripped of line breaks, control characters and brackets and capped at 100 characters.

The returned `storageRef` can then be used in subsequent conversation turns by setting it as the `storageRef` field in an attachment context key. It takes precedence over `url` and `data`, and the authoritative `mimeType` and `sizeBytes` are resolved server-side from the store, so they need not be supplied:

```json
{
  "attachment_0": {
    "type": "object",
    "value": { "storageRef": "3f2b9c1e-6d4a-4f0e-9b7a-2c8d5e1f0a93", "fileName": "report.pdf" }
  }
}
```

The `storageRef` is a random UUID — unguessable, and only readable from the owning conversation or one it was explicitly granted to. A blob that records no owning conversation (one stored by a release that predates attachment ownership) cannot be read through a conversation unless that conversation was explicitly granted access to it, on either backend: ownership that cannot be established is refused rather than assumed, while an explicit grant still applies. It can still be deleted by its `storageRef`, because deleting discloses nothing and refusing it would leave data no erasure could remove. Deleting a conversation, and a GDPR erasure, remove the blobs that record that conversation as their owner; an ownerless blob records none, so they do not reach it (as before). The storage backend (GridFS or PostgreSQL) is selected automatically based on the configured datastore.

**Grants are stored on their own**, in the `attachment_grants` collection (MongoDB) or table (PostgreSQL), one row per blob and grantee conversation. Deleting a blob deletes the grants on it. Deleting a conversation, and a GDPR erasure, also delete the grants that conversation *held* on other conversations' blobs, so grants no longer pile up on a shared file after its readers are gone. Grants used to live on the blob itself (`metadata.grants` on MongoDB, the `grants` column on PostgreSQL). For one release EDDI writes both shapes and accepts either one, so a cluster in a rolling upgrade works in both directions. On every start a background pass copies the old grants over in batches. It is a catch-up: a node of the previous release can still write an old-style grant during the upgrade. The pass skips grantees that no longer exist, removes grant rows whose blob is gone, and continues from where it stopped if a start cuts it short. When a whole pass finishes without a failed lookup, it is recorded in the migration log under `attachment-grants-backfill-complete`. That record does not prove that no old-style grant can still appear: a node of the previous release can write one afterwards. A later release may stop reading the old shape only after it has run this copy once more, with every node upgraded. Include `attachment_grants` and `attachment_grants_backfill` in backups.

#### Content check

The declared type is checked against the file's content. Images and PDFs must carry their signature (a "PNG" without one is refused). Text declared as a text type — `text/*`, JSON, XML, YAML, CSV — is accepted when it reads as text (no NUL bytes, almost no control characters), whatever short signature it happens to start with: a CSV whose first column is `BMI` starts with the bitmap magic `BM`, and Markdown can quote `%PDF-1.7`, and neither is an image or a PDF. A real binary declared as text is still refused. A part sent with no type, or with the generic `application/octet-stream` (what many HTTP clients send for a file whose type they do not know), claims nothing the content could contradict: it is accepted and stored under the type its signature gives, so a PNG uploaded that way is stored as `image/png`. Only a specific type that contradicts the content is refused.

#### Quotas

| Quota | Default |
|---|---|
| `eddi.attachments.max-per-conversation` | 50 files |
| `eddi.attachments.max-total-bytes-per-conversation` | 100 MB |
| `eddi.attachments.max-per-user` | 500 files |
| `eddi.attachments.max-total-bytes-per-user` | 1 GiB |

The per-user quotas count every blob owned by the conversation's **owner**, across all of their conversations — an admin uploading into a user's conversation fills that user's quota. A group discussion's inline files count too: they are stored under the discussion's owner (before this, they were stored without one, so no per-user quota counted them). Blobs stored before the owner was recorded on them (earlier releases) do not count towards it. Both are on by default (they used to be off, so one user could fill the store alone); set either to `0` to disable it.

Quotas are enforced atomically: the usage is counted and the blob stored under one lock per scope — a transaction-scoped advisory lock on PostgreSQL (`hashtextextended`, so PostgreSQL 11 or newer), a lease document in `attachments.quota_locks` on MongoDB — so concurrent uploads cannot each see room and together overshoot the limit. A write that runs too long to hold that lock (a [large upload](#large-uploads), a background job's output) instead holds a **quota reservation**, which counts toward the same quotas until its file is stored, it is given back, or it expires by the database's clock (at most 24 hours); deleting the conversation deletes its reservations. Reservations live in `attachment_reservations` (a table on PostgreSQL, a collection with a TTL index on MongoDB). Every write takes its locks in one order — conversation, then user, then team, then the uploaded file — so no two can wait on each other. A refusal is a `400` with `"code": "ATTACHMENT_REJECTED"` and `"quota": "conversation"` or `"user"`, counted on `eddi_attachments_quota_rejected_total{scope}`.

| Response Code | Meaning |
|---|---|
| `201` | File stored successfully |
| `400` | No file provided, file exceeds `eddi.attachments.max-size-bytes`, the content does not match the declared type, or a quota is full (`quota` names which) |
| `413` / `411` | The request body passed the HTTP body limit, or arrived without a `Content-Length`. The limit is `eddi.http.limits.default-max-body-size`, raised automatically to fit an attachment at `eddi.attachments.max-size-bytes` base64-encoded — so raising the attachment limit raises it too, up to `quarkus.http.limits.max-body-size` (60 MB), which it cannot exceed. Above about 44 MB of attachment, raise that ceiling as well; a WARN at startup names the value needed. See [configuration-reference.md](configuration-reference.md#security--authentication) |
| `500` | Storage or I/O error (`ATTACHMENT_UPLOAD_FAILED`): the file was not refused and may be sent again |

#### Derived files

The store can also hold **derived files**: views EDDI makes of an uploaded file, such as a PDF's structure, the text of a page window, an extracted image or a page-range slice. Two are created so far: a PDF's **structure** (its chapters and their page ranges), stored the first time a part of the PDF is resolved, and a **page-range slice**, the PDF of a part sent to a document-capable model (see [Sending part of a file](#sending-part-of-a-file)); the other kinds arrive with the document features, which are off by default. What is already true:

- **A derived file belongs to the uploaded file's owner**, never to the conversation whose work produced it. When a group member reads a file shared with it and EDDI extracts a chapter, the extract belongs to the file's owner, any reader of the file can read it, and it is not deleted with the member.
- **Access is decided on the uploaded file.** Whoever may read the file may read every view of it; a grant is always on the uploaded file. A conversation that may not read the file is told a view of it does not exist.
- **It dies with the file.** Deleting an uploaded file, its conversation or its user (GDPR erasure) deletes every view of it.
- **Listings and file counts see uploaded files only.** A derived file never appears in the conversation's attachment list and never counts toward `max-per-conversation` or `max-per-user`.
- **Only media count toward the byte quotas.** Extracted images, tables, audio and embedded files count toward the owner's byte quotas (`max-total-bytes-per-conversation`, `max-total-bytes-per-user`). Text views (structure, page text, summaries, descriptions) and slices do not: reading a file's text, possibly as a grantee, must never use up its owner's upload quota. Media extracted by a grantee is charged to the owner like any other, within the per-file media caps below. They are bounded per uploaded file instead:

| Per uploaded file | Default | What happens at the limit |
|---|---|---|
| `eddi.attachments.derived.max-per-source` | 200 | Images, tables, audio and embedded files together; the next one is refused |
| `eddi.attachments.derived.max-total-bytes-per-source` | 50 MB | The same four kinds, in bytes; refused |
| `eddi.attachments.derived.max-text-bytes-per-source` | 200 MB | Text views together; refused |
| `eddi.attachments.derived.max-slices-per-source` | 20 | Page-range slices, a rebuildable cache: the least recently used is deleted to make room |
| `eddi.attachments.derived.max-slice-bytes-per-source` | 50 MB | Slices in bytes; the least recently used are deleted to make room |

Identical bytes stored twice for the same owner and uploaded file are kept once; two owners with the same file share nothing. Counted on `eddi_attachment_derived_stored_total{kind}` and `eddi_attachment_derived_bytes_total{kind}`.

---

## Context Key Format

Attachment context keys must match the pattern `attachment_*`:

| Key | Valid? |
|---|---|
| `attachment_0` | ✅ |
| `attachment_screenshot` | ✅ |
| `attachment_` | ✅ |
| `image_0` | ❌ (wrong prefix) |
| `attachment` | ❌ (no suffix) |

### Required Fields

| Field | Required | Description |
|---|---|---|
| `storageRef` | One of storageRef/url/data | Reference to a previously uploaded blob (see Path C) |
| `mimeType` | Yes, unless `storageRef` is used | MIME type (e.g., `image/png`, `application/pdf`) |
| `url` | One of storageRef/url/data | External URL reference |
| `data` | One of storageRef/url/data | Base64-encoded content |
| `fileName` | No | Original filename (for metadata/logging) |

`storageRef` has the highest precedence; if both `url` and `data` are present, `url` takes precedence.

### `inputFiles` is not accepted

Older clients sent files as a context entry `inputFiles` — a list of `{"type": "image", "url": "…"}`. That key is refused with `400 INVALID_CONTEXT` on every conversation endpoint: its URLs reached the model with no check at all, and some model clients (Ollama's, for one) fetch a content URL from inside the EDDI server. Send each file as an `attachment_<n>` entry instead, with a `url`, inline `data` or an uploaded `storageRef`. Conversations stored with `inputFiles` still load; their files show in the conversation log as links (http and https only) and are no longer sent to a model.

The rest of a turn's context is limited in size (100 entries, 200,000 characters per value, 500,000 in all — see [Passing Context Information](passing-context-information.md#size-limits)); the inline `data` of an attachment entry does not count towards it.

### Sending part of a file

A `storageRef` attachment of a PDF may name a part of the file instead of all of it, with three optional string fields:

| Field | Example | Meaning |
|---|---|---|
| `pages` | `"12-19"` | First and last page, 1-based, inclusive. **Authoritative.** |
| `unit` | `"u3"` | A chapter label, as an agent's document tools number the file |
| `split` | 16 hex characters | The hash of the split configuration the `unit` label belongs to |

```json
{
  "input": "Summarize this chapter",
  "context": {
    "attachment_0": {
      "type": "object",
      "value": { "storageRef": "6560a1b2c3d4e5f6a7b8c9d0", "pages": "12-19" }
    }
  }
}
```

**Pages win.** A chapter label means something only for one way of cutting a file: two agents with different split settings number the same PDF differently. So:

- With `pages`, those pages are used. They are checked against the document and never re-derived from `unit` or `split`, which travel along as labels.
- With only `unit`, the label is turned into pages once, when the turn arrives, by the deployment's split (`eddi.documents.defaults.split.*`, else the built-in one — not the agent's own `split` block: no task is known yet at intake), and the attachment then carries pages and split. A client that needs a stable part should send `pages`.
- A `unit` with a `split` hash from another split and no `pages` is an error ("this chapter id belongs to a different split of the file; send pages"). EDDI never guesses which chapter was meant.
- An unknown unit, pages outside the document, a malformed range, or a part of a file that is not a PDF is an error too.

An error is reported in the turn's `attachments:errors` note, the turn continues, and the attachment is dropped: a part that cannot be resolved is **never sent as the whole file**. A part counts as one attachment against `eddi.attachments.max-per-turn`, so five parts of one file use the five slots.

Resolving a `unit` reads the PDF's structure once and keeps it as a derived file of the PDF (see [Derived files](#derived-files)), owned by the PDF's owner and deleted with it. A node-local cache of 30 minutes sits in front of it; the cache is never trusted for access, which is checked on every request.

#### What the model receives

Only the selected pages, never the rest of the file:

| Model | Sent |
|---|---|
| Reads PDFs natively (see [LLM Multimodal Support](#llm-multimodal-support)) | A one-line header naming the file, the unit (if any) and the pages, then a **PDF of only those pages** |
| Does not, or the PDF of those pages is too large | The same header, then **those pages' text**, capped like any extracted PDF text (`eddi.attachments.extraction.max-chars`) and to at most `eddi.attachments.extraction.max-pages` pages; a longer range is cut, and the header names the pages read "of the requested" range |
| The agent takes images from documents (`documents.images.mode`), or asks for `documents.unitForm: BLOCKS` | **Text and figures in reading order** instead of the text (with `BLOCKS`, instead of the PDF as well) — see [Document Handover → How a part reaches the model](document-handover.md#how-a-part-reaches-the-model) |

```
[Attachment report.pdf — u3, p.12–19 (application/pdf) — only pages 12–19 of the file, sent as a PDF of those pages]
<PDF of pages 12–19>
```

- **The pages' PDF is built from the stored file** by copying those pages into a new document; links to other pages and the tagged structure (accessibility tags) are dropped. Copying is checked against the extraction time limit before each page and before the PDF is saved. Everything the pages use (fonts, images) comes along, so in a file whose pages share large resources the PDF of a few pages can be nearly as large as the file. Building stops as soon as the output passes the per-file limit or what is left of the request's attachment budget, whichever is less, and the pages' text is sent instead, with a note in `attachments:errors`.
- **Limits.** `eddi.attachments.max-forward-bytes` (10 MB) applies to the pages' PDF, not to the file: a 30 MB file can send a 2 MB chapter. `eddi.attachments.max-forward-aggregate-bytes` (20 MB) is charged the pages' PDF; a part that no longer fits what is left of it is sent as text. The text is not charged.
- **Kept for reuse.** The pages' PDF is stored as a derived file of the PDF (kind `PDF_SLICE`), so the next request for the same pages reuses it. It is a rebuildable cache: it counts toward no quota, and the per-file slice limits below evict the least recently used one. When the store will not keep it, it is sent anyway.
- **Failures never widen the part.** A part whose pages cannot be read, a range outside the document or a file that cannot be loaded ends in a note naming the part, not in the whole file.
- **A file withheld on an earlier turn stays withheld.** When an input guardrail refused the turn a file arrived with, attaching it again later — whole, or naming a part of it — sends nothing, on that turn and on every later one: such a turn does not release the file. Only a turn that accepted the file before the refusal keeps it sendable.
- **A group discussion resumed after a HITL pause keeps its parts.** The discussion stores the list of its shared files with their parts (`attachmentSelectors` on the group conversation document), and a resumed discussion rebuilds its files from that list: its own uploads and the files and parts passed to it by reference, in their order. A member whose first turn comes after the resume receives the same pages as one before it. A file the discussion can no longer read is left out, never replaced by the whole file. A discussion stored before this release has no list and rebuilds only the files it owns, as whole files.
- **Only on the turn it arrives.** Like a whole PDF, a part is sent on the turn it is attached and not again on later turns; only images are re-sent on later turns.

An attachment without `pages`, `unit` or `split` is sent exactly as before.

---

## Multiple Attachments

Send multiple attachments by incrementing the key index:

```json
{
  "attachment_0": {
    "type": "object",
    "value": { "mimeType": "image/png", "url": "https://example.com/page1.png" }
  },
  "attachment_1": {
    "type": "object",
    "value": { "mimeType": "image/png", "url": "https://example.com/page2.png" }
  }
}
```

All attachments are forwarded to the LLM in a single multimodal user message — at most `eddi.attachments.max-per-turn` of them (default `5`; non-positive means unlimited). Extras are dropped with a note in `attachments:errors`.

---

## LLM Multimodal Support

`AttachmentForwarder` is the single place an attachment becomes langchain4j
`Content` on the outgoing user message. For each attachment it resolves the
bytes from whichever source supplied them (stored blob, URL, inline base64)
under uniform per-file and aggregate byte caps, asks `ModelCapabilityService`
what the configured provider/model can actually accept, and emits accordingly:

| MIME Type | Model has the capability | Model does not |
|---|---|---|
| `image/*` | `ImageContent` — the URL is passed through when the provider fetches URLs itself, otherwise the bytes are downloaded and inlined as base64 | Metadata note |
| `application/pdf` | Native `PdfFileContent` | PDFBox text extraction, inlined as `TextContent` |
| `application/pdf`, a part of a stored file ([Sending part of a file](#sending-part-of-a-file)) | A header `TextContent`, then a `PdfFileContent` of only those pages | Those pages' text, inlined as `TextContent` |
| `application/pdf`, a whole stored file too large to send ([Large documents: cards](#large-documents-cards)) | A card: name, size, pages, processing state, outline, the document tools — the file is never loaded | The same |
| `audio/*` | `AudioContent` | Metadata note |
| text-like (`text/*`, JSON, XML, CSV, YAML) | Decoded and inlined as `TextContent` — **no capability required**, so this works on every model | — |
| Anything else | Metadata note pointing the model at the `readAttachment` tool | Metadata note |

Note the difference between the last two rows: a CSV is *read* into the prompt,
whereas a `.zip` is only *announced*. The metadata note looks like this:

```
[Attachment: archive.zip (application/zip, 15240 bytes)]
```

**Nothing is dropped silently.** Text extracted from a PDF is persisted to the
`attachments:extracts` memory key so later turns can stitch it back into the
history, and every drop, cap-skip and capability gate is appended to
`attachments:errors` — which is where to look first when a model claims it
cannot see a file you attached.

### Observability

| Metric | Type | Meaning |
|---|---|---|
| `eddi.attachment.forwarded` | Counter | Attachments converted to `Content` |
| `eddi.attachment.reinlined` | Counter | Extracted text stitched back into conversation history |
| `eddi.attachment.errors` | Counter | Drops, cap-skips and capability gates |

---

## Routing with Behavior Rules

Use `contentTypeMatcher` to create different workflows based on attachment type:

### Route Images to Vision Agent

```json
{
  "name": "Image received",
  "actions": ["analyze_image"],
  "conditions": [
    {
      "type": "contentTypeMatcher",
      "configs": {
        "mimeType": "image/*",
        "minCount": "1"
      }
    }
  ]
}
```

### Route PDFs to Document Processor

```json
{
  "name": "Document received",
  "actions": ["process_document"],
  "conditions": [
    {
      "type": "contentTypeMatcher",
      "configs": {
        "mimeType": "application/pdf",
        "minCount": "1"
      }
    }
  ]
}
```

### Require Specific Attachment Count

```json
{
  "name": "Comparison ready",
  "actions": ["compare_images"],
  "conditions": [
    {
      "type": "contentTypeMatcher",
      "configs": {
        "mimeType": "image/*",
        "minCount": "2"
      }
    }
  ]
}
```

---

## Template Access

`{memory.current.attachments}` renders as an empty string. Attachments are written to the current step's data store under the `attachments` memory key (`storeData`), while `{memory.current.*}` resolves against the step's `ConversationOutput` — a different map.

The `attachment_*` **context** keys are a different matter: `MemoryItemConverter` publishes the request context into the template model, so `{context.attachment_0.mimeType}`, `{context.attachment_0.url}` and `{context.attachment_0.fileName}` do resolve for attachments supplied that way.

To act on attachments, read the `attachments` memory key from a task, or match on them declaratively with `contentTypeMatcher` in a behavior rule.

---

## Group Conversations

Group discussions accept inline data and hosted URLs on `POST /groups/{groupId}/conversations`. Inline data is stored in the blob store owned by the group conversation and counted against the discussion's owner, so the same quotas apply as to a 1:1 upload: `eddi.attachments.max-size-bytes` per file, `max-per-conversation` and `max-total-bytes-per-conversation` for the discussion (checked from the request before anything is decoded or stored), and the per-user quotas (checked atomically when the files are stored). A refusal is a `400` (or a `group_error` event on the `/stream` variant), and nothing from the refused request is kept. Hosted `url` references pass through. A bare `storageRef` is not accepted from a client: only a nested group passes references down, and only those its parent discussion can read.

The MCP tools take the same entries in an `attachments` argument: `talk_to_agent` and `chat_with_agent` send them as the turn's `attachment_*` context (a `storageRef` the conversation can read included), and `discuss_with_group` applies the group rules above and refuses a `storageRef` with an error. See [MCP server → Sending files](mcp-server.md#sending-files-attachments).

Deleting a discussion (`DELETE /groups/{groupId}/conversations/{id}`) deletes its blobs, and a GDPR erasure of the owner reaches them — see [gdpr-compliance.md](gdpr-compliance.md).

Each member's private conversation is granted access on its **first** turn and receives the files as `attachment_*` context; from there everything on this page applies unchanged. Later turns rely on the member's own history plus the auto-enabled `readAttachment` tool, so a member does not lose the file after phase one.

Two group-specific bounds: the per-turn cap (`eddi.attachments.max-per-turn`) applies per **member turn**, and anything dropped is reported in that member's `attachments:errors`, not in the group transcript. See [group-conversations.md → Attachments](group-conversations.md#attachments).

## Sharing between agents — the rule

Every path that hands a stored file from one conversation to another follows one rule, implemented once in `AttachmentShareService` (`engine/attachments`). Delegation — `converse_with_agent` with its `attachments` argument, see [Handing files to a delegated agent](#handing-files-to-a-delegated-agent) — calls the full service; the nested-group pass-through above uses only its read check (rule 3) and is neither metered nor audited as a share.

1. **A model names files; it never holds a reference.** What a conversation's model may name is its **listing**: the files it owns or was granted (`listAccessible`), minus the withheld files: those of an earlier turn whose input was blocked or redacted, and those of the current turn when an earlier LLM task of it blocked the input or did not screen it (its spend was refused) — a turn whose input was only redacted keeps its files for the rest of that turn. The first turn a file arrived with decides: a file withheld there stays withheld when a later turn names it again, whole or as a part, and a file the model was given on an accepted turn stays available. `readAttachment` and the forwarding of a part of a PDF follow the same rule. What a refused turn attached can be a stored view of a file (a slice, say); its root is then withheld too, and for a turn stored before the root was recorded on it the attachment store is asked. **When the store cannot answer, every file is refused**, because none is known to be clear of the refused one: `listAttachments`, `readAttachment`, the document tools, sharing, sending files to an A2A peer and the library tools each say it could not be checked just now and to try again, and the next call asks the store again. Each entry is shown by its file name — `(unnamed)` for a file stored without one, never the `storageRef` — and can also be named by its 1-based number. A file or part gets the next free number when a tool first lists it (files listed for the first time together are numbered by name, then by reference) and keeps it for the whole conversation: on later turns, after an undo and after a pause for approval. The listing is in number order, so a file added or granted later comes last and shifts nothing. A number whose file is gone or withheld is refused and never given to another file. The same holds for a number two files got, which can happen when turns of one conversation run at once on nodes cut off from each other ([`eddi.cluster.degraded.turns=local`](clustering.md)): once both turns are stored, that number is refused. A file this leaves without a number gets a new one; a file that also has another, undisputed number keeps that. A name that matches several files is refused with their numbers; a name that is not in the listing is `not found`, whether the file exists elsewhere or not at all.
2. **Server code picks both ends.** The source is the conversation the tool is bound to; the target is a conversation server code created for the share. Neither comes from a model or from client context.
3. **The listing is checked, not trusted.** It must have been built for the source conversation; a withheld file is never shared, even from a listing assembled by hand; and the source must still be able to read the file when it shares it (owner or grantee). Each of these refusals reads `not found` and names no file. A grantee may share a file onward, within the hop limit.
4. **Limits**, set by the caller from the agent's configuration: files per share, shares per turn (one count for the whole turn, whatever the number of tool assemblies), allowed MIME types and the hop limit. A refused file uses up no slot.
5. **What a share does:** it grants the target conversation read access to the file's root — so the receiver can read the whole file with `readAttachment` — records an audit entry in the **source** conversation's ledger (`taskId` `attachment.share`: target conversation and agent, reason, MIME type, size; no bytes, no file name), and counts the metrics below. The tool that shared stores a row per file under the step key `attachments:shared` (file name, target agent, reason — no references).
6. **Parts of a file.** `report.pdf#u3` (a unit) and `report.pdf#p4-9` (pages) name a part of a listed PDF. Before it is shared, a unit is turned into pages by the sharing agent's split, and given pages are checked against the document; the receiver gets those pages, whatever its own split ([Sending part of a file](#sending-part-of-a-file)). The grant is still on the whole file: **a receiver of a part can read the whole file with `readAttachment`**; the part limits what is sent, not what may be read. A part that cannot be resolved is refused with the reason and grants nothing. Parts and views an agent's tools record on the conversation's steps (a unit read with `readDocumentUnit`, see [Document Handover](document-handover.md)) are listed too, as `report.pdf — u3, p.12–19` (or the view's file name), when their file is listed; `listAttachments` shows them, numbered with the rest. A file whose name itself contains `#` is still found by its exact name.

| Metric | Tag | Meaning |
|---|---|---|
| `eddi_attachment_shared_total` | `path` (`delegation`, `group_task`, `group_share`, `handoff`, `a2a_outbound`, `mcp`, `nested_group`, `group_delegation`) | Files shared |
| `eddi_attachment_share_refused_total` | `reason` (`not_found`, `ambiguous`, `part`, `part_invalid`, `mime_type`, `depth`, `files_per_share`, `shares_per_turn`, `target`, `grant_failed`, `unavailable`, `unreachable` for a store that did not answer) | Share requests refused |

Granting is idempotent on both stores (MongoDB adds to a set, PostgreSQL appends only when absent), so sharing the same file twice leaves one grant.

## Handing files to a delegated agent

An agent whose LLM task sets `documents.sharing.delegation: true` can hand files of its conversation — whole, or a part such as `report.pdf#u3` — to another agent: `converse_with_agent(agentId, message, conversationId, attachments)`, where `attachments` lists the file names of the conversation's files, as `listAttachments` shows them. (Numbers are accepted too: `listAttachments` numbers its files, and a number is how two files of the same name are told apart; a refusal for an ambiguous name offers the numbers. A file keeps its number for the whole conversation, in every tool: a file added later gets the next number, wherever its name sorts, and the number of a file that is no longer available is refused and not given to another file. A text that is the name of one file and the number of another picks neither, in every tool: if a file is itself named `3` and number 3 of the list is a different file (or one that is gone), the argument `3` is refused, so a file cannot take over a number by its name. The refusal says which number the file called `3` has; the other file is named by its file name.) The delegate's conversation is granted each file and receives it on the message turn as `attachment_<n>` = `{storageRef, fileName}` (a part also carries `pages`, `unit` and `split`) — the stored-reference form a client uses — so from there everything on this page applies to it unchanged: MIME and size come from the store, `eddi.attachments.max-per-turn` and the forward caps apply, and the delegate gets `readAttachment`.

Files go only to the conversation the call starts, or to one this conversation started earlier; a file the delegate received can be handed on again until `documents.sharing.maxDepth` hops — the stricter of the delegate's own limit and the one the file arrived with, so no delegate carries a file further than the agent that first shared it allowed. The configuration, the limits and the rules are in [langchain.md → Handing files to a delegated agent](langchain.md#handing-files-to-a-delegated-agent).

## Architecture Notes

- **No inline storage**: Attachment payloads are never stored inline in conversation memory documents. Only metadata references are persisted.
- **Transient base64**: The `base64Data` field is `transient` — it exists only during the pipeline turn. For persistence, use the upload endpoint with `IAttachmentStore`.
- **DB-agnostic**: The `IAttachmentStore` SPI supports MongoDB (GridFS) and PostgreSQL (bytea) implementations; files larger than `eddi.attachments.max-size-bytes` keep their bytes in a blob backend ([Storage backends](#storage-backends)).
- **GDPR cleanup**: `IAttachmentStore.deleteByConversation()` removes all attachments when a conversation is deleted, with every derived file of them.
- **Lineage**: a derived file is a row (PostgreSQL) or GridFS file (MongoDB) of the same store with `root_ref` / `metadata.rootRef` naming the uploaded file, and its owner fields copied from it when it is written. The store announces every deleted uploaded file as a CDI event, `AttachmentRootDeleted`, so caches and jobs keyed by that file can clean up; it fires once per file, from the delete that removed it, even when two deletes race; a file that moves into a library is announced as `AttachmentOwnerChanged` ([Library documents](#library-documents)). The new columns are additive (`ADD COLUMN IF NOT EXISTS` / new metadata fields, no backfill): `owner_key` empty reads as the conversation id, `page_count` empty as unknown.

## Storage backends

Each attachment store is a **metadata layer** (owner, grants, quotas, lineage, and where the bytes are) over the bytes themselves. Up to `eddi.attachments.max-size-bytes` (20 MB) the bytes stay where they have always been: the `attachments` GridFS bucket on MongoDB, the `data` column on PostgreSQL. Larger files go to a **blob backend**, which stores them chunk by chunk and never holds a whole file in memory:

| Backend | Database | Where the bytes go |
|---|---|---|
| `gridfs` (MongoDB default) | MongoDB | Its own GridFS bucket, `attachment_blobs` |
| `pg-chunks` (PostgreSQL default) | PostgreSQL | Rows of `eddi.attachments.blob.pg-chunks.chunk-bytes` (4 MiB) in `attachment_chunks` |

`eddi.attachments.blob.backend` picks one (`auto`, the default, takes the database's own). A backend that cannot run on the configured database fails startup with the reason; `s3` and `pg-largeobject` are planned and refused as not available in this version. Every file records the backend its bytes went to, so changing the setting affects new files only. Keys in a backend are random and carry no user, team or file name.

**Large files arrive only through [large uploads](#large-uploads)**, which are off by default; until they are switched on every file is at most `eddi.attachments.max-size-bytes` and is stored inline exactly as before.

What the stores guarantee for large files:

- **Reading.** `IAttachmentStore.load` returns a file's bytes as one array only up to `eddi.attachments.max-size-bytes`; above it, it refuses with `AttachmentTooLargeForMemoryException` — judged on the file's size, so an inline file above a limit lowered later is refused too. Larger files are read as a stream (`open`, `openRange` for a byte range) or copied to a file of the store's naming in a work directory (`materialize`). A file whose bytes the backend cannot deliver is a store error, never "not found". Asking for a PDF's structure (`DocumentStructureService`) builds it from the whole file in memory, so a PDF above the guard whose structure was never stored is refused as unreadable ("too large to read its structure"), not as "not found"; a structure already cached or stored is still served.
- **Writing.** A streamed upload holds its quota with a [quota reservation](#path-c-file-upload) taken before the first byte, so the write holds no lock while it streams. The declared type is judged on the first 8 KiB, the SHA-256 is computed while the bytes stream, and a stream longer or shorter than declared is refused. Any failure leaves no file and no bytes behind, with one exception: when the store cannot tell whether the file's record was written (a write whose reply was lost, or a delete that failed), the bytes are left to the tombstone sweep, which deletes them only if no file names them, so a file that was recorded stays whole and readable.
- **Large uploads and quotas.** A large upload (`QuotaMode.LARGE_PER_USER`) is exempt from the per-conversation **byte** quota and counted against its user's byte quota (`eddi.attachments.max-total-bytes-per-user`) instead; it still counts toward the conversation's file count, and it needs a known user.
- **Deleting.** A file's row and a record of its bytes go together; the bytes are then deleted from the backend. If the backend cannot delete them at once, the record — a **tombstone** — stays, and a later delete or upload retries it (a few at a time, so nothing has to be scheduled). An upload whose writer stopped half-way leaves a tombstone too, which becomes due a minute after the upload's reservation (`eddi.attachments.blob.upload-ttl-seconds`, 1 h) has run out. `IAttachmentStore.pendingTombstones` counts what is still waiting, so an erasure can report it as pending. The sweep has no scheduler: it runs only as part of a later streamed upload or a delete of a large file, so bytes whose record is already gone (the last large file was deleted and the backend refused, or the writer died) wait for one of those. Retrying that delete finds nothing left to delete and does not trigger the sweep. Retrying the conversation's erasure sweeps that conversation's tombstones even when no attachment records remain, and fails with an incomplete erasure until none are left. So `pendingTombstones` can stay above zero until the next large upload or delete. A failed backend write is cleaned up the same way: if the backend also refuses to discard what it had written, the bytes stay as a tombstone before any attachment record exists. The `eddi_attachment_blob_tombstones_total` meter is a cumulative count of failed immediate blob discards, not of files deleted; it never goes down when a sweep succeeds. `pendingTombstones` is the current backlog.

A node of an earlier release reads a file stored in a blob backend as empty. That cannot happen before large uploads are switched on, which needs every node on this release or later.


## Large documents: cards

PDFs are read a few at a time on threads of their own, one fewer per user than there are. A turn waits up to 30 seconds for one and is then told to try again; an upload waits up to 15 seconds and is otherwise stored without its page count. A PDF whose objects would take too much memory is refused, see [Security → Uploaded PDFs: what the objects take](security.md#uploaded-pdfs-what-the-objects-take).

A whole stored PDF is sent as a **card** instead of the file when it is larger than `eddi.attachments.max-size-bytes` (any agent), or when the agent has the document tools (`documents.structure` not `OFF`) and the PDF is over its `documents.large` threshold (80 pages or 10 MB by default; the operator sets both with `eddi.documents.large.threshold-pages` and `.threshold-bytes`, and a designer may only lower them). An agent without the document tools gets a fixed note for a file too large to load, naming no tool; for any other file an agent that configured nothing keeps today's forms. `readAttachment` answers a PDF too large to load with the same card; other files keep its streamed read up to 32 MB. The forwarder decides on the stored size and the recorded page count only, so a card never loads or opens the file. Details, the status step data and the `attachment_progress` event: [document-handover.md → Large documents: cards and status](document-handover.md#large-documents-cards-and-status).

`GET /conversations/{conversationId}/attachments/{storageRef}/structure` returns where the document's background reading stands:

```json
{
  "fileName": "manual.pdf", "mimeType": "application/pdf", "sizeBytes": 31457280, "pageCount": 1200,
  "state": "running", "message": "being read in the background: 300 of 1200 pages read.",
  "pagesDone": 300, "pagesTotal": 1200, "failedWindows": [],
  "outline": [{ "title": "Introduction", "firstPage": 1, "lastPage": 12 }],
  "units": []
}
```

`state` is `not_started`, `queued`, `running`, `ready`, `partial`, `failed`, `cancelled` or `unavailable`; `units` (under the deployment's split) are filled once the structure is stored. The endpoint reads only what is stored and never opens the file, carries no storage reference of the file or its parts, answers `404` (`ATTACHMENT_NOT_FOUND`) to a conversation that may not read the file exactly as for a missing one, and `400` (`NOT_A_PDF`) for another type.

## Large documents: how they are read

A PDF larger than `eddi.attachments.max-size-bytes` is never read into memory. It is copied to disk, and PDFBox reads that file **one window of pages at a time**. This is the machinery the background processing of large documents uses; large files arrive through [large uploads](#large-uploads).

- **Work directory.** The file is copied to `eddi.attachments.large.work-dir` (by default `eddi-documents` under `java.io.tmpdir`). Each instance works only in its own subdirectory, `node-<eddi.cluster.node-id>`, and holds a lock on it while it runs, so several instances can share one volume. At startup an instance empties its own subdirectory and nobody else's. A second process that finds the lock taken (two instances with the same node id) uses a per-start subdirectory instead and deletes nothing. Directories and copied files are owner-only (`0700`, `0600`) where the file system supports permissions. A subdirectory that is a link, belongs to another user or is writable by others is refused rather than swept.
- **Disk budget.** Bytes are reserved before the first one is copied. The reservation covers the file plus the reader's scratch space and is released when the copy is deleted. `eddi.attachments.large.work-dir-max-bytes` (4 GiB) is the most one instance's directory may hold. A read waits for space, and a file that could never fit is refused with that limit named. Size the volume for at least this much; in Kubernetes that is the pod's ephemeral storage.
- **Windows.** The document is opened afresh for each window of `eddi.documents.structure.window-pages` pages (50) and closed when the window ends, so a later background job can resume from the last window it finished. PDFBox's memory settings bound only its stream cache. The objects it parses and the fonts and images it caches live as long as the document is open, so re-opening is what keeps them from adding up over thousands of pages. The resource cache keeps nothing.
- **Bounds per window, and for the whole read.** Each window has its own decode budget (128 MB), its own deadline (`eddi.documents.structure.window-deadline-seconds`, 90 s) and the same page-tree checks as the upload path. A window that exceeds one of them is refused with a message. The read as a whole has a deadline too (`eddi.documents.structure.read-deadline-seconds`, 600 s), which starts when the read does and covers the raw-byte scan, every window and the outline pass: each window first checks it, then runs to whichever deadline ends first. A read past it is refused with a message asking for fewer pages at a time. The raw-byte scan for compression bombs runs over the file through a small buffer first, as it does over an uploaded array.
- **Images in windows.** When a part read in windows takes its images, what it has taken carries from window to window. An image drawn on pages in two windows is decoded and stored once, and every draw names that one image. The decoding of a part's images is bounded by one decode budget (128 MB) for the whole part, as when the file is read in one piece, not by one per window: past it, the rest of its images become placeholders and the text goes on. Counting a document's images (repeated logos, figures per part) works on a file read in windows too, with the same result.
- **Damaged files.** When a PDF's cross-reference table is broken, PDFBox rebuilds it by scanning the whole file and keeping what it finds, which is the cost this path avoids, and it would happen in every window. Above 4 MB a file is therefore parsed strictly. A file that needs the rebuild is refused with a message asking for a re-saved copy. Smaller files are repaired as before. PDFBox also holds every cross-reference entry in memory in each window, and nothing in PDFBox bounds that, so the parser counts the entries as it stores them and stops at 500,000. Every window is parsed by the same bounded loader as an upload: the objects that object streams declare count toward the same 500,000, a file may chain at most 1,000 cross-reference sections, and a refusal that PDFBox catches and ignores while a window is read still refuses the window. A 40 MB test file with that many entries reads within a 256 MB heap. Every window walks the whole page tree, so a document read this way may have at most 10,000 pages. The page limit is twice the 5,000 pages large documents are planned for.
- **The result is the same.** A manifest built window by window equals the one the upload path builds from the same bytes. The acceptance test reads a 1,200-page, 40 MB PDF to its manifest in a JVM with `-Xmx256m`, and again with a heap smaller than the file.

## Library documents

The store can move an uploaded file into a user's **personal library** (`IAttachmentStore.promote`). The library tools call it — `saveToLibrary`, with `openLibraryDocument` to open a saved document in a later conversation ([Document Handover → The personal library](document-handover.md#the-personal-library)); a user saves, lists, removes, restores and downloads library documents over REST ([Document Handover → The library over REST](document-handover.md#the-library-over-rest)). The rules are fixed here, in both stores:

- **The file moves; nothing is copied.** The file and every derived file of it change owner (owner scope `USER`, owner key the user's personal space) in one step. Views stored later belong to the library too.
- **It leaves its conversation.** The conversation it came from keeps a grant and reads it like any other conversation it was shared with. It cannot delete it (`delete` refuses a library document for every conversation), does not list it among its own files, and deleting the conversation removes only its grant: the document stays in the library.
- **Library quotas of its own.** A library document and its image, table, audio and embedded-file views count against the library (`eddi.documents.library.max-per-user`, 50 documents, and `.max-total-bytes-per-user`, 2 GiB) instead of the conversation's and the user's upload quotas; text views never count. A full library refuses the next document with both numbers and never evicts one.
- **Grants are a ring.** A library document keeps at most `eddi.documents.library.max-grants-per-document` (1,000) grants: past it, the conversation that was given access first loses its grant (opening again does not move its place; the conversation opening it now never loses it) and opens it again when it needs it.
- **Removal is soft first.** A removed document is hidden from the library's listings and its grantees' file lists, keeps counting toward the quota, and can be restored; deleting it for good, by document or for a whole library (erasure), removes its derived files and grants — and, for a whole library, its quota reservations — and announces it as deleted. Retention counts from the last opening (`eddi.documents.library.retention-days`, 365).

Slugs — the last part of a document's name in the library — are unique per library; a taken one gets `-2`, `-3`, …. See [configuration-reference.md](configuration-reference.md) for the properties.

