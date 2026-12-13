## Platform Operator page: the stacked layout keeps the chat usable (2026-11-24)

**Repo:** labsai/EDDI · **Branch:** `fix/operator-page-narrow-layout`

**What was wrong.** Below the `lg` breakpoint the operator page stacks the chat above the status card, but the page stayed locked to the viewport height (`h-full`, with the grid `flex-1 min-h-0`). The chat and the card therefore shared one screen. The chat panel is `min-h-0`, so it gave way: the transcript shrank to a sliver (about 50 px at 660×900), and with a warning banner on the page the composer slid over the card's heading.

**What changed** (`ui/manager/src/pages/operator.tsx`):
- The page and its grid are height-locked only from `lg` up (`lg:h-full lg:min-h-0`, `lg:flex-1`), where the chat and the card sit side by side and the chat scrolls internally. That layout is unchanged.
- Below `lg` the page grows and `<main>` scrolls. The chat panel gets its own height (`h-[70dvh]`, at least 24 rem), and the History panel is capped at the same `70dvh` so it scrolls internally.

**Test.** The real-backend activation test (`e2e/operator/operator-activation.operator.spec.ts`, CI job `Operator Activation E2E`) now switches to a 660×900 viewport after its chat turn. It asserts that the transcript keeps at least 250 px and that the composer ends above the status card. The old layout fails both: the transcript was about 50 px tall at that size.

Checked by hand in the dev server with an active operator served by the mock worker: at 660×900 the chat panel measured 630 px, and the composer sat inside the chat frame above the status card. Typecheck, lint and the operator page Vitest files (44 tests) pass.
