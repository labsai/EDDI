## 🐛 fix(cluster-demo): the demo nodes may call their plaintext mock LLM, and a run without LLM calls stops (2026-12-22)

**Repo:** EDDI (`fix/cluster-demo-llm-calls`)

### What changed and why

Scenarios 2, 5, 7, 9, 10, 11 and 13 of the nightly `Cluster demo` jobs failed in every recorded run (since 2026-11-06) with `llm_calls: 0` and conversations in `ERROR`. The node logs of runs 49447513970 and 50714308526 name the cause for each turn: `VaultHostAllowlist$HostRefusedException: LLM provider 'openai' sends ${vault:...apiKey} to host.docker.internal:18210 over unencrypted http`. #1175 (2026-11-02) refuses a vault secret over plaintext to a remote host unless `eddi.vault.allow-plaintext-remote-hosts=true`. The load-test stack and the multi-process suite got that setting; the demo did not.

- [`demo.py`](../../scripts/cluster-demo/demo.py) sets `EDDI_VAULT_ALLOW_PLAINTEXT_REMOTE_HOSTS=true` on its nodes.
- One turn per node (up to three attempts) now has to reach the mock LLM before the first scenario; otherwise the run stops and prints the node's last errors.
- The nginx log is saved next to the node logs, so a 502 in scenario 4 comes with its reason.
- Scenario 1 passed with no LLM call at all, because its overlap and ordering checks hold for an empty list. Every turn answered 200 now has to be one the mock saw.

### Design decisions

- The opt-in belongs on the throw-away stack: the refusal is correct in production.
- Scenario 4 still fails on a 502. Those 502s are not caused by this harness fault and its check is not loosened: in the node logs, a stopping node that served 5 to 7 turns a second logs no new turn during the 3 s readiness grace in which it reports that turns are still admitted. That points at the HTTP listener closing before the grace, which is a matter for a separate change.

### Not verified

The changed demo has not been run end to end. The LLM scenarios have never passed in CI, so they may show further faults once their LLM calls work.
