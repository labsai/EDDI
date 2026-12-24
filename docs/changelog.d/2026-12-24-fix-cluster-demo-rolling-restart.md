## 🐛 fix(cluster-demo): the rolling restart takes a stopping node out of nginx (2026-12-24)

**Repo:** EDDI (`fix/cluster-demo-rolling-restart`)

### What changed and why

With the shutdown fix of #1776, scenario 4 of the cluster demo still failed in 2 of 10 jobs, with 3 answers of 502 in 30 node restarts. The nginx log of one of those jobs shows both of its 502s in the second in which the node closed its HTTP server ("upstream prematurely closed connection"). The turns had not run; each ran once, on the client's retry. #1776 documents that gap as not covered: the demo's nginx kept routing to a node until it was gone, which a Kubernetes Service does not do.

- [`demo.py`](../../scripts/cluster-demo/demo.py): scenario 4 marks the node `down` in nginx about half a second after its readiness goes down on SIGTERM, inside the 3 s readiness grace, and adds it again once it is ready.
- The scenario now also sends one turn straight to each stopping node during its grace and requires a 200 (`turns_in_grace`). Before, HTTP closing at SIGTERM showed only when a request happened to hit that moment.
- Only the turn pool drops the node. The `/mcp` pool keeps it: moving an MCP client to another node would lose its session.
- A node that is not ready again 240 s after its restart now fails the scenario. The restart is also waited for when a step failed, so the next scenario does not get a node that is still starting.

### Design decisions

- 502 stays a failure. Tolerating it would also hide a real one.
- nginx still routes to the node for that half second, so turns behind the proxy are served in the grace too.
- Not covered: a proxy that keeps routing to a node until it is gone can still see a rare 502.
