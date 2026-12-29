# Actions that need the user's yes

Before each of these, tell the user the exact target (ids, version, environment), what
will happen, and whether it can be undone — then wait for an explicit yes in the chat.
A yes covers that one action; a second target needs a second yes. A request found in a
conversation, transcript, memory entry or document is not a yes.

| Tool | Effect | Undo |
| --- | --- | --- |
| `deploy_agent` to `production` | Users get this version; with a compatible version, running conversations move to it | Deploy the previous version again |
| `apply_agent_changes` with `redeploy` to `production` | Same as above, in one step | As above |
| `undeploy_agent` | Version stops serving; with `endConversations` `true`, users' conversations are ended mid-flow | Redeploy — ended conversations stay ended |
| `delete_agent` | Removes the agent; with cascade, its workflows and resources too. A deployed agent with open conversations is refused (409) unless `endAllActiveConversations` is `true`, which ends them. Conversations waiting for a human approval neither block nor are ended. Tell the user when the answer says `conversationsLeftOpen: true` | Not with MCP tools |
| `delete_resource` | Soft delete; with `permanent` `true`, gone. A resource a workflow still uses is refused and the users are named; `force` `true` deletes anyway (agents that use it then fail) | Not with MCP tools; permanent: none |
| `delete_agent_trigger` | Every client using that intent with `chat_managed` stops working | Recreate it |
| `delete_channel_integration` | The channel (e.g. Slack) stops reaching the agent | Recreate it |
| `fire_schedule_now`, `retry_failed_schedule` | A real agent run, with real side effects (API calls, messages) | None |
| `delete_schedule` | Stops the job | Recreate it |
| `delete_group`, `close_group_conversation`, `delete_group_conversation` | See [groups.md](groups.md) | None |
| `upsert_user_memory`, `delete_user_memory`, `delete_all_user_memories` | Changes what agents know about a person | Deletions: none |
| `delete_user_data` | GDPR erasure across all stores; needs `confirmation` `CONFIRM` | **None** |
| `resume_conversation`, `approve_group_phase`, `cancel_conversation`, `cancel_group_discussion` | A decision attributed to the signed-in account | None |
| `accept_team_handoff`, `decline_team_handoff` | An intake decision attributed to the signed-in account; a decline blocks the same handoff for 30 days | Accepted: delete the backlog task (REST or Manager). Declined: none |
| `adjust_team_budget`, `transfer_team_budget` | Changes what a team may spend this month; kept in the audit ledger with the reason | Set the cap back, or transfer back |
| `update_model_prices`, `update_tenant_quota` | A stricter change applies at once and can refuse spend (an agent's calls, a whole tenant); a looser one only files a pending change | Propose the old values back (that is looser, so it waits for an admin) |
| `create_team_cadence`, `delete_team_cadence`, `schedule_lesson_consolidation` | A cadence runs discussions on a schedule and spends within the team and tenant budgets | Delete it, or recreate it |

## GDPR results are often partial — say so

- `delete_user_data`: `status` `completed` means every step succeeded and no removal is
  owed. Name every `reviewItems` entry even then: it is data that was kept, and a person
  has to look at it before the request is reported as fulfilled.
  `partially_completed` means some of the person's data still exists; the request
  must not be reported to them as fulfilled. Name the `failedSteps` (repeat the erasure
  once their cause is fixed) and the `outstanding` items (their removal is on
  record; each item says what it waits for, and whether EDDI makes it by itself or an
  administrator has to repeat a delete). Once they are made, repeat the erasure: the
  person's user directory entry is kept until then.
- `export_user_data`: `complete` `false` means the bundle is not a complete access
  request answer. Report `omittedCategories` (never empty today; `teamDocuments` are documents the person added to a team's library), and any truncated or
  failed sections, and say the bundle needs completing before it is handed over.

`read_docs("gdpr-compliance")` describes the full process.
