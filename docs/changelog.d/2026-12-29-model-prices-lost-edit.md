## Model prices: an import made while the page loads is no longer lost (2026-12-29)

**Repo:** EDDI. **Branch:** `fix/model-prices-lost-edit`

- **What was wrong.** The Model Prices page copies the server's catalog into its form whenever the form holds no unsaved edit. An edit or a file import made between a render and the effect of that render was replaced by the server's copy: the page said "Unsaved changes" but showed the old prices. The window is a few milliseconds, but it failed `model-prices.test.tsx` in `main`'s CI.
- **Fix** (`ui/manager/src/pages/model-prices.tsx`). The copy is applied only if the form is still the one the effect saw.
- **Test.** `model-prices.test.tsx` deletes a price the moment the page appears. Without the fix it fails every time, with the same error as in CI.
