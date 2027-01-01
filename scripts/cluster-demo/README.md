# Cluster demo

Builds the cluster topology of [Clustering](../../docs/clustering.md) in Docker and runs the
failure scenarios in the table below against it, each with a PASS/FAIL verdict and the numbers
behind it. The page's residual limitations, such as an `autoDeploy=false` undeploy event lost
while NATS is down, are not among them.

```
             127.0.0.1:7230  nginx, round robin, no affinity
                   │
   ┌───────────────┼───────────────┐
 eddi-1 :7211   eddi-2 :7212   eddi-3 :7213     one build of this branch, -Xmx768m each
   └───────┬───────┴───────┬───────┘
     nats-1..3 (R3, password)   MongoDB :27310 or PostgreSQL :54410
                   │
          mock LLM on the host :18210 (logs every request)
```

The three EDDI nodes run the **published** `labsai/eddi` image with your locally built
`target/quarkus-app` mounted over `/deployments`, so the demo exercises exactly one build inside
the shipped runtime. Nothing listens beyond `127.0.0.1` except, on Linux with Docker Engine, the mock LLM, which `demo.py` binds to the docker bridge gateway (what `host.docker.internal` resolves to there) so the nodes can reach it. Docker Desktop, on Linux as elsewhere, forwards `host.docker.internal` to the host's loopback, so there the mock stays on `127.0.0.1`. `demo.py` stops if the mock does not come up listening. When you start the mock by hand, set `MOCK_LLM_BIND` the same way — the `--external-mock` example below does.

## Run it

Needs Docker, Python 3.10+ and a build of this checkout. It pulls `labsai/eddi:6.5.0`,
`nats:2.11-alpine`, `natsio/nats-box:0.16.0`, `nginx:1.27.3-alpine` (1.27.3 or later: older nginx refuses the `resolve` upstreams) and `mongo:7.0.43` or
`postgres:16-alpine`; the host needs about 5 GB of free memory.

```bash
./mvnw package -DskipTests -DskipUi=true
export EDDI_APP="$PWD/target/quarkus-app"

# everything, MongoDB; tears the stack down afterwards
python scripts/cluster-demo/demo.py

# the same on PostgreSQL
python scripts/cluster-demo/demo.py --db postgres

# a subset, keeping the stack up between runs. With Docker Engine on Linux the
# nodes reach the mock through the bridge gateway, so it has to listen there.
if [ "$(uname -s)" = Linux ] && [ "$(docker info --format '{{.OperatingSystem}}')" != "Docker Desktop" ]; then
  export MOCK_LLM_BIND="$(docker network inspect bridge --format '{{(index .IPAM.Config 0).Gateway}}')"
fi
python scripts/cluster-demo/mock_llm.py scripts/cluster-demo/mock-requests.jsonl 18210 &
python scripts/cluster-demo/demo.py --external-mock --keep --only 1
python scripts/cluster-demo/demo.py --reuse --only 2,3

# the before picture: the stock image, which has no cluster mode
python scripts/cluster-demo/demo.py --baseline
```

Each run writes `results-<db>[-s<scenarios>].json` and the logs of the three nodes and nginx (`logs-<db>…/`)
next to the script and prints one line per scenario: `PASS`, `FAIL`, or `N/A` with the reason
when a scenario cannot be driven through the public API. `--app` defaults to `$EDDI_APP`, then to
this checkout's `target/quarkus-app`.

On Docker Desktop the nodes reach the mock LLM through `host.docker.internal`, and that path
occasionally stalls for a while around container restarts; a turn that hits it fails with 408 and
the node log shows `HTTP connect timed out`. Scenario 4 counts such a 408 as a failure — read the
node logs before blaming the cluster.

`/mcp` is routed by client address in `nginx-demo.conf`: an MCP session lives on the node that
opened it (see [Clustering](../../docs/clustering.md#residual-limitations)). For the same reason
scenario 4 takes a stopping node out of the turn pool only, not out of the `/mcp` pool.

## Scenarios

Before the first scenario, one turn per node has to reach the mock LLM and leave its conversation
`READY`; otherwise the run stops and prints the node's last errors. A turn whose LLM task failed
still answers 200, so without this check several scenarios pass with no LLM call behind them. The
nodes set `EDDI_VAULT_ALLOW_PLAINTEXT_REMOTE_HOSTS=true` because the mock is plain http and the
agent's vaulted API key is refused over plaintext to a remote host otherwise (see
[Destination allow-list](../../docs/secrets-vault.md#destination-allow-list-allowedhosts)).

| # | What it does | Passes when |
|---|---|---|
| 1 | 18 concurrent slow turns and 120 instant turns of one conversation, spread over the three nodes | Every turn answered 200 reached the mock LLM, which saw no two calls of the conversation overlap; every call carried the previous call's user message, nothing stored twice or lost |
| 2 | `docker kill` (SIGKILL) of the node running a slow turn, then a turn on another node | The next turn succeeds once the lease expires (≤ `eddi.cluster.lease.ttl`), the killed turn is not stored, the conversation is `READY` |
| 3 | Stop one NATS node, then all three, then start them again | One node down: nothing visible. All down: every node reports `degraded`, readiness stays UP, turns keep working. Afterwards all nodes reconnect |
| 4 | Restart the three nodes one after another (graceful, 70 s) under continuous load through nginx. As on Kubernetes, nginx stops routing to a node shortly after it reports not ready, inside its 3 s readiness grace | A turn sent straight to the stopping node in that grace is answered 200. No request fails other than 409 (with `Retry-After`) or 503 from a draining node, both retried by the client; no accepted turn is lost, HITL crash recovery never touches a live conversation |
| 5 | Cancel a running turn through another node; GDPR-erase a user on node 1 while their turn runs on node 2 | The turn stops on the node that runs it |
| 6 | Undeploy on node 1 | Nodes 2 and 3 stop serving the agent within seconds; a redeploy propagates too |
| 7 | Rotate a vault secret on node 1 | Node 3's next LLM call carries the new key (seen in the mock's `Authorization` hash) |
| 8 | Replay a nonce | `N/A`: signed envelopes are produced and checked inside EDDI only, so no replay can be sent from outside; the scenario lists the shared buckets and names the unit tests that cover it |
| 9 | 15 tool calls across the nodes against a global limit of 10/min | Exactly 10 allowed cluster-wide |
| 10 | A paginated tool response stored on node 1 | Its page 2 is fetched through node 2 |
| 11 | HITL pause on node 1 | Resumed through node 2 |
| 12 | Audit chains of the conversations above, written by three nodes | `/auditstore/verify` reports no break, no sequence-collision warning |
| 13 | A zombie write: the lease is deleted under a running turn and another node takes the conversation | The late write is fenced and dead-lettered; every node lists it; replay on node 3 is refused with 409, because the caller was already told to send the turn again; discard answers 204 then 404 |
| 14 | `--baseline`: the stock image with three nodes | Shows the overlapping turns cluster mode prevents |

The mock LLM (`mock_llm.py`) answers in OpenAI format and logs each request with its start and
end time, message count, previous user message and a hash of the `Authorization` header. A user
message containing `nap` takes 2 s, `slow` 70 s; `usetool:<name>:<json>` makes it call a tool.
