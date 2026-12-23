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
  lists them.
- Docs: [Tenant quotas](../tenant-quotas.md#charges-the-store-could-not-take), [GDPR](../gdpr-compliance.md).

### Design decisions

- A charge whose month the tenant counter has already left is added to no month: the counter holds one month, and
  counting it in the current one is the defect. Its spend event is still delivered, dated when it was incurred.
- The outbox is written only when posting fails. If it fails too, up to 256 charges wait in memory and are stored by
  the next sweep or an orderly shutdown; a node killed in that state loses them.
- Conversation turns are not routed through the outbox: `TurnCostMeter` already keeps their delta with the conversation.
