## fix(pricing): a made-up price can no longer use up the tenant's budget, or make calls free (2027-01-02)

**Repo:** EDDI (`fix/llm-price-bounds`)

Security review findings M9 (A8-1) and L9 (A8-2).

### What was wrong

`inputPricePer1M` / `outputPricePer1M` were refused only when negative. One message to an agent with a price of
`1e12` charged millions of dollars to the tenant's one monthly counter, and every agent was then refused until an
administrator reset the usage. A price of `1e308` did the opposite: the cost overflowed and was recorded as $0, also
with `eddi.llm.pricing.catalog-floor` and `unpricedPolicy=REFUSE`.

### What changed

- **One range** ([`ConfiguredPrices`](../../src/main/java/ai/labs/eddi/engine/pricing/ConfiguredPrices.java)): 0 to
  10,000 USD per 1M tokens, the catalog's own, and up to 100 USD for a tool call, an audio minute or a media item.
- **At save**: `400` naming the field, for LLM tasks (cascade, steps, judge, guardrails, tools, document bridge),
  conversation titles, Dream, the group's own model calls and ingestion sources. Import, sync and copy only warn.
- **At run time**: a stored token price outside the range counts as not set, in
  [`PriceOverride`](../../src/main/java/ai/labs/eddi/modules/llm/pricing/PriceOverride.java), which every price passes.
  A stored tool or media price is charged at the maximum.
- **Arithmetic**: with bounded prices a cost cannot overflow. A cost that is not finite is now unpriced instead of a
  priced $0, and a reservation that cannot be computed is refused instead of skipped.
- **Attribution**: the WARN for the charge that uses up the budget names the agent, its version, the conversation and the
  amount.

### Decisions

- A stored price outside the range does not stop a deployment. Refusing it would take agents down on upgrade for a typing
  error. It is ignored rather than lowered to 10,000, because that would still charge a made-up amount.
- One unusable price of the pair voids both. Otherwise the call would count as priced with one side at $0.
- No ceiling at the catalog's price. `docs/model-pricing.md` lets a configuration price a model above the catalog.

### Still open

High prices inside the range are charged, and the provider's reported token counts are trusted. Cost reservation limits
the first. See [Model pricing](../model-pricing.md#the-range-of-a-configured-price).
