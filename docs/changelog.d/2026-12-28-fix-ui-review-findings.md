## 🐛 fix(ui): nine defects found in the 6.8.0 UI review (2026-12-28)

**Repo:** EDDI (`fix/ui-review-findings`)

### What changed and why

- **Team budgets without a cap** showed `$0.00` on `/manage/quotas` and `$NaN` in
  the group workspace. The REST mapper omits null fields, so `capUsd` arrives
  absent, not `null`, and the UI tested `=== null`. `hasBudgetCap`
  ([`team-budget.ts`](../../ui/packages/app-kit/src/lib/api/team-budget.ts))
  now treats both alike; a cap of `0` is still shown. The mock's uncapped team
  is shaped like the server's answer.
- **Code blocks in the light theme** showed plain identifiers near-white on the
  light background, because the typography plugin colours `pre` for a dark
  block. [`app.css`](../../ui/packages/app-kit/src/styles/app.css) now sets the
  plugin's `--tw-prose-pre-*` variables from the theme tokens; highlight.js
  colours are unchanged.
- **`/manage/secrets` on a phone:** the sticky actions column covered the key
  names. It is now sticky from the `sm` breakpoint only; below it the table just
  scrolls sideways.
- **Rules and Output editors at 375px** clipped their controls inside the card.
  The rows wrap, and the move/remove controls of a header wrap together.
- **Workforce board header:** a long team name pushed the actions off screen.
  The name truncates (full text on hover), and on a phone the actions take a
  second line.
- **Conversation view:** long unbroken text ran out of both bubbles; it wraps
  now.
- **Chat panel at 375px:** the header buttons shrank to 16px and ran off the
  edge, and the message field was squeezed between the composer buttons. In a
  narrow panel (under 448px of its own width, so also beside an open details
  column on a desktop) the agent selector and the field each take their own line,
  and a long placeholder ends in an ellipsis. The embedded Studio panel keeps its
  composer layout.
- **Chat widget, light theme:** the default white EDDI logo is inverted. A
  configured or branded logo, and a header whose colour the embedder set, are
  left alone.
- **Manager top bar at 768px:** breadcrumbs overlapped the status pill. Below
  `lg` only the current page is shown, as on phones already.
