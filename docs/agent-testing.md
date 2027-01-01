# Agent Testing — Golden Conversations

An **agent test suite** is a set of scripted conversations with an agent, and for
each turn a statement of what must be true afterwards: which actions fired, which
properties were set, which tools were called, what the output says, what it cost.
EDDI runs the suite against an agent version and records a pass/fail result per
case and turn.

Because EDDI is config-driven and records every turn in conversation memory, the
strongest assertions do not depend on how an LLM words its answer: *"the
`store_city` action fired and `city` is `Vienna`"* holds or it does not. Output
regexes are there too, as the secondary signal.

> **Scope.** This page describes suites, runs, tool mocks, REST, MCP and the
> Manager: suites are edited under **Resources → Test Suites**, and an agent's
> detail page has a **Golden conversations** section (**Quality** tab) that starts a run, cancels
> one in progress and shows its results. Generating a suite from a recorded
> conversation, an LLM-as-judge expectation and a deployment gate are planned
> follow-ups. Suites are not yet included in agent export ZIPs.

## Concepts

| Term | What it is |
|---|---|
| **Suite** | A versioned configuration document (`/testsuitestore/testsuites`), like a rule set or an LLM config |
| **Case** | One scripted conversation: a list of turns, optional context, `repetitions` and `passRate` |
| **Turn** | One user input and its `expect` block |
| **Run** | One execution of a suite against one agent version; a stored record with per-case, per-turn results |
| **Mock** | A substitute response for a tool call — a test never reaches a real endpoint unless the suite says so |

### How a run executes

1. `POST /agenttests/runs` names a suite and an agent (versions optional — the
   current ones by default).
2. The agent version is **deployed to the `test` environment** if it is not already
   (through the normal deploy, so the caller needs deploy rights). Production is
   never touched. If a *newer* version of the agent is also deployed to `test`, the
   run is refused with 409 — new conversations always start on the newest ready
   version, so the run would silently test the wrong one.
3. The run is recorded as `RUNNING`, with the node executing it (`ownerNode`), and
   the call returns **202** with the run id. A node runs at most
   `eddi.agent-tests.max-concurrent-runs` at once; that is checked *before* the
   deploy of step 2, so a request refused with 429 has deployed nothing.
4. In the background, every case runs once per repetition, each in its own
   conversation (environment `test`, user id `agent-test:<runId>:<case>:<repetition>`).
   Up to `eddi.agent-tests.max-parallel-cases` conversations run at once.
5. After each turn the stored conversation memory is read and the turn's
   expectations are checked.
6. Every test conversation is ended and **permanently deleted** afterwards, unless
   the run asked for `keepConversations: true`.
7. The run record is updated to `PASSED`, `FAILED`, `ERROR` or `CANCELLED`, and one
   summary entry is written to the [audit ledger](audit-ledger.md)
   (`taskId: ai.labs.agenttest`). While it runs, the record's `heartbeatAt` is
   refreshed every 30 seconds (see [Known limitations](#known-limitations)).

### What a test conversation does not do

- **It neither reads nor writes long-term user memory.** A test must not change
  what real users have stored, and must not pass or fail because of it.
- **It never executes a tool call unless the suite opts in** — see
  [Tool mocking](#tool-mocking).
- **It never waits for a human.** A HITL pause (`PAUSE_CONVERSATION` or a gated
  tool call) is either decided by the suite — see
  [Testing human approvals](#testing-human-approvals) — or, when the suite names
  no decision, an observable outcome: assert it with
  `"conversationState": "AWAITING_HUMAN"`. Any later turn of that case then fails
  with *"the conversation is AWAITING_HUMAN"*, and the conversation is ended
  (which resolves the pause and is audited as `system:agent-test`). Approval
  notifications go only to channel-started conversations (e.g. Slack), so none is
  sent for a test.
- **Dream consolidation never runs for it** — Dream runs on per-user schedules,
  and a test user has neither a schedule nor any stored memory.

## Suite reference

```json
{
  "name": "Booking agent — core flows",
  "defaults": { "toolMode": "mock", "unmockedTools": "fail", "repetitions": 1, "passRate": 1.0, "turnTimeoutSeconds": 120 },
  "maxCostPerRun": 1.0,
  "toolMocks": [
    { "tool": "getAvailability", "argsSubset": { "city": "Vienna" },
      "response": { "httpCode": 200, "body": { "rooms": 3 } } },
    { "tool": "createBooking", "response": { "httpCode": 403, "body": "forbidden" } }
  ],
  "cases": [ {
    "name": "greeting then availability",
    "context": { "language": "en" },
    "turns": [
      { "input": "hello", "expect": { "actionsContain": ["greet"] } },
      { "input": "rooms in Vienna tomorrow?",
        "expect": {
          "toolCalled": [ { "tool": "getAvailability", "argsSubset": { "city": "Vienna" } } ],
          "toolNotCalled": ["createBooking"],
          "properties": { "city": { "equals": "Vienna" } },
          "outputMatches": "(?i)3 rooms",
          "maxCostUsd": 0.02
        } }
    ]
  } ]
}
```

### Top level

| Field | Default | Meaning |
|---|---|---|
| `name`, `description` | — | For people |
| `defaults` | see below | Per-case defaults |
| `maxCostPerRun` | `1.0` | Dollar ceiling for the whole run, checked before every turn against the summed `audit:cost` of all turns so far (start turns included). Reaching it stops the run; it ends `FAILED` with `costCeilingReached: true` |
| `toolMocks` | none | See [Tool mocking](#tool-mocking) |
| `cases` | — | The scripted conversations |

### `defaults`

| Field | Default | Meaning |
|---|---|---|
| `toolMode` | `mock` | `mock`: tool calls get their mock; `live`: every call runs for real |
| `unmockedTools` | `fail` | With `toolMode: mock`, what a call without a mock does. `fail`: not executed, the case fails. `live`: it runs for real |
| `repetitions` | `1` | How often each case runs (1–20) |
| `passRate` | `1.0` | Fraction of repetitions that must pass, 0–1. `repetitions: 5, passRate: 0.8` means "at least 4 of 5" |
| `turnTimeoutSeconds` | `120` | A turn that takes longer fails. A turn that pauses and is resumed shares this budget across its resumes |
| `approval` | none | How a HITL pause is decided when neither the turn nor its case says — see [Testing human approvals](#testing-human-approvals). `{"decision": "APPROVED"}` approves every pause |
| `maxOutputChars` | `2000` | How much of each turn's output text the run record keeps (0–20,000) |

A case may override `repetitions` and `passRate`, and set `approval` for its turns.
`context` on a case is sent with every turn; `context` on a turn is applied on top.
A string becomes a `string` context, an object an `object` context, a list an
`array` context. `secretContext` on a case is sent as **secret** context with
every turn — and sent again when a pause is resumed, since the engine replaces
secret context with a placeholder when a turn pauses (see
[HITL → Secret context on resume](hitl.md#secret-context-on-resume)).

A suite never stores a credential, so each `secretContext` value is one of:

- **a vault reference**, `"${vault:crm-test-key}"` (or `${vault:tenant/key}`). It
  is resolved in memory, for the agent under test, each time it is sent — at the
  start, on every turn, and with every `APPROVED` or `REJECTED` decision (a
  `TIMEOUT` is decided by the timeout handler, which, like every timeout, passes
  no context). The resolved value never reaches the run record: it is scrubbed —
  as it is and in its JSON-escaped forms — from every recorded output, tool and
  gated-call argument, captured value, expectation value and message, whatever key
  or text it turns up under. The secret must exist and be granted to the agent
  under test (an empty or `*` grant counts), and whoever starts the run must be a
  member of the space a `${vault:<tenant>/…}` reference names, as for deploying an
  agent (otherwise starting the run is refused with 403). If the secret is missing
  or not granted, the case fails before the conversation starts, naming the key
  and the reason, and the reference is never sent as its literal text. A secret
  that lists `allowedHosts` cannot be used here: the agent under test receives the
  plain value and may place it in any request, so the list could not be enforced.
  Saving such a suite and starting such a run are refused with 400, naming the case,
  the key and the secret.
  Use a test credential without a host list (you can still grant it to the agent
  under test only), or write `${vault:...}` in the API call's header, where the
  host is checked on every call;
- **a fixture marker**, `"fixture-test-token"`: `fixture-` or `fixture_` followed
  by letters, digits, `.`, `_` or `-`. It is unmistakably a test value and is sent
  as it is — for a mocked or test endpoint that accepts any token.

Anything else is refused when the suite is saved (400), and the message names the
key, never the value.

```json
"secretContext": { "userToken": "${vault:crm-test-key}", "sessionId": "fixture-session-1" }
```

### Expectations (`expect`)

Every present field must hold. Every one that does not is reported, with the
expected and the actual value.

| Field | Holds when |
|---|---|
| `actionsContain` | every listed action fired this turn |
| `actionsExact` | exactly these actions fired, in this order |
| `properties` | for each named conversation property: `{"equals": v}` (value equal; `3`, `3.0` and `"3"` are equal, objects and lists compare structurally), `{"matches": "regex"}`, `{"exists": true}` or `{"absent": true}` |
| `outputContains` | the turn's output text contains the string (case-sensitive) |
| `outputMatches` | the output text matches the regex (`find`, not a full match) |
| `toolCalled` | each listed tool was called this turn; with `argsSubset`, with arguments that contain those key/values |
| `toolNotCalled` | none of the listed tools was called |
| `maxToolCalls` | at most this many tool calls |
| `maxCostUsd` | the turn's `audit:cost` was at most this |
| `conversationState` | the state after the turn: `READY`, `AWAITING_HUMAN`, `ENDED`, `ERROR`, `IN_PROGRESS`, `EXECUTION_INTERRUPTED` |
| `approvalRequested` | each listed tool call was **gated for human approval** this turn; with `argsSubset`, with arguments (as an approver sees them, redacted) that contain those key/values |
| `noApprovalRequested` | `true`: the turn did not pause for a human at all |

A turn that ends in `ERROR` or `EXECUTION_INTERRUPTED` fails, whatever else its `expect` says and
also when it has none: the turn's pipeline did not finish. The one exception is a turn whose
`expect.conversationState` names that state, for a case that tests the failure itself.

Tool expectations see every call of the turn — LLM tool calls of any source,
rule-triggered httpcalls and rule-triggered MCP calls — mocked, refused or live,
including the calls an approval let run. A gated call that was rejected never ran,
so it is not among them.

**`argsSubset` values.** Equality is the default (`3`, `3.0` and `"3"` are equal,
objects compare as subsets). Two additions, for `toolCalled` and
`approvalRequested` (not for mock matching):

- a **numeric comparison** — `{"limit": {"gte": 21}}`, with `gt`, `gte`, `lt`,
  `lte`, combinable (`{"gt": 0, "lte": 50}`). It compares when the argument
  itself is not an object, so a subset written before comparisons existed, against
  an object argument (`{"filter": {"gte": 5}}` matching `{"filter": {"gte": 5, …}}`),
  still means what it meant;
- a **captured value**, `"${name}"` — see [Values carried between turns](#values-carried-between-turns).

**Regexes are bounded.** A pattern may be at most 500 characters (checked when the
suite is saved) and one match may take at most 250 ms; a match that runs out of
time fails its expectation with `<regex timed out>`. A suite therefore cannot hang
the runner with a catastrophically backtracking pattern.

The time limit only sees work that reads the text, and a counted repetition of
something that can match empty reads nothing: `(?:(?:){99999}){99999}` spins
ten billion times against any output. So counted minimums (`{n}`, `{n,}`,
`{n,m}`) applied to a group, an anchor or a back-reference may force at most
1,000 iterations in total — nested counts multiply, and the counts across the
pattern add up. Counts on a single character, class or escape (`\d{4}`,
`[a-z]{2,8}`) are not limited, since each iteration reads the text. The
comments flag `(?x)` is not supported. Such a pattern is rejected when the suite
is saved, and one saved before the check existed fails its expectation with
`<regex timed out>` without being run.

### Limits

Checked when a suite is saved (400 naming the field): at most 200 cases, 50 turns
per case, 20 repetitions, 500 mocks, and 2,000 turns per run in total (cases ×
repetitions × turns). Invalid regexes, unknown modes and states are rejected too.
Also: `maxCostPerRun` between 0 and 100 (USD), at most 20,000 characters per turn
`input`, `turnTimeoutSeconds` between 1 and 900, `maxOutputChars` between 0 and
20,000 with turns × `maxOutputChars` at most 4,000,000, an `approval` whose
`decision` is `APPROVED`, `REJECTED` or `TIMEOUT` (notes up to the engine's limits),
a `capture` with an identifier name and a JSONPath-lite path, a `${name}` only
where an earlier turn of the same case captures `name`, and `secretContext` values
that are vault references or fixture markers.

## Testing human approvals

An agent that gates tool calls (`hitlConfig.toolApprovals`) or pauses a turn
(`PAUSE_CONVERSATION`) can be tested end to end: the suite says how each pause is
decided, and the runner applies that decision **through the same resume the REST
`POST /agents/{conversationId}/resume` uses** — then the rest of the turn runs and
its expectations are judged on the result.

```json
"approval": { "decision": "APPROVED", "note": "go ahead",
              "perCall": { "post_mail": { "decision": "REJECTED", "note": "not yet" } } }
```

| Field | Meaning |
|---|---|
| `decision` | `APPROVED`, `REJECTED` or `TIMEOUT` |
| `note` | The reviewer's note. On a rejected tool call the model receives it, as it would from a person |
| `perCall` | Per gated call, keyed by **tool name** (or by `callId`): `APPROVED` or `REJECTED`. Calls not listed take `decision`. Tool pauses only, not with `TIMEOUT`; a `REJECTED` pause cannot approve a call — set `decision: APPROVED` to mix outcomes |

Where it goes: on a **turn**, on a **case** (for all its turns) or in
**`defaults`** (for the whole suite — `{"decision": "APPROVED"}` approves every
pause). The most specific wins. With none of them, and no approval expectation on
the turn, a pause is left exactly as before: the case stops there.

How a decision is applied:

- **`APPROVED` / `REJECTED`** — a decision bound to that pause (its `pauseId` and,
  when it has one, `planHash`), made — and recorded — as the **user who started
  the run**: a person, not `system:*`, so a rejection note reaches the model as a
  reviewer's note, and the engine checks it as that person's decision (a
  [mandatory approval](hitl.md#mandatory-approvals) is checked against its approver
  rule like any other). Approved calls run like any call of the test: against their
  mock, or live only if the suite opted in. The case's `secretContext` is re-sent
  with it.
- **Approving a live call takes the approver's rights.** An approval that would let
  a gated call run for real — the suite sets `toolMode: live` or
  `unmockedTools: live` and the call has no mock — or, for a rule pause, let the
  rest of such a turn run, is applied only when the run's starter could have
  given it through `POST /agents/{conversationId}/resume`: an `eddi-admin` or an
  `eddi-approver` (anyone, with authorization off). Otherwise it is refused before
  the engine sees it, the refusal is recorded on the turn (`may not approve`), and
  the turn is judged on the paused state. Approving into a mock, rejecting and
  `TIMEOUT` need no role: they reach nothing outside.
- **`perCall` keys must match.** A key that is neither a tool name nor a call id of
  the pause refuses the decision — *"the perCall key '…' matched no gated call;
  pending: …"* — as the resume endpoint answers an unknown `callId` with 400.
- **`TIMEOUT`** — the pause's **real timeout policy** runs, now: the runner calls
  the handler the timeout scheduler calls when the schedule fires
  (`HitlTimeoutHandler`), with the pause's effective policy, so no wall-clock
  time passes. `AUTO_APPROVE` / `AUTO_REJECT` resume it as `system:timeout`,
  `ABORT` cancels the pause, and under `WAIT_INDEFINITELY` nothing happens — the
  turn ends `AWAITING_HUMAN`, which is the honest outcome. Like every timeout, it
  carries no secret context. If the resumed turn outlasts the turn timeout, the
  turn fails as timed out and its cost is charged when it settles. It is not
  counted in the production `eddi_hitl_timeout_count` metric. See
  [HITL → Effective timeout policy](hitl.md#effective-timeout-policy) for which
  policy a tool pause gets.
- **Re-pauses.** A resumed turn that pauses again (the model re-proposes a call
  after a note) is decided again with the same `approval`, up to 10 pauses per
  turn — the engine's ceiling for `maxPausesPerTurn` (whose default, 3, an agent
  usually reaches first). At 10 the runner stops deciding, records that on the
  turn (`stopped deciding`) and the turn ends paused.
- **A refused decision** — refused by the runner (an unknown `perCall` key, a live
  approval the starter may not give, a secret that cannot be resolved) or by the
  engine (400 or 409: an unknown call, a mandatory approval the starter may not
  give, an agent not deployed) — is recorded on the turn with the reason, and the
  turn is judged on the paused state.

### Values carried between turns

A turn can **capture** a value from its tool results — a mocked or a real one —
and a later turn of the same case can require it as an argument:

```json
"capture": { "createdId": { "tool": "post_courses", "path": "$.body.data.course.id" } }
…
"expect": { "toolCalled": [ { "tool": "post_sessions", "argsSubset": { "courseId": "${createdId}" } } ] }
```

`path` is **JSONPath-lite**: `$`, then `.name` and `[index]` steps — nothing
else. `tool` is optional (the first result the path resolves in). The result read
is the one the model received, as the turn's tool trace stores it (secret-redacted):
an httpcall tool's result is `{"httpCode": …, "body": …}`, so its path starts with
`$.body`; any other tool's result is its body itself. Rule-triggered httpcalls and
MCP calls have no LLM trace and cannot be captured from. A capture that finds
nothing fails its turn (`capture.<name>`). `"${name}"` alone stands for the
value itself (a number stays a number); inside longer text it is replaced by the
value's text (`"/courses/${createdId}/sessions"`). A name no earlier turn
captured is refused when the suite is saved, and fails the expectation at run time
— it is never compared as the literal text `${name}`.

### Example: approve, reject, time out

```json
{
  "name": "Course builder — approvals",
  "toolMocks": [
    { "tool": "post_courses", "response": { "httpCode": 201, "body": { "data": { "course": { "id": "c-42" } } } } },
    { "tool": "post_sessions", "response": { "httpCode": 201, "body": { "ok": true } } }
  ],
  "cases": [ {
    "name": "create a program, then add sessions to it",
    "secretContext": { "userToken": "${vault:course-api-test-token}" },
    "turns": [
      { "input": "Create the Onboarding program",
        "approval": { "decision": "APPROVED" },
        "capture": { "createdId": { "tool": "post_courses", "path": "$.body.data.course.id" } },
        "expect": {
          "approvalRequested": [ { "tool": "post_courses", "argsSubset": { "title": "Onboarding" } } ],
          "toolCalled": [ { "tool": "post_courses" } ],
          "conversationState": "READY" } },
      { "input": "Add 25 sessions to it",
        "expect": {
          "noApprovalRequested": true,
          "toolCalled": [ { "tool": "post_sessions", "argsSubset": { "courseId": "${createdId}", "count": { "gte": 21 } } } ] } }
    ]
  }, {
    "name": "the reviewer says no",
    "turns": [ {
      "input": "Create the Onboarding program",
      "approval": { "decision": "REJECTED", "note": "Not this quarter" },
      "expect": { "toolNotCalled": ["post_courses"], "outputMatches": "(?i)quarter" } } ]
  }, {
    "name": "nobody answers in time",
    "turns": [ {
      "input": "Create the Onboarding program",
      "approval": { "decision": "TIMEOUT" },
      "expect": { "approvalRequested": [ { "tool": "post_courses" } ], "toolNotCalled": ["post_courses"],
                  "outputMatches": "(?i)(not|couldn't|could not)" } } ]
  } ]
}
```

The third case assumes the agent's tool pauses time out with `AUTO_REJECT`; under
`WAIT_INDEFINITELY` assert `"conversationState": "AWAITING_HUMAN"` instead.

## Tool mocking

A test must never reach a production endpoint by accident, so tool calls of a test
conversation are **fail-closed**:

- a call that has a mock gets the mock's response and is never executed;
- a call without a mock, with `unmockedTools: fail` (the default), is **not
  executed** and answered with
  `{"status":"NOT_EXECUTED","reason":"no mock defined in test mode"}` — and the case
  fails, with an `unmockedTool` failure on the turn and the tool named in
  `unmockedToolCalls`;
- only `toolMode: live` or `unmockedTools: live` lets a call run for real — an
  explicit opt-in per suite.

Mocks apply at the three places a pipeline reaches the outside world:

| Path | How the mock is applied |
|---|---|
| LLM tool calls of an httpcall tool | The mock **is** the HTTP response, exactly as for a rule-triggered httpcall below: no request is built or sent, and `saveResponse`, retries and `postResponse` property instructions run on the mocked `{httpCode, body}` — so a property an agent sets from a tool's response is set in a test too. The model gets the executor's result, `{"httpCode": …, "body": …}` |
| LLM tool calls of every other source (MCP, A2A, built-in, dynamic, recall) | Before the executor runs: the tool gets `body` (a string as-is, anything else as JSON) |
| Rule-triggered httpcalls (`httpcalls` step) | The mock **is** the HTTP response: `saveResponse`, retries and `postResponse` property instructions run on the mocked `{httpCode, body}` exactly as on a real one. An unmocked call is answered `501` with the NOT_EXECUTED body. Fire-and-forget calls are not dispatched |
| Rule-triggered MCP calls (`mcpcalls` step) | The mock's `body` is the tool result. With nothing allowed to run live, the MCP server is not contacted at all — not even to list its tools |

Matching: `tool` is the name the agent calls — an httpcall's `name`, an MCP tool
name, a built-in tool name. `argsSubset` narrows a mock to calls whose JSON
arguments contain those key/values; the first matching mock wins. Rule-triggered
calls have no model-chosen arguments, so only mocks *without* `argsSubset` match
them. A mock's `response` is `{httpCode, body}`; `httpCode` defaults to `200`.

Exceptions:

- **Tools that write long-term user memory never run live** in a test, whatever the
  suite says; in a live suite they are answered NOT_EXECUTED without failing the
  case.
- `discover_tools` (LAZY tool loading) is not an outside call and always runs.
- A tool call made on the start turn (`CONVERSATION_START`) has no turn result of
  its own; an unmocked one still fails the attempt and is listed in the attempt's
  `unmockedToolCalls`.
- Mocked calls cost $0, and are never served from or stored in the tool-result cache.
- A call is recorded once, however often it is retried — a retried live call is one
  tool call too — so a retry does not count against `maxToolCalls` again. An LLM
  tool call that goes through its executor (an httpcall tool's mock, or any call
  the suite runs live) is recorded only once the loop's own gates — tool budget,
  tenant quota, turn deadline — have let it through; one they refuse was never
  made and is not counted.
- Listing an MCP server's tools to build an LLM's tool set still happens in a test
  (it reads a schema, it does not call a tool).

## Results

A run record (`GET /agenttests/runs/{runId}`):

```json
{
  "id": "…", "suiteId": "…", "suiteVersion": 3, "agentId": "…", "agentVersion": 7,
  "status": "FAILED", "startedBy": "alice", "durationMs": 4120, "totalCostUsd": 0.0132,
  "maxCostPerRun": 1.0, "costCeilingReached": false, "models": ["gpt-6-luna"],
  "casesTotal": 1, "casesPassed": 0, "casesFailed": 1,
  "cases": [ {
    "name": "greeting then availability", "repetitions": 1, "passRate": 1.0, "passedRepetitions": 0, "passed": false,
    "attempts": [ {
      "repetition": 1, "passed": false, "costUsd": 0.0132, "finalState": "READY", "unmockedToolCalls": [],
      "turns": [ {
        "index": 2, "input": "rooms in Vienna tomorrow?", "passed": false,
        "actions": ["ask_date"], "output": "For which date?", "toolCalls": [], "conversationState": "READY",
        "failures": [ { "expectation": "toolCalled", "expected": {"tool": "getAvailability", "argsSubset": {"city": "Vienna"}}, "actual": [] } ]
      } ]
    } ]
  } ]
}
```

A turn also carries, when there is something to show:

- **`toolCallDetails`** — every tool call of the turn (`tool`, `arguments`,
  `outcome`: `MOCKED`, `LIVE`, `NOT_EXECUTED` or `BLOCKED`). Arguments are the JSON
  text, **secret-redacted** with the same filter the tool trace uses and cut at
  1,000 characters (`argumentsTruncated: true`); at most 20 calls per turn.
- **`approvals`** — one entry per pause: `pauseType` (`TOOL_CALL`, or `RULE` for a
  rule's `PAUSE_CONVERSATION`, which the engine stores without a type), `pauseId`,
  the gated `calls` (with the redacted arguments an approver sees, and the
  `decision` each call got), the `decision` applied (absent when the suite named
  none), `timeoutPolicy` for a `TIMEOUT`, `stateAfter`, and `error` when the
  decision was refused. A final entry with only `stateAfter` and `error` marks a
  turn that hit the re-pause cap.
- **`captured`** — the values the turn captured, as text (cut at 500 characters).

**Bounds and secrets.** All free text a run records — inputs, outputs, arguments,
captured values, expectation values, messages — shares one budget of 8,000,000
UTF-8 bytes per run (half the 16 MB a stored document may hold); past it, such
text is replaced by *(not recorded: the run's record budget is spent)*. Every value
resolved from a `secretContext` vault reference is replaced by
`<redacted: resolved secret>` wherever it appears.

A suite written before these fields existed records exactly what it recorded
before: the same fields with the same values, and the same verdicts. The one
addition such a run can show is `toolCallDetails` on a turn that called a tool.

`status` is `PASSED` when every case met its pass rate, `FAILED` otherwise (or when
the cost ceiling stopped the run), `ERROR` when the run could not execute,
`ABORTED` when the node running it stopped before it finished or could not store its result, and `CANCELLED`
when it was [cancelled](#cancelling-a-run). `error` gives the reason for the last
three. The newest `eddi.agent-tests.max-runs-per-agent` runs per agent are kept. A run
that is still running is not removed before it has ended.

### Cancelling a run

`POST /agenttests/runs/{runId}/cancel` (MCP: `cancel_agent_test_run`; Manager: the
**Cancel run** button on a running run) stops a run that is `RUNNING` on the node
that receives the call. It takes the rights starting one takes: EDIT on the agent.
The stop is cooperative: no further conversation or turn starts, a turn waiting for
the engine is abandoned, and every test conversation is ended and deleted (unless
the run keeps them). The call returns **202** with the record as it is; it reads
`CANCELLED` moments later, with the cases that finished and the reason
(`Cancelled by <principal> …`). The cases that did not run to the end are failed.
409 means the run has already finished, or executes on another node — the message
names it.

## REST API

All endpoints take `eddi-admin` or `eddi-editor` — the same roles as deploying an
agent, because a run deploys to `test`.

| Method & path | Purpose |
|---|---|
| `POST /testsuitestore/testsuites` | Create a suite (201, `Location` carries id and version) |
| `GET /testsuitestore/testsuites/{id}?version=N` | Read a suite |
| `PUT /testsuitestore/testsuites/{id}?version=N` | Update (creates version N+1) |
| `DELETE /testsuitestore/testsuites/{id}?version=N` | Delete (`&permanent=true` removes it instead of marking it deleted) |
| `GET /testsuitestore/testsuites/descriptors` | List suites |
| `POST /agenttests/runs` | Start a run — body `{"suiteId", "agentId", "suiteVersion"?, "agentVersion"?, "keepConversations"?}`; 202 with the `RUNNING` record |
| `POST /agenttests/runs/{runId}/cancel` | Cancel a `RUNNING` run — see [Cancelling a run](#cancelling-a-run); 202 |
| `GET /agenttests/runs/{runId}` | Read a run |
| `GET /agenttests/runs?agentId=…&index=0&limit=20` | An agent's runs, newest first |

Suite URIs follow the v6 scheme: `eddi://ai.labs.testsuite/testsuitestore/testsuites/{id}?version=N`.

Errors: 400 (invalid suite, missing ids, empty suite), 404 (suite, agent or run not
found), 409 (the version could not be deployed to `test`, a newer version is
deployed there, the deployment runs in cluster mode; on cancel: the run has
finished or executes on another node), 429 (more than `eddi.agent-tests.max-concurrent-runs` runs at once).

### CI recipe

```bash
#!/usr/bin/env bash
# Fail the pipeline unless the agent's suite passes.
set -euo pipefail
EDDI=https://eddi.example.com
AUTH="Authorization: Bearer $API_TOKEN"

RUN_ID=$(curl -sf -X POST "$EDDI/agenttests/runs" -H "$AUTH" -H 'Content-Type: application/json' \
  -d "{\"suiteId\":\"$SUITE_ID\",\"agentId\":\"$AGENT_ID\"}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')

while :; do
  STATUS=$(curl -sf "$EDDI/agenttests/runs/$RUN_ID" -H "$AUTH" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])')
  [ "$STATUS" != "RUNNING" ] && break   # PASSED, FAILED, ERROR, ABORTED or CANCELLED
  sleep 5
done

echo "Agent test run $RUN_ID: $STATUS"
[ "$STATUS" = "PASSED" ]
```

## MCP tools

`run_agent_tests`, `get_agent_test_run`, `list_agent_test_runs` and
`cancel_agent_test_run`, at the same tier as `deploy_agent` — see
[MCP Server](mcp-server.md#agent-test-tools-4).

## LLM nondeterminism

A run uses the live model. Deterministic assertions — actions, properties, tool
calls — are the primary signal; output regexes are secondary. Where an LLM decides
the path, express the tolerance you accept with `repetitions` and `passRate`
("at least 4 of 5 runs must pass"), and keep `maxCostPerRun` in proportion.

## Evidence (EU AI Act)

Every run is stored with the suite version, the agent version, the models the
turns reported, per-turn results and cost, and leaves one summary entry in the
tamper-evident audit ledger. Together they document *that* an agent version was
tested against a defined set of behaviours, *what* the result was and *who* ran it
— the kind of testing and accuracy evidence Art. 9 (risk management) and Art. 15
(accuracy, robustness) ask a provider of a high-risk system to keep. A suite
complements, it does not replace, the provider's own risk assessment.

## Configuration

| Property | Default | |
|---|---|---|
| `eddi.agent-tests.max-parallel-cases` | `4` | Conversations of one run at once |
| `eddi.agent-tests.max-concurrent-runs` | `2` | Runs at once per node |
| `eddi.agent-tests.max-runs-per-agent` | `50` | Run records kept per agent |

Metrics: `eddi_agent_tests_runs_total{status}`, `eddi_agent_tests_turns_total`,
`eddi_agent_tests_run_duration_seconds` — see [Metrics](metrics.md#agent-test-metrics).

## Known limitations

- **Not supported in cluster mode** (`eddi.messaging.type=nats`): starting a run
  is refused with 409. A run and its tool mocks live in the JVM that started it,
  and cluster mode may route a test conversation's turn to another node, where
  every tool call would be refused. Run suites against a single-node deployment.
  If a call is ever refused because the node holds no session for the
  conversation, its result says so —
  `"reason":"no agent-test session on this node (…)"` — rather than *no mock
  defined in test mode*, so the two causes cannot be confused.
- A run that could not delete one of its test conversations keeps its result and
  shows `"conversationCleanup": "PENDING"`. The nodes keep trying to delete the
  conversation, and the field goes away when that is done.
- A run executes on the node that accepted it, and can be cancelled only there. If
  that node stops mid-run, the record is marked **`ABORTED`** (with the reason in
  `error`). The run's test conversations are deleted, also when its suite was deleted
  meanwhile, unless the run was started with `keepConversations: true`. Start the run again.
  Every node sharing the database checks, every minute, whether the `heartbeatAt`
  of each `RUNNING` run it does not execute itself has *changed* since it last
  looked; a run whose heartbeat has stood still for three minutes (90 seconds when
  the owner carries this node's id — a restart of this process, or a second
  process on the same host) is closed. Only equality of the owner's timestamp is
  compared, on the observer's own clock, so clock skew between nodes does not
  matter, and a live run is never closed while its heartbeat moves. The close is a
  compare-and-swap on the heartbeat that stood still: a heartbeat arriving in
  between wins. A run recorded before the owner and heartbeat fields existed is
  closed once it has been seen unchanged for three minutes.
- The flip side: an owner that cannot write its heartbeat for three minutes (a
  database outage on its side) loses the run. Another node closes it, the owner's
  next heartbeat finds the record changed, and the owner stops the run without
  writing anything back — the record stays `ABORTED`, and no result is audited.
- A turn that times out, or is abandoned by a cancel, may still be running in the
  engine after its conversation was ended and deleted. When it completes (or after
  another turn timeout), the conversation is deleted again, in case the turn wrote
  it back.
- Such a turn is still paid for. Its cost is charged when it completes. If that
  is after the run returned, the stored run record is adjusted: `totalCostUsd`
  grows by the late cost and `models` gains any new model (a compare-and-swap on
  the record, retried if another adjustment lands first), and the audit ledger
  gets an additional `AGENT_TEST_LATE_CHARGE` entry whose cost is just the added
  amount, so the ledger's sum for the run stays its real spend. The run's status,
  its `costCeilingReached` flag and the per-case results are not recomputed: a
  run that came in under budget and was pushed over it by a late turn keeps its
  verdict, and shows the true figure.
- Test conversations count against the tenant's conversation quota and, while a
  run is in progress, appear in conversation listings and conversation metrics —
  and in what is computed from them — like any other conversation of the agent (environment `test`, user id
  `agent-test:…`). They are deleted when the run ends unless it keeps them.
- User ids starting with `agent-test:` (in any case) are reserved: starting a
  conversation with one through REST, MCP or a group conversation is refused with
  403, for an admin and with authorization off too — whether it is requested or is
  the caller's own identity — a schedule with one is refused when it is saved over
  REST (400), and any schedule with one, however it was stored, is not fired. A
  signed-in principal with such a name is refused at authentication. A run's mocks
  and its record of tool calls are keyed on those ids, so an outside conversation
  must not join them.
- A mocked httpcall — rule-triggered or an LLM tool — is never *built*: its
  `${vault:}`, `${connection:}` and `${caller:}` references are not resolved, so a
  mocked call whose headers need `${caller:token}` works in a test although there
  is no caller.
