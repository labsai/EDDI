## 🔒 fix(security): the Elasticsearch store no longer follows redirects, and more cloud metadata addresses are refused (2027-01-02)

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
- **The checked host is the dialled host.** For `http://8.8.8.8#x.example.com` the address check read
  `8.8.8.8`, while Elastic's and Azure's clients looked up the whole text. An Elasticsearch, Azure
  OpenAI or Vertex AI endpoint with a user name, query or fragment is now refused, when it is saved in
  a knowledge base and when the client is built. Elasticsearch also refuses a path. A Chroma URL with
  these parts is refused when it is saved. A bare host (a MongoDB `proxyHost`, for one) is judged
  whole.
- **Cloud metadata addresses.** `fd00:ec2::/32` (AWS, including EKS Pod Identity credentials),
  `fd20:ce::254` (Google Cloud, IPv6-only instances), `fd00:c1::a9fe:a9fe` (Oracle) and `fd00:42::42`
  (Scaleway) are refused always, in URLs and as the address a connection reached. A trailing dot or a
  zone id no longer gets past the list.
- **Web, PDF and attachment URLs.** A host that does not exist and one that resolves to an internal
  address now get the same answer, also from an API-call tool whose host comes from a template. The
  log keeps the reason.

### Design decisions

- The other vector stores and embedding models were checked and need no change; the table in
  [Security → DNS rebinding](../security.md#dns-rebinding) says what each client does.
  `VectorStoreRedirectTest` fails when a store or embedding model is added without being classified.
- Endpoints with a user name, query or fragment need a change, see
  [Upgrading from 6.5](../upgrading-from-6.5.md#model-and-vector-store-endpoints-hold-only-scheme-host-port-and-path).
  The redirect fix needs one only where a server answers a search with a `303`, which the old client followed: set `serverUrl` to
  the server it points to, without a path. `301`, `302`, `307` and `308` were not followed for a search or a bulk write before, and a
  bulk write behind a `303` was sent on without its body.
- AWS's prefix is refused whole because AWS reserves it. For the other clouds only the exact address
  is: the check also runs with SSRF protection off, where unique-local addresses stay reachable.

### Left open

- The clients of Elasticsearch, Qdrant, pgvector, Azure, Vertex AI and Hugging Face, and the MongoDB
  driver for its `proxyHost`, still look the host up again when they connect, after the check (DNS
  rebinding).
- The time an answer takes can still differ between an unknown and an internal name.
- Not examined: whether the Oracle and Vertex AI chat clients and the telemetry exporters follow
  redirects, and Bedrock `region` and Vertex AI `location` values, which become part of a host name.

**Files:** [`NoRedirectElasticsearchClient.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/NoRedirectElasticsearchClient.java),
[`EmbeddingStoreFactory.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java),
[`UrlValidationUtils.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/UrlValidationUtils.java),
[`UnreachableTargetException.java`](../../src/main/java/ai/labs/eddi/modules/llm/tools/UnreachableTargetException.java)
