## Ordered merge: review fixes (2026-12-19)

Repo: EDDI, branch `feat/doc-ordered-merge`.

- A plan that files no chapters retires the earlier chapter batch, so a continuation's synthesis (CONCATENATE or moderator) never merges the previous question's chapter results.
- A CONCATENATE merge is answered without a model call: the convergence judge is skipped after it.
- `maxCostPerUnit` adds chapter costs as decimals, so 0.35 and 0.05 reach a bound of 0.40.
- The Document chapters dashboard panel has its own id (620), no longer clashing with the Discord panel on main; the Kubernetes copy is regenerated.
- Tests: a different question or member input is a SUMMARY cache miss at cache and engine level.

- A SYNTHESIS phase whose `contextScope` is `NONE` gets no ordered chapter results appended: its author withheld earlier content.
