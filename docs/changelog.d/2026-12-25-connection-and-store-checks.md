## Connections, vector stores and channel identities: checks made earlier, and said earlier (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/connection-and-store-checks`.

A set of checks that were made too late, or not for every way in, each with the notice that tells the person concerned before a chat fails.

### What changed

- **Vector-store hosts are judged as the address that is dialled.** An IPv6 host and its port were joined without brackets, so the address check read a different address than the client connected to. Every `host:port` in `EmbeddingStoreFactory` is now built by one helper that brackets an IPv6 literal, for pgvector, Qdrant and a MongoDB `proxyHost`, and for the destinations a host-restricted secret is checked against (IPv6 hosts used to be refused there as unparseable).
- **A MongoDB vector store checks the hosts it finds by itself.** The check covered the hosts written in the connection string. The hosts an SRV record names and the members a replica set reports are now checked as the client resolves them.
- **A knowledge base's store grant is asked before anything is opened.** Removing a pgvector knowledge base, and the vector-space check before retrieval, document search and ingestion, read the table's catalogue first and asked the vault grant afterwards. The grant now comes first on every path.
- **Saving a knowledge base needs membership of the spaces it names** (workspaces enforced): create, update and duplicate answer `403` for a `${vault:<tenant>/…}` or `${vars:<tenant>/…}` of a space the caller is no member of. The same for a channel integration's `platformConfig` (Slack `botToken` and `signingSecret`, a webhook's signing secret), without `platformConfig.connection`.
- **A delete never connects where it may not, and says what it left.** A delete or erasure whose store secret is not granted to knowledge-base work, or whose caller is no member of the store secret's space, completes without opening the store. The answer keeps its status and carries `{"warnings": […], "code": "VECTORS_LEFT_BEHIND"}` with the store, the table or collection and the tag of the entries. For a missing grant the removal is recorded (for the whole knowledge base after a permanent delete or an erasure, without a person's id) and made by itself once the grant is opened; a GDPR erasure lists the knowledge base in `reviewItems` until then. For a missing membership nothing retries: it is written to the log and to the audit ledger (`LEFT-BEHIND`). A store that is unreachable still answers `503`.
- **Embedding model and store caches do not keep a client built across an invalidation.** A secret rotated while a client was being built could leave the client with the old secret in the cache.
- **Deploying needs use access to every connection the agent names** (workspaces enforced). The `403` lists all connections concerned at once. The deployment preflight reports it as a blocking notice.
- **People's own accounts are used only by an approved agent.** A `PER_USER` or `CALLER_SUPPLIED` connection resolves only from an agent version and workflow version saved by `eddi.caller-identity.author-roles`, the rule `${caller:token}` already has. New: `GET /agentstore/agents/{id}/personal-accounts` (what an approval vouches for) and `POST /agentstore/agents/{id}/personal-accounts/approval` (one call that re-saves the unmarked workflows and the agent as new versions); the preflight notice `PERSONAL_ACCOUNTS_NEED_APPROVAL`; the same warning on a deploy (`X-Eddi-Warnings`, `warnings`); a `[PERSONAL-ACCOUNT]` startup warning listing the agents concerned. New refusal `NOT_PERMITTED` (`403`), with a sentence for the chat user that names no setting.
- **A Slack user id always carries its workspace.** An integration without `platformConfig.teamId` takes the workspace from its bot token (`auth.test`); `slack:<user>` is no longer produced. The rule that another integration's workspace may not be borrowed compares effective workspaces on both sides. Thread mappings stored under an older id are adopted only in an owned channel and only for the app that started them, never in a direct message. New: `POST /usermemorystore/memories/slack/teamless-copy` (administrator), a `[SLACK]` startup warning, and a save-time warning `slack-workspace-unconfirmed`.
- **A Teams user id carries the bot:** `teams:<appId>:<tenantId>:<aadObjectId>`.
- **A document index checks the earlier versions of other knowledge bases** for one that reads its location unfiltered.
- **A webhook's signing secret is measured only for an administrator's save.**

### After upgrading

- **Agents that use linked accounts.** Agents whose current version or workflows were last saved by an editor stop using `PER_USER` and `CALLER_SUPPLIED` connections until an administrator approves them. The startup log lists them (`[PERSONAL-ACCOUNT]`); approve each with the call above and deploy the approved version. `eddi.caller-identity.grandfather-pre-upgrade-versions=true` accepts versions saved before author marks existed.
- **Slack integrations without `teamId`** need a valid bot token, or their events are refused (`403`). The startup log lists them (`[SLACK]`). Their users have new ids: threads in channels continue, new conversations do not read memories stored under `slack:<user>`; copy them per person with the administrator call. GDPR erasure and export of such a person address both ids.
- **Teams** is unreleased. A deployment built from `main` holds Teams conversations and memories under the old two-part ids, which are no longer read.
- **Review what was stored before the new save-time rules:** knowledge bases and channel integrations that name a secret of a space their owner does not belong to, and deployed agents that name a connection their editor was never given. They keep running; removals already on record for such a knowledge base are still retried without a caller.
- **Approver lists that name Teams users** need the new id form.

### Design decisions

- **The author mark is reused for linked accounts** instead of a list of agent ids on the connection: anyone who may edit a listed agent could save a version that forwards the data, while the mark is per version. Consent per user and agent can be added on top later.
- **An approval is an explicit re-save, never automatic and never in place.** Versions are immutable; the call does what an administrator re-saving by hand does, in one step, and shows first what it vouches for.
- **A missing membership leaves no retry record.** A retry runs with no caller; with a secret open to every agent it would connect for the very request that was not allowed to.
- **An update that removes a source from a store the caller may not open is refused** rather than completed without the store: unlike a deletion it can be made by someone who may.
- **The Slack workspace comes from the bot token** instead of a per-integration namespace: no new id format, and declared and undeclared integrations name a person the same way.
- **A Slack save with an unconfirmed token is stored with a warning**, not refused, so an integration can be completed later and an import does not fail on it.

### Not done here

- The Manager does not show the preflight `notices` and the deploy `warnings` yet, and has no button for the approval call; both are in the API.
- Save-time warnings in the API-call, MCP and LLM stores for a personal-account connection (the preflight and the deploy say it).

**Files:** [`EmbeddingStoreFactory.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/EmbeddingStoreFactory.java), [`RestRagStore.java`](../../src/main/java/ai/labs/eddi/configs/rag/rest/RestRagStore.java), [`RagSourceIngestionService.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/RagSourceIngestionService.java), [`SpaceReferenceGuard.java`](../../src/main/java/ai/labs/eddi/engine/security/spaces/SpaceReferenceGuard.java), [`ConnectionResolver.java`](../../src/main/java/ai/labs/eddi/connections/ConnectionResolver.java), [`CallerTokenChainPolicy.java`](../../src/main/java/ai/labs/eddi/engine/security/CallerTokenChainPolicy.java), [`PersonalAccountAgents.java`](../../src/main/java/ai/labs/eddi/connections/PersonalAccountAgents.java), [`RestSlackWebhook.java`](../../src/main/java/ai/labs/eddi/integrations/slack/rest/RestSlackWebhook.java), [`TeamsUserIdentity.java`](../../src/main/java/ai/labs/eddi/integrations/teams/TeamsUserIdentity.java); docs: [`connections.md`](../connections.md), [`rag.md`](../rag.md), [`workspaces.md`](../workspaces.md), [`slack-integration.md`](../slack-integration.md).
