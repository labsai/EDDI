## fix(channels, hitl): legacy Slack connectors and channel approver lists follow the access rules (2027-01-01)

**Repo:** EDDI — **Branch:** `fix/legacy-slack-connector-and-channel-approvers`

Three findings of the 2027-01-01 security review (M6, M7, M8).

### USE on an agent was enough to approve its tool calls (M8)

[`ChannelApproverAuthority`](../../src/main/java/ai/labs/eddi/integrations/channels/hitl/ChannelApproverAuthority.java):
an integration's approver list decides for an agent or group only when the integration's owner may edit it, when it names
the integration in `hitlConfig.notify.slack`, or when the integration is the deployment default. Checked when a card is
posted (no buttons otherwise) and again when a decision arrives, for Slack and Discord. Teams and email have no decision
path. Without workspace enforcement nothing changes.

Slack decisions record the workspace: `decidedBy: slack:<teamId>:<userId>` when Slack confirms it for the bot token,
`slack:<userId>` otherwise. GDPR erasure already covered both forms.

### Left open

- Whether an integration's owner is an administrator cannot be seen without their request, so an administrator's
  integration for somebody else's agent needs a share on it, or has to be named by it.

```decision-log
| 2027-01-01 | A channel integration's approver list decides only for agents its owner may edit, or that name the integration | Creating an integration takes USE only, and its approver list is a free setting | Checking `deciders: ROLE_ONLY` pauses only: an `ANY_PERMITTED_APPROVER` call would have stayed open |
```
