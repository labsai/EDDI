## Agent Health profile editor shows numbers in the language's decimal mark (2026-12-09)

Repo and branch: EDDI, `feat/agent-health-ui-wiring`.

`toInput` now renders an editable value with the app language's decimal mark (`1,23` in German), the same convention `parseDecimal` reads. Before, German displayed `1.23`, and appending a digit gave `1.234`, which the parser read as thousand grouping (`1234`). Regression test in `ui/manager/src/components/health/__tests__/format-more.test.ts`.
