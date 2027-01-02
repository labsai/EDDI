## fix(pricing): prices and token counts an author supplies are held to a realistic range, and spend no longer vanishes (2027-01-02)

**Repo:** EDDI (`fix/llm-price-bounds`)

Security review findings M9 (A8-1) and L9 (A8-2), and the related trust in reported token counts.

### What was wrong

- One message to an agent with `inputPricePer1M: 1e12` charged millions of dollars to the tenant's one monthly counter, and
  every agent was then refused until an administrator reset the usage.
- The same worked at ordinary prices: an author's own endpoint could report two billion tokens, and they were charged.
- Spend could disappear. A price of `1e308` overflowed to $0. Two tool-loop rounds of 1.1 billion tokens wrapped to a
  negative count, which was charged as nothing and not even counted as unpriced. A response without usage cost nothing.

### What changed

- **Prices** ([`ConfiguredPrices`](../../src/main/java/ai/labs/eddi/engine/pricing/ConfiguredPrices.java)): at most 1,000 USD per 1M
  tokens and 10 USD per tool call, audio minute or media item, both operator settings. A save above them answers `400` and names
  the field. A stored token price above them counts as not set; a stored tool or media price is charged at the maximum.
- **Token counts** ([`ReportedUsage`](../../src/main/java/ai/labs/eddi/modules/llm/pricing/ReportedUsage.java)): charged up to what the
  request and its output limit allow, and never above two operator settings. A count above its cap is charged at the cap, logged
  with agent and conversation, and counted. The same holds for embeddings.
- **Missing usage** is estimated from the UTF-8 bytes of the text. The document bridge keeps its own estimate, which counts
  the image.
- **Model name**: the configured model's catalog entry is the most a call is priced at. A call whose endpoint named a dearer
  one is counted (`eddi.llm.usage.capped`, `kind="model"`).
- **Arithmetic**: token sums saturate. A cost that is not finite is unpriced instead of a priced $0. A reservation that
  cannot be computed is refused instead of skipped.
- **Attribution**: the WARN for the charge that reaches the budget names the agent or group and the amount.

### Decisions

- A stored price above the maximum does not stop a deployment; refusing it would take agents down on upgrade. It is ignored
  rather than lowered, because lowering it would still charge an invented amount.
- One unusable price of a pair voids both. (In Dream and a group's settings a negative price means "not set" and does not.) Otherwise the call would count as priced with one side at $0.
- No ceiling at the catalog's price: a configuration may price a model above the catalog.
- When the requested and the reported model both have a catalog entry, the cheaper one applies, not always the requested
  one. A router's own entry is a cap price, and the model it chose must still be able to lower it.
- The output cap has the same margin of 10,000 tokens as the input cap. A reasoning model with a small output limit would
  otherwise be undercounted.

### Still open

One agent can still spend the whole tenant budget with real or realistic prices. Limiting one agent's share would need a budget
per agent set by the operator, which EDDI does not have. See
[Model pricing](../model-pricing.md#the-range-of-a-configured-price).
