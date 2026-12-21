## 🔧 fix(org): charge a document spend owner without a tenant to the same org key the gate admitted (2026-12-19)

**Repo:** EDDI (`feat/org-6-quota-keys`)

### What changed and why

- **`SystemSpendMeter` resolves an owner with no explicit tenant to the bound org's quota key
  (`OrgQuotaKeys.current`)**, as `DocumentSpendGate` already does for admission and release.
  Before, with multi mode on, the gate held and released against the org while the charge landed
  on the deployment default. The key is resolved when the charge is made, so a charge carried
  over a quota-store outage keeps it. Single mode is unchanged. `SystemSpendMeterOrgKeyTest`
  covers both modes.
- **`OrgEntryPointBindingTest` now scans `StartupEvent` observers that take further
  parameters**, not only the single-parameter form, so such an observer cannot slip past the
  `OrgJobs` check. A test pins the pattern for one, several and non-startup observers.
- **Two startup observers that main added are bound through OrgJobs:** PageRenderAvailability and
  DiscordMetrics, which OrgEntryPointBindingTest found unbound after the merge.
- **Three guards that only failed together with newer main are met:** `IngestionPipeline` charges and
  checks the tenant budget under `OrgQuotaKeys.current`, `CallerTokenChainStartupCheck` binds its
  startup observer through `OrgJobs`, and `OperatorRevisionCheck` leaves `OrgHandOffGuardTest`'s
  not-yet-propagating list now that its worker carries the org.
- **OrgHandOffGuardTest no longer skips a public interface wholesale.** An interface is judged by the bodies of its default and static methods only (its signatures hand nothing off), so a default method that submits to an executor without carrying the org is caught. Fixtures cover both.
