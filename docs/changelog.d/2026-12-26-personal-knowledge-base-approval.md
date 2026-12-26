## A personal knowledge base answers only through agents its owner approved (2026-12-26)

**Repo:** EDDI. **Branch:** `feat/personal-knowledge-base-approval`.

A knowledge base with `audience: "OWNER"` answers its owner only. Which model and which tools receive the text is decided by the agent, and so by whoever may edit it or a workflow it runs. Its owner now approves the agent once.

### What changed

- **Retrieval asks for the approval** (`RagContextProvider`), by reference and by workflow discovery alike, before anything of the knowledge base is opened. Without one the knowledge base is not searched, the trace says `"withheld": "not_approved"`, and the model is told that the owner has not approved this version and where to do it. What cannot be read is not approved.
- **An approval is for content, not for a version number.** With it a digest of everything the agent version runs is stored: the agent, its workflows and every configuration they name (`AgentChainReader`). A later version with the same digest needs no new approval; one with another digest does, and so does an approved version whose stored configuration was changed in place. References count without their version; what the stores write themselves, and what only describes the agent, does not count. A setting a later release adds does not change a digest while it is at its default.
- **New endpoints** on `/ragstore/rags/{id}/approvals`: `GET` lists the agents (approved, waiting, changed, no longer used), what changed since the approved version, and where the text can go; `PUT …/{agentId}?agentVersion=n` approves (the owner only); `DELETE` takes back (the owner, or an administrator).
- **Prompt snippets and global variables count by what they hold** (`NamedValueReferences`, `CurrentNamedValues`). Every one the agent names, and every variable such a value names in turn, is read at each question from the services and caches a render uses, and compared by digest. A changed, missing or unreadable one means "not approved"; the owner is told its name (`changes: SNIPPETS_AND_VARIABLES`, `changedValues`), never its value. One the agent does not name asks nobody. In a model setting or an address, the value is what is listed as a destination.
- **The values a turn rendered are checked too** (`LlmTask` hands them over), so a prompt rendered a moment before a change is not answered with the documents.
- **`PUT …?seen=`** refuses with `409` when the agent does something else than what the caller looked at. The Manager sends it.
- **Refused with a reason** (`400`): a version that reads snippets or variables without naming them, one that names a missing variable in a model setting or an address, one that fills in a model setting or a server address during the conversation, one that names a configuration without a version or by its id alone (`BareReferences`), one that uses variables of a workspace the owner is not a member of, and one with a part that cannot be read.
- **References are read as the engine reads them**, whatever their length and scheme. One whose parts could name two ids or two versions, and an agent's workflow that is not referenced as a workflow, is refused with the configuration that holds it.
- **Two values with one spelling are two values.** `vars['team/tone']` and `${vars:team/tone}` are told apart by kind, workspace and name, in the digest, in what is stored with an approval and in the name a person reads. What the reader itself puts into a digest (a reference with what is behind it, "the newest version", a reference back up and which configuration it means, a personal knowledge base) has a node type of its own (`Marked`), so nothing written in a configuration reads the same. The rest of a reference's text counts too, and so does an entry that is there without a value.
- **Bounded depth.** Up to 10 configurations that name one the next, a workflow included, and 100 levels inside one configuration. An agent beyond that cannot be approved and says why; the others in the list are not affected.
- **What a text reads is what the template engine's own parser finds in it** (`NamedValueReferences`). An expression counts as known when it starts at a plain name that is not one of those that hold everything, or names one snippet or variable; everything else is refused and quoted. A text the engine renders nothing of asks nothing.
- **Bounded work** (`ReadBudget`). One agent may name 2,000 configurations, counted before they are read, holding 20 million characters. One that cannot be read is kept as such for 30 seconds, never when its owner approves and never after a failure that can pass. A save or a deployment reads the whole agent only when it has a personal knowledge base.
- **The destinations are those the models really use** (`ModelDestinations`). Each provider's builder says itself which parameter its address and its model come from (`ILanguageModelBuilder.destination`, `modelName`), so what is shown and what is called cannot differ. Listed are all models that get the text, conversation titles, summaries and memories included, with the settings that decide where a request goes and the parameters the provider ignores.
- **Only a plain credential reference counts as one** in a model setting or an address: `${vault:…}`, `${eddivault:…}`, `${connection:…}`, `{caller:token}`, `{caller:userId}`. Anything more in it is filled in during the conversation.
- **What a variable of another workspace holds is shown to members of that workspace only**, by the rule a deployment uses (`SpaceReferenceGuard`). Nobody else sees anything that depends on it.
- **A turn that waited for a person asks for the approval again** (`LlmTask`, `RagContextProvider.noLongerApproved`) before passages of a personal knowledge base go to a model once more. Without it no gated call runs, no model is asked, and the conversation says why, what became of the calls and how to go on. A rejected answer is then not revised either.
- **Built-in tools are listed** next to the models and servers (`BUILT_IN_TOOLS`), with one sentence that they can send text out too.
- **Said early.** The deployment preflight, the deploy (`X-Eddi-Warnings`, `warnings`) and an agent save carry `KNOWLEDGE_BASE_NEEDS_APPROVAL`. Never a refusal: the agent deploys and saves as before.
- **The Manager:** the knowledge-base editor lists the agents with *Approve* and *Take back*, the latter also for an agent that changed since, and shows names, addresses and settings each on their own; an owner who deploys an unapproved agent gets one dialog, whose button approves and deploys the same version. Anybody else is told whom to ask.
- **The dialog asks for exactly the version being deployed** (`GET …/approvals?agentId=…&agentVersion=n`), so an older version, and an agent beyond the 50 that are listed, can be approved there too. An agent that the caller may not open, that does not exist or that does not use the knowledge base changes nothing in the answer. *Try again* is offered only after a failure that can pass (`503`, no answer); any other one says why.
- **The strings of the approval views load with those views** (`use-approval-strings.ts`), not with the first page of the Manager and Workforce.
- **Storage:** `knowledge_base_approvals` (MongoDB and PostgreSQL). Removed with a permanent delete of the knowledge base and with a GDPR erasure of its owner, part of the owner's data export, never of a ZIP export. Metric `eddi_rag_approval_checks_total{result}`.

### After upgrading

Personal knowledge bases are unreleased. A deployment built from `main` that holds some needs one approval per agent.

### Design decisions

- **`seen` stays optional on `PUT`.** A script that approves without a look approves what is there at that moment; the answer lists where the text can go.
- **A parameter a provider ignores does not prevent an approval**, it is named as ignored.

- **Only the owner approves; an administrator can only take back.** The documents are the owner's, and nobody else decides who receives them.
- **Digests are cached, approvals are not.** Taking an approval back counts from the next question on every node. A stored version that is changed directly in the database is noticed within ten minutes.
- **A value that is changed back is approved again, an approval that was taken back is not.** Taking back goes by the configurations, whatever the values were.
- **What remains within one turn:** a variable or snippet changed after the check, while the same question is still being answered (the model's address is resolved after the search, tools later still), is noticed at the next question.
- **An approval governs what is looked up.** Answers already given stay part of the conversation and go to the agent's model on later turns.
- **Outside the digest:** connections, what an MCP server offers, and agents called or discussed with. [rag.md](../rag.md#approving-an-agent-for-a-personal-knowledge-base) says so.
