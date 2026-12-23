## fix(shutdown): keep the HTTP server open through the readiness grace and the drain (2026-12-22)

**Repo:** EDDI (`fix/http-open-during-shutdown-drain`)

### Problem

On SIGTERM, `GracefulShutdownService` takes readiness DOWN, keeps admitting turns for 3 s and then drains
the running ones. It did this on Quarkus' `ShutdownEvent`, which comes after Quarkus has closed the HTTP
server. Nothing could reach the node during the grace, and a turn that finished during the drain was stored
while its caller got no answer. Behind a proxy that is a 502.

- In the nightly cluster demo, 61 of the 87 rolling-restart runs since 2026-11-06 had at least one 502 and
  none had a 409 or 503. In the 12 restarts whose node logs were read, a node serving 5-7 turns/s logged no
  new turn during its 3 s grace.
- Not new in 6.8: the shutdown code of Quarkus 3.40, which 6.7.x uses, has the same order.
- The `server_shutdown` event of the SSE streams hung on the same Quarkus event.

### What changed

- `application.properties`: `quarkus.shutdown.delay-enabled=true`, a build-time switch. Quarkus then fires
  `ShutdownDelayInitiatedEvent` and waits for its observers before it stops any service.
- `GracefulShutdownService` runs the grace, the drain and the coordinator's shutdown on that event, once.
  `ShutdownEvent` stays as the fallback. A failing drain no longer keeps later observers from running.
- `SseStreams` announces the shutdown on the same event, after the drain.
- `quarkus.shutdown.timeout=1s`: a turn leaves the queue when its reply is handed over, not when it is
  written, so HTTP waits up to 1 s more for open responses. Quarkus also answers with `Connection: close`
  from SIGTERM on.
- `scripts/cluster-demo/demo.py` sets `eddi.vault.allow-plaintext-remote-hosts` for its nodes. The mock LLM is
  plain `http`, so the vault refused its made-up key and every scenario that needs a model call failed.
- Scenario 13 of the demo expected a fenced turn to be replayable. Its caller is answered 409 and told to retry, so the
  replay is refused since the dead letter is marked `answeredRetry`; the demo, its README and `docs/clustering.md` say so.
- `GracefulShutdownIT` sends a real SIGTERM and requires answers through the grace. A unit test pins the
  two properties.

### Design decisions

- `quarkus.shutdown.delay` stays unset: it would add a second wait after the drain.
- Helm and k8s are unchanged, but the margin is thinner. A drain that uses its whole budget now ends after
  5 + 3 + 20 + 1 = 29 s of 30 s, or 5 + 3 + 65 + 1 = 74 s of 75 s in cluster mode, which leaves 1 s (before: 2 s)
  for the rest of the shutdown. The chart's grace-period check does not count the extra second.
- Quarkus also fires the pre-shutdown event when startup failed. The drain is skipped then, so the startup
  error is not logged 3 s late.
- A stream that stays open (MCP, for example) makes a shutdown use the full second, and Quarkus then logs
  `Timed out waiting for graceful shutdown`.
- Turns that arrive after the grace, while the drain runs, now get EDDI's own 503. Before, the connection
  was refused.

### Verification

The unit tests and repository guards for the touched areas pass. The Quarkus order was read from the
4.0.2.1 bytecode. Still owed: `GracefulShutdownIT` against the real container (CI runs it) and the cluster
demo's rolling restart (scenario 4), which covers turns that are running at SIGTERM.
