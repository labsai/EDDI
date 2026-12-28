## 🐛 fix: startup, shutdown and schedule noise found by the 6.8.0 live test (2026-12-28)

**Repo:** EDDI (`fix/startup-shutdown-schedule-noise`)

### What changed and why

- **Org fallback log.** `[SECURITY] org data accessed without an org binding` is logged at DEBUG, not WARN. Only single
  mode reaches that line (multi mode throws instead), and nothing is wrong with such a deployment. The metric
  `eddi.org.context.fallback` and its observer are unchanged.
