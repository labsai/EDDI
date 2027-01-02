## 🔒 fix(security): the Elasticsearch store no longer follows redirects, and two more metadata addresses are refused (2027-01-02)

**Repo:** EDDI (`fix/elasticsearch-redirects-and-metadata-list`)

### What changed and why

- **Elasticsearch vector store.** EDDI checks a knowledge base's `serverUrl`, but Elastic's client
  then followed a `303` from that server to any other host, with the store's `Authorization` header
  and with SSRF protection on. An editor could make EDDI request internal addresses or the cloud
  metadata service, and read the answer of an internal Elasticsearch. EDDI now builds that client
  itself and it never follows a redirect: a `3xx` fails the search or the ingestion.
- **Cohere embeddings** now use the same bounded client as the other HTTP embedding models: the
  endpoint is checked before every request and the response size is capped. That client also names
  "never follow redirects" instead of relying on the JDK default.
- **Cloud metadata addresses.** `fd00:ec2::23` (EKS Pod Identity credentials) and `fd20:ce::254`
  (Google Cloud, IPv6-only instances) are refused always, in URLs and as the address a connection
  reached.
- **Web, PDF and attachment URLs.** A host that does not exist and one that resolves to an internal
  address now get the same answer, so a chat user can no longer test for internal names. The log
  keeps the reason.

### Design decisions

- The other vector stores and embedding models were checked and need no change; the table in
  [Security → DNS rebinding](../security.md#dns-rebinding) says what each client does.
  `VectorStoreRedirectTest` fails when a store or embedding model is added without being classified.
- No upgrade step: the old client did not follow `301`, `302`, `307` or `308` for a search or a bulk
  write, so an Elasticsearch behind a redirecting proxy did not work before either.
- Only the two exact IPv6 addresses are refused, not their prefixes: the check also runs with SSRF
  protection off, where other unique-local addresses stay reachable.

### Left open

- The Elasticsearch, Qdrant and pgvector clients still look their host up again when they connect,
  after the check (DNS rebinding), as documented.

**Files:** [`NoRedirectElasticsearchClient.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/NoRedirectElasticsearchClient.java),
[`EmbeddingStoreFactory.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java),
[`UrlValidationUtils.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/UrlValidationUtils.java),
[`UnreachableTargetException.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/UnreachableTargetException.java)
