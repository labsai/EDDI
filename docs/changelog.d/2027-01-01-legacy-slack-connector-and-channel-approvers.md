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
- Deploying to production applies the identity rules to connectors
  (`RestChannelIntegrationStore.requireOwnLegacySlackIdentity`): `400 SLACK_IDENTITY_NOT_YOURS`. Connectors the version in
  service already has are not judged again.
- Two connectors on one channel: the agent served first keeps it, with no such agent nobody is served and the channel's
  events are refused. Before, the order of modification decided.

### A refused deployment put its connector into service (M7)

`ChannelTargetRouter` read the newest registered version of each agent whatever its status, and resolved its credentials
outside the agent grants. It now reads the highest `READY` version (`IDeploymentStatusReader.readServingDeployments`) and
resolves a connector's secrets for its agent. Channel integrations stay outside the agent grant: there is no agent to ask.

### USE on an agent was enough to approve its tool calls (M8)

[`ChannelApproverAuthority`](../../src/main/java/ai/labs/eddi/integrations/channels/hitl/ChannelApproverAuthority.java):
an integration's approver list decides for an agent or group only when the integration's owner may edit it, when it names
the integration in `hitlConfig.notify.slack`, or when the integration is the deployment default. Checked when a card is
posted (no buttons otherwise) and again when a decision arrives, for Slack and Discord. Teams and email have no decision
path (a reviewer of held mail decides whether that mail runs, not an agent's pause). Without workspace enforcement
nothing changes. Somebody who may edit the integration but not the agent cannot borrow the owner's right: the channel
store refuses their change of the list, of the app behind it, or of the targets.

Slack decisions record the workspace: `decidedBy: slack:<teamId>:<userId>` when Slack confirms it for the bot token,
`slack:<userId>` otherwise. GDPR erasure already covered both forms.

### Left open

- Connectors deployed before the upgrade are not judged again at start-up, and the one-time migration turns them into
  integrations as they are. The router has no caller to ask. The upgrade guide says what to check.
- Whether an integration's owner is an administrator cannot be seen without their request, so an administrator's
  integration for somebody else's agent needs a share on it, or has to be named by it.

```decision-log
| 2027-01-01 | A channel integration's approver list decides only for agents its owner may edit, or that name the integration | Creating an integration takes USE only, and its approver list is a free setting | Checking `deciders: ROLE_ONLY` pauses only: an `ANY_PERMITTED_APPROVER` call would have stayed open |
```
