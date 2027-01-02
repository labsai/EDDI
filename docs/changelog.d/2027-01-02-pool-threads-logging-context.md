## 🔒 fix(logging): a pool thread no longer logs under the conversation that started it (2027-01-02)

**Repo:** EDDI (`fix/log-credential-scrub-by-value`)

### What changed and why

A platform thread copies the inheritable thread-locals of the thread that creates it, and Quarkus keeps the logging
context in one. EDDI's pools create their threads on first use, often from a conversation's turn. From then on that
worker logged everything, for every conversation, under the first one's id, and the owner of that conversation could
read the lines through MCP `read_agent_logs`.

- **All pools and platform threads use `PoolThreads`,** whose threads inherit no such context. They keep the class
  loader `new Thread` would have given them, which a thread that inherits nothing otherwise loses.
- **The SSE disconnect pool** keeps virtual threads, so it had the same fault and uses the same factory. Executors with
  one virtual thread per task are unchanged: their context belongs to the task.
- `PoolThreadsTest` fails on a new pool or `new Thread` that does not use the factory.

**Files:** [`PoolThreads.java`](../../src/main/java/ai/labs/eddi/utils/PoolThreads.java)
