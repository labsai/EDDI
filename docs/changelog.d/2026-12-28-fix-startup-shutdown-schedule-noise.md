## 🐛 fix: startup, shutdown and schedule noise found by the 6.8.0 live test (2026-12-28)

**Repo:** EDDI (`fix/startup-shutdown-schedule-noise`)

### What changed and why

- **Org fallback log.** `[SECURITY] org data accessed without an org binding` is logged at DEBUG, not WARN. Only single
  mode reaches that line (multi mode throws instead), and nothing is wrong with such a deployment. The metric
  `eddi.org.context.fallback` and its observer are unchanged.
- **Full turn queue.** A refused turn (full per-conversation queue, coordinator capacity, shutting down) is one WARN
  line without a stack trace; it was an ERROR. Other failures to submit stay ERROR.
