## 🐛 fix(streaming): a race could lose a streamed reply (2026-12-28)

**Repo:** EDDI (`fix/sse-response-head-race`)

### What changed and why

A streaming resource method hands its `SseEventSink` to the turn thread and
returns. The request thread (`SseEventSinkImpl.sendInitialResponse`) and the
turn thread's first send could then write the response head at the same time.
The losing write failed with "Response head already sent", EDDI took the closed
stream for a client disconnect, cancelled the turn and discarded it. The client
got HTTP 200 and a stream that ended without `done` or `error`.

- **Agent `say` and the group discussion streams:** the request thread writes
  the response head, with no body, after admission and before the hand-off
  (`SseResponseHead`). `sendInitialResponse` then skips it. The bytes a client
  receives are those it got when the request thread won the race. A comment
  frame would have been visible: the Quarkus REST client, which the Quarkus SDK
  uses, turns a comment-only block into an event.
- **`/resume/stream`:** the hand-off is inside `resumeStreaming`, and it can
  still refuse (a full queue) after the turn has been built. So the stream is
  *held*: events and the close of the turn wait in the channel until the request
  thread has accepted the decision and written the head. Refusals stay plain
  HTTP errors.
- **Log, coordinator and cluster admin streams:** the same head write, done
  before the sink is given to a listener or pinger.
- **`/engine/userevents`** needs no change (the request thread writes `ready`
  first, and every writer holds the connection's monitor). **`/v1` and A2A** write
  one response body from one thread.
- **Manager, Platform Operator chat:** a stream that ends without `done` or
  `error` now shows "Connection lost" instead of an empty bubble. The shared
  conversation controller already did.

**Files:** [`SseChannel.java`](../../src/main/java/ai/labs/eddi/engine/internal/SseChannel.java),
[`SseResponseHead.java`](../../src/main/java/ai/labs/eddi/engine/internal/SseResponseHead.java),
[`RestAgentEngineStreaming.java`](../../src/main/java/ai/labs/eddi/engine/internal/RestAgentEngineStreaming.java),
[`use-operator-chat.ts`](../../ui/manager/src/hooks/use-operator-chat.ts)

```regression-note
| 2026-12-28 | A streamed reply could be lost: HTTP 200, then a stream with no `done` or `error` | Request thread and turn thread both wrote the response head | The request thread writes the response head before any other thread may write | — |
```
