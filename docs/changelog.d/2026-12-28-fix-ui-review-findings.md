## 🐛 fix(ui): nine defects found in the 6.8.0 UI review (2026-12-28)

**Repo:** EDDI (`fix/ui-review-findings`)

### What changed and why

- **Team budgets without a cap** showed `$0.00` on `/manage/quotas` and `$NaN` in
  the group workspace. The REST mapper omits null fields, so `capUsd` arrives
  absent, not `null`, and the UI tested `=== null`. `hasBudgetCap`
  ([`team-budget.ts`](../../ui/packages/app-kit/src/lib/api/team-budget.ts))
  now treats both alike; a cap of `0` is still shown. The mock's uncapped team
  is shaped like the server's answer.
