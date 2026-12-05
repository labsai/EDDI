## Agent create no longer accepts a client-supplied dynamicOrigin (2026-12-04)

**Repo / branch:** EDDI, `fix/create-agent-dynamic-origin`

**What changed:** `POST /agentstore/agents` (`RestAgentStore.createAgent`) stored `dynamicOrigin` exactly as the request body sent it. Update, duplicate and ZIP import already protected the field. An editor could therefore create an agent whose marker named another user and another conversation. The agent then counted against that user's standalone sub-agent cap, and that conversation's end-of-discussion cleanup or `teardown_agent` deleted it. It granted no access: the USE-gate exemption also requires the conversation's tracked list. The create endpoint now drops the field from every body, as it already did `identity`.

`create_sub_agent` reaches the same endpoint. `AgentSetupService` calls it over the REST loopback, and on the server that request cannot be told apart from any other POST. So the marker no longer travels in the body. After the create, `AgentSetupService` records it in-process with the new `IAgentStore.stampDynamicOrigin(id, version, origin)`. That method reads the version from the primary (`primaryReads()`, since it runs right after the create) and replaces it in place (`storeIfCurrentVersion`), before it is deployed. It is on `IAgentStore` only, never on `IRestAgentStore`. If the stamp fails, or no in-process store is available, the setup throws inside its `try`, and the agent and everything created before it are rolled back. Without that, an unmarked sub-agent would escape both the cap and the cleanup.

- `configs/agents/rest/RestAgentStore.java`: `createAgent` drops `dynamicOrigin`.
- `configs/agents/IAgentStore.java` and `configs/agents/mongo/AgentStore.java`: `stampDynamicOrigin`.
- `engine/setup/AgentSetupService.java`: stamps after the create instead of sending the field.
- `configs/agents/IRestAgentStore.java`: the create operation's description.
- [`docs/group-conversations.md`](../group-conversations.md): "What the tools may touch".

**Design decisions:**
- Rollback stops when the agent delete fails. The dependency deletes are permanent and check only their own version, not who references them, so continuing would leave a surviving agent pointing at deleted documents. Orphans are the recoverable failure. Rollback stays best effort: it does not recover from a crash between the create and the stamp.
- The field is dropped, not refused, like update, duplicate and import. A client that round-trips an agent it read into a create (`McpAdminTools.create_agent`, sync) keeps working.
- The stamp is written in place rather than through `update`. An update writes version + 1, and the version `create_sub_agent` deploys would stay unmarked.
- The REST path does not check the caller's identity. `create_sub_agent` also runs on background, group and scheduled turns, which have no request context to check against.

**Tests:**
- `RestAgentStoreTest`: a create cannot plant a marker naming another user's conversation.
- `AgentStoreTest`: the stamp reads from the primary and replaces the same version only while it is current; a missing version writes nothing.
- `AgentSetupServiceTest`: the marker is stamped in-process and not sent. A person's setup gets none. A failed stamp, or a missing in-process store, rolls the agent back. If that agent delete is refused (another writer saved a newer version), rollback stops there and keeps the workflow, extension documents and vaulted secret the surviving agent may reference.

Each behavioural test was mutation-checked.
