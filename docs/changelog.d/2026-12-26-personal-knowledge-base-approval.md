## A personal knowledge base answers only through agents its owner approved (2026-12-26)

**Repo:** EDDI. **Branch:** `feat/personal-knowledge-base-approval`.

A knowledge base with `audience: "OWNER"` answers its owner only. Which model and which tools receive the text is decided by the agent, and so by whoever may edit it or a workflow it runs. Its owner now approves the agent once.

### What changed

- **Retrieval asks for the approval** (`RagContextProvider`), by reference and by workflow discovery alike, before anything of the knowledge base is opened. Without one the knowledge base is not searched, the trace says `"withheld": "not_approved"`, and the model is told that the owner has not approved this version and where to do it. What cannot be read is not approved.
- **An approval is for content, not for a version number.** With it a digest of everything the agent version runs is stored: the agent, its workflows and every configuration they name (`AgentChainReader`). A later version with the same digest needs no new approval; one with another digest does, and so does an approved version whose stored configuration was changed in place. References count without their version; what the stores write themselves, and what only describes the agent, does not count. A setting a later release adds does not change a digest while it is at its default.
- **New endpoints** on `/ragstore/rags/{id}/approvals`: `GET` lists the agents (approved, waiting, changed, no longer used), what changed since the approved version, and the models and servers each names; `PUT …/{agentId}?agentVersion=n` approves (the owner only); `DELETE` takes back (the owner, or an administrator).
- **Refused with a reason** (`400`): a version that uses global variables or prompt snippets, one that fills in a model setting or a server address during the conversation, one that names a configuration without a version, and one with a part that cannot be read.
- **Said early.** The deployment preflight, the deploy (`X-Eddi-Warnings`, `warnings`) and an agent save carry `KNOWLEDGE_BASE_NEEDS_APPROVAL`. Never a refusal: the agent deploys and saves as before.
- **The Manager:** the knowledge-base editor lists the agents with *Approve* and *Take back*; an owner who deploys an unapproved agent gets one dialog, whose button approves and deploys the same version. Anybody else is told whom to ask.
- **The Manager's first load stays within its budget:** the debug drawer of the chat loads its five views when it is opened, no longer with every page.
- **Storage:** `knowledge_base_approvals` (MongoDB and PostgreSQL). Removed with a permanent delete of the knowledge base and with a GDPR erasure of its owner, part of the owner's data export, never of a ZIP export. Metric `eddi_rag_approval_checks_total{result}`.

### After upgrading

Personal knowledge bases are unreleased. A deployment built from `main` that holds some needs one approval per agent.

### Design decisions

- **Only the owner approves; an administrator can only take back.** The documents are the owner's, and nobody else decides who receives them.
- **Digests are cached, approvals are not.** Taking an approval back counts from the next question on every node. A stored version that is changed directly in the database is noticed within ten minutes.
- **Outside the digest:** connections, what an MCP server offers, and agents called or discussed with. [rag.md](../rag.md#approving-an-agent-for-a-personal-knowledge-base) says so.
