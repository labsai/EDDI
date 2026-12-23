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
- User erasure deletes the user's waiting daily charges and removes the user id from waiting tenant charges; the export
  lists them. The outbox is an async erasure writer (`SpendErasureWriter`): a charge that another node holds in memory,
  or that is being posted while the user is erased, does not bring the user's data back. When the erasure cannot be
  checked, the charge waits instead of being dropped. Each charge with a user costs a few tombstone reads for this.
- Docs: [Tenant quotas](../tenant-quotas.md#charges-the-store-could-not-take), [GDPR](../gdpr-compliance.md).

### Design decisions

- A charge whose month the tenant counter has already left is added to no month: the counter holds one month, and
  counting it in the current one is the defect. Its spend event is still delivered, dated when it was incurred.
- The outbox is written only when posting fails. If it fails too, up to 256 charges wait in memory and are stored by
  the next sweep or an orderly shutdown; a node killed in that state loses them.
- After a failed outbox write, charges go straight to memory for 10 seconds, so an outage does not cost the caller two
  driver timeouts per charge.
- Conversation turns are not routed through the outbox: `TurnCostMeter` already keeps their delta with the conversation.

## A delegation's allowance counts until it is settled, across turns and nested delegations (#1615) (2026-12-23)

**Repo:** EDDI (`fix/delegation-and-spend-accounting`)

### What changed

- Under a cost ceiling, `converse_with_agent` and `create_sub_agent` now store each delegation's allowance
  (`DelegationLedger`, collection/table `delegation_allowances`) and delete it once the callee is charged. One that is
  left — a timeout, a pause, a tool cut off by its own timeout, a dead node — counts against the caller's ceiling in
  its later turns: at the allowance while the callee can still spend, then at what the callee's stored steps cost.
- The tool loop's check between model rounds counts allowances that are still held.
- A callee's own open delegations are counted into the caller's.
- New `dynamicAgents.delegationBudgetShare` (default `0.8`) and `eddi.delegation.allowance-ttl` (default `1h`).
- Deleting a conversation, or erasing its user, deletes the records of its delegations and settles those of
  delegations to it.
- Docs: [Cost ceilings across delegations](../group-conversations.md#cost-ceilings-across-delegations).

### Behaviour change

A delegate used to be handed everything the caller had left under its ceiling; it is now handed 80 % of it. With all
of it handed out, counting a held allowance would end the caller's turn after every timeout. `1.0` restores the old
split. Conversations without a ceiling behave as before and store nothing.

### Design decisions

- **The callee does not report.** Its turns carry the record's id (reserved context `delegationAllowanceId`), and the
  caller reads the cost off the steps the callee conversation stored. That needs no second write when a turn ends, so
  a crash cannot separate the two, and turns other clients run on that conversation are not counted.
- Late spend stays with the record instead of being written into the caller's steps from another turn, so the ceiling
  counts it while the conversation's reported cost does not.
- If the allowance cannot be stored the delegation is refused; if stored ones cannot be read, model calls go on. A
  failed read is not repeated for 5 seconds and never made under the lock the turn's parallel tool calls share.
- A finished delegation whose record cannot be removed is tried once more, so one failed write does not count twice.
