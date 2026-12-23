## 🐛 fix(cluster-demo): a run without LLM calls stops, and scenarios 1 and 9 check what they claim (2026-12-23)

**Repo:** EDDI (`fix/cluster-demo-checks`)

### What changed and why

Until #1776 the demo's nodes could not call the mock LLM, and the demo did not say so: a turn whose LLM task failed still answers 200. These are the leftovers of that investigation, all in [`demo.py`](../../scripts/cluster-demo/demo.py).

- **Preflight:** before the first scenario, one turn per node (up to three attempts) has to reach the mock LLM and leave its conversation `READY`. Otherwise the run stops and prints the node's last errors. It also stops when the agent is not deployed on every node within 60 s.
- **Scenario 1** passed with no LLM call at all, because its overlap and ordering checks hold for an empty list. Every turn answered 200 now has to be one the mock saw.
- **Scenario 9** counted a result as allowed when its text contained `42` anywhere, including the provenance lines around a refusal, and failed once on MongoDB with 14 allowed and 5 denied out of 15 calls. It now compares the tool's own output, and every call has to be either allowed or denied.
- **The nginx log** is saved next to the node logs, so a 502 in scenario 4 comes with its reason.

### Design decisions

- The preflight runs for every `--only` selection, also for scenarios that need no LLM: a stack that cannot reach the mock is broken.
- Not covered: a turn of several seconds that is running when its node shuts down. The mock answers scenario 4's turns at once.
