## 🐛 fix(documents): what the live tests of the team libraries found (2026-12-24)

**Repo:** EDDI (`fix/team-library-live-findings`)

Live tests on MongoDB and PostgreSQL ran the document tools, the team libraries and their operator surfaces. This change repairs what they found in the libraries, the audit endpoints and the deployment files; the background jobs and the drawing of pages are changes of their own.

### Team library records can be read and verified

- **`GET /auditstore/document-library`** (`eddi-admin`) lists the `ai.labs.documents.library` records, newest first, with `actor`, `document` (the storage reference; the server computes the digest a record carries) and `documentId`. The records were written and signed, but no endpoint returned them: they belong to no conversation and no agent. Both stores select before they page. `GET /auditstore/verify/document-library` checks their signatures.
- **`GET /auditstore/verify/admin-actions`** does the same for the administrative actions, which could be listed but not verified.
- The operator agent is not given these endpoints: the records say what people read.

### Smaller repairs

- **Search matches text whatever its Unicode form.** A PDF that stores "é" as a letter and an accent was not found by a query with the single character, and the reverse. Positions and snippets still refer to the document's own text. The same comparison now applies to file names, titles and selectors.
- **An approval that can no longer be carried out names the reason.** Approving `addToTeamLibrary` or a handoff with files after the user left the team answered "the request changed after it was approved". It is refused as before; the answer, the log and the trace now say the user is not a verified member of that team.
- **MCP library tools return ISO-8601 times**, as REST does, instead of numbers, and document that a `limit` of 0 or less is the default.
- **The GDPR export names `teamDocuments` in `omittedCategories`**: files the user contributed to a team's library are not in the export, and it did not say so.
- **One `X-Content-Type-Options` and one `Content-Security-Policy` per response.** A library download, a brand image and an uploaded SVG carried two. The endpoint's stricter policy stays and takes over `frame-ancestors`, `form-action` and `base-uri`; where merging would lose or widen a directive, both policies are kept.
- **Helm chart 3.3.1:** with `ingress.nginxDefaults`, the body limit is 60 MB, what EDDI itself accepts by default. nginx's own 1 MB refused every larger upload. The new value `ingress.proxyBodySize` changes it. **If your controller's ConfigMap allows more than 60 MB, the annotation lowers that for EDDI:** set the value to `""` (no annotation) or to your limit. The same applies to a limit set there below 60 MB on purpose, which the annotation raises. An annotation you set wins, now also when it is `0` or empty and on the `/mcp` Ingress (except `upstream-hash-by` there, which stays on the client address), and a numeric one is rendered as the string Kubernetes requires.
- `docs/metrics.md` lists the refusal reasons it lacked.
- **Review follow-ups.** A character that NFC replaces on its own (a CJK compatibility ideograph) is composed for search also when nothing combines with it. Cutting a snippet off a combining mark no longer splits a surrogate pair, at either end, and semantic search cuts its snippets the same way. The headers stay apart when a policy writes a nonce, a hash or `'strict-dynamic'` in capitals.

### Design decisions

- **The document filter has no index of its own.** The task index already narrows the read to the library's records.
- **`UnicodeText` composes for comparing only.** No stored text, name or offset changes.
- **The refusal reason is asked of the tool's own resolver** (`ToolRequestResolver.refusalReason`), also when its source has withdrawn the tool, so the approval check needs no knowledge of teams.
