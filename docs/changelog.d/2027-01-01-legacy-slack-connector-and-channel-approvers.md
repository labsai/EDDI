## fix(channels, hitl): legacy Slack connectors and channel approver lists follow the access rules (2027-01-01)

**Repo:** EDDI — **Branch:** `fix/legacy-slack-connector-and-channel-approvers`

Three findings of the 2027-01-01 security review (M6, M7, M8).

### An agent's `channels` list was a way around the channel API's identity rules (M6)

The channel API refuses a Slack workspace, bot token or signing secret that somebody else's integration serves. The
deprecated connector on an agent had no such check, so an editor could sign events as any user of the workspace and read
and write their shared memories.

- [`LegacyChannelAuthorPolicy`](../../src/main/java/ai/labs/eddi/engine/security/LegacyChannelAuthorPolicy.java): only
  `eddi-admin` adds, changes or removes a connector, on REST create and update (and everything that ends there: cascade,
  setup sync, autonomy), merge import, upgrade and sync. Unchanged connectors carry over, compared exactly rather than as
  a redacted read shows them: replacing one plaintext signing secret by another is the attack. An editor's save of an
  agent as they read it now works, with the hidden credentials put back; it was refused for the marker before.
- A duplicate or a created import by anybody else comes out **without** the connectors and says so, like its identity
  and signing flag, rather than being refused: a channel is served by one agent, so the copy could not use them.
- The router serves a connector only with an administrator's approval of exactly it
  ([`LegacyConnectorApprovals`](../../src/main/java/ai/labs/eddi/configs/migration/LegacyConnectorApprovals.java)): a mark in
  the migration log, keyed by agent and a digest of the settings, written after an administrator's production deployment with
  `approveChannels=true` has succeeded (REST, MCP `deploy_agent`). Not by every deployment of an administrator: a cascade after
  a saved prompt is one too. Its result now carries the deployment's `warnings`. Each approval
  is an audit-ledger record of its own (`CHANNEL-APPROVED`), since the deploy request's record leaves the query string out. So it does not matter how a version comes into
  service. An unapproved connector still reserves its channel and Slack identity.
- `ChannelConnectorMigration` converts only what production served. With workspaces enforced it asks who can know the signing
  secret: a connector signed with an administrator's shared-vault secret is converted, any other one only when it shares no
  Slack identity its owner may not edit. Secrets that agent setup or a conversation vaulted for an editor do not count as an
  administrator's. Two owners on one channel: the one 6.7 served keeps it. Undecided ones are tried again every ten minutes.
- Neither converted nor served, approved or not: a connector whose author may know its signing secret and can rewrite what its
  bot token stands for. The token names the workspace, so they could move it to one that is not theirs after any check.
- A channel save resolves `?version=0` once: of two simultaneous ones, one gets a `409` instead of overwriting the other.
- `PostgresMigrationLogStore.readMigrationLog` throws when it cannot read, as the MongoDB store does. "No entry" was a guess.
- Two connectors on one channel: the agent served first keeps it, with no such agent nobody is served and the channel's
  events are refused. Before, the order of modification decided.

### A refused deployment put its connector into service (M7)

`ChannelTargetRouter` read the newest registered version of each agent whatever its status, and resolved its credentials
outside the agent grants. It now reads the highest `READY` version (`IDeploymentStatusReader.readServingDeployments`) and
resolves a connector's secrets for its agent. A connector of a failed version still keeps its channel from an integration
save. A channel integration has no agent whose grant could be asked when it is used, so its save is refused instead when it
introduces a secret restricted to agents the caller may not edit.

### USE on an agent was enough to approve its tool calls (M8)

[`ChannelApproverAuthority`](../../src/main/java/ai/labs/eddi/integrations/channels/hitl/ChannelApproverAuthority.java):
an integration's approver list decides for an agent or group only when the integration's owner may edit it, when it names
the integration in `hitlConfig.notify.slack`, or when the integration is the deployment default. Checked when a card is
posted (no buttons otherwise) and again when a decision arrives, for Slack and Discord. Teams and email have no decision
path (a reviewer of held mail decides whether that mail runs, not an agent's pause). Without workspace enforcement
nothing changes. The list decides with the rights of the
integration's owner, so only the owner or an administrator may change it, or the app behind it. A name that entitles (the
default's, or one an agent or group uses) cannot be taken by somebody else.

Slack decisions record the workspace: `decidedBy: slack:<teamId>:<userId>` when Slack confirms it for the bot token,
`slack:<userId>` otherwise. GDPR erasure already covered both forms.

The Platform Operator's prompt knows both rules. To stay within its size limit it lost detail on turn capacity that
[Configuration reference](../configuration-reference.md) and [Metrics](../metrics.md) hold.

### Left open

- Whether an integration's owner is an administrator cannot be seen without their request, so an administrator's
  integration for somebody else's agent needs a share on it, or has to be named by it.

- A channel integration without `teamId` has the same limit as a connector whose bot token can be rewritten: `teamId` is asked
  for only when somebody else's Slack integration or connector exists at the save. Follow-up: require it whenever the token is
  a reference an editor can write.
- The Manager cannot send `approveChannels`; a control for it is a follow-up.

- Naming an integration stays by name. Storing its id next to the name would have changed the agent and group documents,
  their import, sync and editor, and needed a rewrite of stored versions.

```decision-log
| 2027-01-01 | The startup migration judges a legacy Slack connector by who can know its signing secret | Whoever knows it can name any user of the workspace; the bot token's grant says nothing about that | Holding every connector that shares an app or a channel: one planted connector would have taken the legitimate one down |
| 2027-01-02 | Approving a legacy Slack connector takes an explicit `approveChannels=true` | An administrator deploys for many reasons, often by saving something else | Approving with every administrator's deployment; a fingerprint of the resolved secrets, which would break token rotation |
| 2027-01-01 | A channel integration's approver list decides only for agents its owner may edit, or that name the integration | Creating an integration takes USE only, and its approver list is a free setting | Checking `deciders: ROLE_ONLY` pauses only: an `ANY_PERMITTED_APPROVER` call would have stayed open |
```
