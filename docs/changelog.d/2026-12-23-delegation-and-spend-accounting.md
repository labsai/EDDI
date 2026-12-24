## Spend charges survive a quota-store outage and count in their own period (#1752) (2026-12-23)

**Repo:** EDDI (`fix/delegation-and-spend-accounting`)

### What changed

- A system charge the tenant counter could not take used to wait in the memory of the node, was lost with it, and was
  added to whatever month the store recovered in. A daily user or team charge that failed was only logged. Both now go
  through `SpendOutbox`: the failed charge is stored in `spend_outbox` (MongoDB collection, PostgreSQL table) and any
  node posts it, once a minute, into the month or day it was incurred in.
- Counters take a charge by id: `ITenantQuotaStore.tryAddCostOnce` and `IDocumentSpendStore.addOnce` write the id and
  the amount in one step (one document on MongoDB, one transaction on PostgreSQL: new tables `tenant_cost_charges` and
  `document_spend_charges`), so a repeated posting changes nothing.
  A tenant's counter takes a month's charges until 30 days after the month ended and keeps their ids 10 days longer
  (MongoDB moves older ids to `tenant_charge_ids`); a day's counter keeps them as long as the day itself. So a charge
  counts once however long it waits. Resetting a tenant's usage does not forget them.
- MongoDB: while `tenant_usage` holds two documents for one tenant, so that its unique index cannot be built, system
  charges wait in the outbox instead of possibly being counted in both. The log names the collection, and the index is
  tried again every minute without a restart.
- `eddi.tenant.usage.cost` counts a system charge once, when it is settled, also when the first answer was lost.
- User erasure deletes the user's waiting daily charges and removes the user id from waiting tenant charges; the export
  lists them. The outbox is an async erasure writer (`SpendErasureWriter`): a charge that another node holds in memory,
  or that is being posted while the user is erased, does not bring the user's data back. When the erasure cannot be
  checked, the charge waits instead of being dropped. Taking a daily charge back can be retried after a
  failure. Each charge with a user costs a few tombstone reads for this.
- Docs: [Tenant quotas](../tenant-quotas.md#charges-the-store-could-not-take), [GDPR](../gdpr-compliance.md).

### Design decisions

- A charge whose month the tenant counter has already left is added to no month: the counter holds one month, and
  counting it in the current one is the defect. Its spend event is still delivered, dated when it was incurred.
- The outbox is written only when posting fails. If it fails too, up to 256 charges wait in memory and are stored by
  the next sweep or an orderly shutdown; a node killed in that state loses them.
- After a failed outbox write, charges go straight to memory for 10 seconds, so an outage does not cost the caller two
  driver timeouts per charge.
- A counter keeps a charge's id for as long as it would still take that charge, whether or not the outbox row is gone:
  a node whose claim on the row ran out may still be about to post it.
- Conversation turns are not routed through the outbox: `TurnCostMeter` already keeps their delta with the conversation.

## A delegation's allowance counts until it is settled, across turns and nested delegations (#1615) (2026-12-23)

**Repo:** EDDI (`fix/delegation-and-spend-accounting`)

### What changed

- Under a cost ceiling, `converse_with_agent` and `create_sub_agent` now store each delegation's allowance
  (`DelegationLedger`, collection/table `delegation_allowances`) and delete it once the caller is stored with the
  charge. One that is left — a timeout, a pause, a tool cut off by its own timeout, a dead node, a caller's turn that
  could not be stored — counts against the caller's ceiling in its later turns: at the allowance while the callee can
  still spend, then at what the callee's stored steps cost. The records are limited to the bound organization.
- The tool loop's check between model rounds counts allowances that are still held.
- A delegated turn the callee undid and replaced keeps counting for its delegation
  (`audit:discarded_delegation_spend`, on the callee's new step).
- A delegation's charge and the note of what it was charged for are one write, which a snapshot reads whole.
- A continued conversation is sent no message when its id cannot be recorded with the allowance; for a new one the
  record is tried twice.
- A new callee whose id cannot be recorded is sent no message either; its start turn is charged.
- Cost another turn discarded is no longer counted as a delegation's.
- A callee deleted while its delegation is read keeps the spend the deletion recorded.
- A daily charge posted late keeps its bucket for the full retention. Failing daily postings no longer hold up
  tenant charges, and two flushes of the charges held in memory cannot run at once.
- **Upgrading:** an erasure coordinated by a node of the previous release does not reach queued spend charges.
  Finish the rollout before erasing, and let the outbox drain before a rollback.
- A turn is marked stored as soon as its snapshot is written, before the delegation records are touched.
- Replaying a user's daily charge first cancels a removal an earlier attempt recorded because its erasure check
  failed, which would otherwise delete the settled charge.
- A callee's own open delegations are counted into the caller's.
- New `dynamicAgents.delegationBudgetShare` (default `0.8`) and `eddi.delegation.allowance-ttl` (default `1h`).
- Deleting a conversation, or erasing its user, deletes the records of its delegations and settles those of
  delegations to it at what it spent. If that cannot be read, the conversation is kept for a retry. A delegation the
  deleted one still had open keeps its record, without the deleted id, until its cost is final.
- Docs: [Cost ceilings across delegations](../group-conversations.md#cost-ceilings-across-delegations).

### Behaviour change

A delegate used to be handed everything the caller had left under its ceiling; it is now handed 80 % of it. With all
of it handed out, counting a held allowance would end the caller's turn after every timeout. `1.0` restores the old
split. Conversations without a ceiling behave as before and store nothing.

While the stored allowances cannot be read, a conversation under a ceiling makes no paid call (refusal reason
`delegation_accounting_unavailable`).

### Design decisions

- **The callee does not report.** Its turns carry the record's id (reserved context `delegationAllowanceId`), and the
  caller reads the cost off the steps the callee conversation stored. That needs no second write when a turn ends, so
  a crash cannot separate the two, and turns other clients run on that conversation are not counted.
- Late spend stays with the record instead of being written into the caller's steps from another turn, so the ceiling
  counts it while the conversation's reported cost does not.
- **The caller's steps say what was charged** (`audit:delegation_charges`, allowance id to dollars), in the same write
  as the charge. The record holds only what the callee cost in all, so a turn that was never stored charged nothing, a
  record that could not be removed is not counted twice, and settling a record cannot use an outdated charge. After the
  caller is stored the record is removed; if that fails, the caller's next turn removes it.
- If the allowance cannot be stored the delegation is refused; if stored ones cannot be read, paid calls are refused
  too, since a ceiling that forgets spend is none. The allowances live in the same database as the conversation, so
  this adds few new failures. A read that fails within a second is repeated once; after that the store is asked again
  after 5 seconds, and never under the lock the turn's parallel tool calls share.

- **Test only:** the weather agent of `AgentUseCaseIT` and `PostgresAgentUseCaseIT` called api.openweathermap.org, whose
  outage threw an unrelated pull request out of the merge queue. Its API call now goes to the tested server's own health
  endpoint; no assertion ever read the answer.
- **Docs only:** `docs/hitl.md` says what to do with waiting approvals before a rollback to 6.7.1 or earlier (review
  finding of #1806).
