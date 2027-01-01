# Conversations

## Overview

**Conversations** are the primary interaction mechanism in EDDI. Each conversation represents a stateful dialog session between a user and an agent, maintaining complete history, context, and state throughout the interaction.

### Key Concepts

- **Stateful Sessions**: Each conversation maintains its own state (conversation memory) that persists across multiple interactions
- **Conversation ID**: Unique identifier that references a specific conversation session
- **Lifecycle States**: Conversations transition through states: `READY`, `IN_PROGRESS`, `ENDED`, `EXECUTION_INTERRUPTED`, `ERROR`, `AWAITING_HUMAN`
- **History Management**: Full conversation history is maintained, with support for undo/redo operations
- **Context Passing**: External context can be injected into conversations at any step

### Turn deadline

A caller that will only wait so long can say so per request: send `X-EDDI-Turn-Deadline-Ms: <milliseconds>`
on a `say`, a managed-conversation message or an OpenAI-compatible chat completion. The engine then
stops retries, cascade steps and HTTP calls that cannot finish in time and answers (or falls back)
inside the budget. The agent's own `turnDeadlineMs` caps it; with none configured the header alone
applies, up to 10 minutes. See [Turn Deadline](langchain.md#turn-deadline).

### Failed turns: the `error` object

When a turn fails (`conversationState: "ERROR"`), the response to the `say` keeps the status and the
snapshot shape it always had, and carries a top-level `error`. It is one object everywhere: the same `error`
is on every snapshot in the `ERROR` state, a plain read of the conversation as well as the response to a
`say`:

```json
{ "conversationState": "ERROR",
  "error": { "code": "RATE_LIMITED", "retryable": true, "retryAfterMs": 13000,
             "message": "Task 'eddi://ai.labs.llm' failed: ...",
             "taskId": "ai.labs.llm", "taskType": "langchain", "errorType": "rate_limit" } }
```

- `code` is a failure class (`TRANSIENT`, `RATE_LIMITED`, `QUOTA_EXHAUSTED`, `AUTH`, `BAD_REQUEST`,
  `CONTEXT_TOO_LONG`, `MODEL_NOT_FOUND`, `TIMEOUT`) when the failure was recognised as a provider or transport
  failure, otherwise `TURN_FAILED`. An unexpected server fault is a `500` with
  `{"error": {"code": "INTERNAL_ERROR", ...}}`. The `retryable` verdict is fixed per class: `TRANSIENT`, `RATE_LIMITED` and `TIMEOUT` are retryable; `QUOTA_EXHAUSTED`, `AUTH`, `BAD_REQUEST`, `CONTEXT_TOO_LONG`, `MODEL_NOT_FOUND` and `TURN_FAILED` are not.
- `retryable` says whether sending the same request again can succeed; `retryAfterMs` is the provider's own
  hint (`null` when it gave none) and is also sent as a `Retry-After` header (whole seconds).
- `message` is a short, redacted digest: never a stack trace, a credential or a raw provider body. It is the
  same sentence the streaming `task_failed` event carries.
- `taskId`, `taskType` and `errorType` say which lifecycle task failed and how it was classified for metrics
  and audit (`timeout`, `transport`, `rate_limit`, `content_filter`, `stack_overflow` or `unknown`). The
  streaming `task_failed` event names the task the same way but carries the failure class (`code`'s
  vocabulary, with `UNKNOWN` where `code` says `TURN_FAILED`) as its `errorType`. They are omitted when the
  error did not come from a task, such as a rejected idempotency key. A failed turn whose entry predates
  `code`/`retryable` reports `code: "TURN_FAILED"`, `retryable: false`. The full per-task digest stays in
  `conversationOutputs[…].taskErrors`.
- **A failure that names a vault reference is told by audience.** When a task fails because a `${vault:…}`
  reference does not exist, is not granted to the agent or may not go to that host, the sentence names the
  reference. Only an `eddi-admin`, or an `eddi-editor` with VIEW on the agent, reads it; every other caller
  reads a generic one, as for a [restricted provider an editor's variable points](security.md#llm-provider-settings-only-an-administrator-may-author) (`This agent's configuration cannot run. An administrator can see the reason in the
  server log.`), in `error.message`, `taskErrors`, the stream's `task_failed` event and the stored
  conversation alike. The full text is always in the server log. `/v1`, A2A, the channels and a data
  export always carry the generic sentence. A conversation start follows the same rule.
  The full text is stored as `audit:` step data, which a node on an earlier release (during a rolling upgrade, or
  after a rollback) leaves out of its detailed view, and out of its raw read for a caller without VIEW on the
  agent. It does not know the rule above: where its VIEW is open to everyone (workspaces off), its raw
  conversation read and full approval status still show the full text.
- The same object is on the final `done` event of a streaming `say`. The `/v1` OpenAI-compatible API keeps
  its own error format, and the older refusals (`409`, `429`, `503`, ...) keep their existing bodies.
- The endpoints produce JSON only, so there is no plain-text variant of the body.

### Idempotent turns

A caller whose timeout is shorter than a turn gives up and sends the request again. Send an
`Idempotency-Key` header (or `X-EDDI-Request-Id`; the former wins) on `say`, a managed-conversation message
or a streaming `say`, and the retry is answered instead of refused:

- **Same key while the turn runs:** the request waits for that turn (up to `X-EDDI-Turn-Deadline-Ms`, at most
  the agent timeout) and returns its result. No `409`, no second run. If the wait runs out it is answered like
  today's busy conversation (`409`, retry shortly). The waiter gets the result in the shape the first request
  asked for.
- **Same key after the turn completed**, within `eddi.turns.idempotency.ttl-seconds` (default 600): the stored
  answer, without running the pipeline again. The key is recorded on the turn's step in the database, so this
  works after a restart and on any node, for as long as that step is among the conversation's latest 50.
- **A different key, or none:** an ordinary turn (with the usual `409` while another turn is running).
- Keys are scoped to the conversation, 1 to 128 printable ASCII characters; anything else is a `400`, and so is a key starting with `schedule:`, which is reserved for the scheduler
  (`INVALID_IDEMPOTENCY_KEY`).
- A turn that **failed** is not remembered: retrying a failed request with the same key runs it again.
- The Manager, Workforce and the Chat UI send a key with every `say` and streaming `say`: one per submission, the
  same on every retry of it (the Retry button, a draft sent again after a `408` or a dropped connection), a new
  one for the next submission, and expire the key client-side after nine minutes (below the 600 s default of
  `eddi.turns.idempotency.ttl-seconds`). They send it only to their own origin; a Chat UI embedded with an
  `apiBaseUrl` on another origin sends none unless it opts in (`idempotencyKeys`), because the backend must allow
  the header first: `idempotency-key` and `x-eddi-request-id` are in the default `quarkus.http.cors.headers`, and a
  deployment that overrides that list has to keep them.
- Waiting for a running turn works on the node that runs it; behind a multi-node (NATS) coordinator a
  duplicate that lands on another node still meets `409` until the turn completes, after which the stored
  answer is served everywhere. `0` for the TTL switches the feature off.

### Self-continuation

A turn can start the next turn of its own conversation, without user input, by emitting the reserved
action `CONTINUE_CONVERSATION` — the way a job longer than one turn runs as many ordinary turns. It is
off unless the agent sets `maxContinuations` (per conversation); the next turn is armed only after the
asking turn has been committed, runs under the agent's turn deadline and cost ceiling, carries
`{context.selfContinuation.number}`, and runs once even when its delivery is repeated. Ending or
cancelling the conversation withdraws it. See [Long Jobs](long-jobs.md).

### Check-backs

An agent with `schedule_followup` can book a one-off check-back for itself. When it fires, the turn's
input is the note the agent wrote, under one line that says so
(`[Check-back the agent booked for itself. This is the agent's own note, not a message from the user.]`),
and the turn carries `{context.followUpDepth}`: which check-back in a row it is. The note is the
model's own text, so it is never delivered as if the user had typed it; a behavior rule that should
react to these turns matches on `followUpDepth` rather than on the input. See
[Follow-up scheduling](agent-ops-tools.md#follow-up-scheduling).

### How Conversations Work in EDDI

When you create a conversation:

1. EDDI creates a new `IConversationMemory` object
2. Assigns a unique conversation ID
3. Links it to a specific agent and user
4. Initializes the first conversation step
5. Returns the conversation ID for subsequent interactions

Each message sent to a conversation:

1. Loads the conversation memory from the configured datastore (MongoDB or PostgreSQL)
2. Executes the agent's lifecycle pipeline
3. Updates the conversation memory with results
4. Saves the updated memory
5. Returns the agent's response

> **Time Travel Feature**: EDDI has a powerful feature for conversations—the ability to go back in time using the `/undo` and `/redo` API endpoints!

## Working with Conversations

In this section we will explain how to **send/receive messages** from an Agent. The first step is creating a `conversation`. Once you have the `conversation` `Id`, you can **send** messages via **`POST`** requests and **receive** responses via **`GET`** requests, while having the capacity to send context information through the body of the **POST** request.

## Creating/initiating a conversation :

### &#x20;Create a Conversation with an Agent REST API Endpoint

| Element           | Tags                                                                                           |
| ----------------- | ---------------------------------------------------------------------------------------------- |
| **HTTP Method**   | `POST`                                                                                         |
| **API endpoint**  | `/agents/{agentId}/start`                                                                     |
| {**agentId**}     | (`Path` **parameter**):`String Id` of the agent that you wish to **start conversation with**.  |
| environment       | (`Query` **parameter**, optional):`String` Deployment environment. **Default**: `production`.  |
| userId            | (`Query` **parameter**, optional):`String` the user the conversation belongs to.               |
| Request Body      | (optional) a JSON map of context entries, `{"<name>": {"type": "string", "value": "…"}}`, available to the first (`CONVERSATION_START`) step. |

### Response Model

`/start` itself returns `201` with a `location` header and **no body**. The model below is the conversation memory snapshot returned by the send (`POST /agents/{conversationId}`) and receive (`GET /agents/{conversationId}`) endpoints.

```javascript
{
  "agentId": "string",
  "agentVersion": Integer,
  "userId": "string",
  "environment": "string",
  "conversationState": "string",
  "undoAvailable": Boolean,
  "redoAvailable": Boolean,
  "conversationOutputs": [
                "input"    :    "string",
                "expressions"    :    <arrayOfString>,
                "intents" :        <arrayOfString>,
                "actions"    :    <arrayOfString>,
                "httpCalls"    :    {JsonObject},
                "properties" :    <arrayOfString>,
                "output" : "string"
    ],
  "conversationProperties": {
        "<nameOfProperty>" : {
      "name" : "string",
      "valueString" : "string",
      "scope" : "string"
    }},
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "string",
          "value": {}
        }
      ],
      "timestamp": "dateTime"
    }
  ]
}
```

### Description of the Conversation response model

| Element                        | Tags                                                                                                                                                                                                                                                                               |
| ------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **agentId**                    | (`String`) The id of the agent that sent the reply.                                                                                                                                                                                                                                |
| agentVersion                   | (`integer`) The version of the agent that sent the reply.                                                                                                                                                                                                                          |
| userId                         | (`String`) The id of the user who interacted with the agent.                                                                                                                                                                                                                       |
| environment                    | (`String`) the name of the environment where the agent is deployed                                                                                                                                                                                                                 |
| conversationState              | <p>(<code>String</code>) The state of the current conversation, could be:</p><p><code>READY</code>, </p><p><code>IN_PROGRESS</code>, </p><p><code>ENDED</code>, </p><p><code>EXECUTION_INTERRUPTED</code>, </p><p><code>ERROR</code>, </p><p><code>AWAITING_HUMAN</code> (paused for human approval — resume via <code>POST /agents/{conversationId}/resume</code>)</p> |
| undoAvailable                  | (`boolean`) `true` when at least one conversation step can be undone.                                                                                                                                                                                                             |
| redoAvailable                  | (`boolean`) `true` when at least one undone step can be redone. It is a flag, not a depth — the redo cache can hold several steps.                                                                                                                                                |
| conversationOutputs            | (`Array`: <`conversationOutput`>) Array of `conversationOutput`                                                                                                                                                                                                                    |
| conversationOutput.input       | (`String`) The user's input.                                                                                                                                                                                                                                                       |
| conversationOutput.expressions | (`Array`: <`String`>) an array of the `expressions` involved in the creation of this reply (output).                                                                                                                                                                               |
| conversationOutput.intents     | (`Array`: <`String`>) an array of the `intents` involved in the creation of this reply (output).                                                                                                                                                                                   |
| conversationOutput.actions     | (`Array`: <`String`>) an array of the `actions` involved in the creation of this reply (output).                                                                                                                                                                                   |
| conversationOutput.httpCalls   | (`Array`: <`JsonObject`>) an array of the `httpCalls` objects involved in the creation of this reply (output).                                                                                                                                                                     |
| conversationOutput.properties  | (`Array`: <`JsonObject`>) the list of available properties in the current conversation.                                                                                                                                                                                            |
| conversationOutput.output      | (`String`) The final agent's output                                                                                                                                                                                                                                                |
| conversationProperties         | (`Array`: <>) Array of `conversationProperty`, <`nameOfProperty`> is a dynamic value that represents the name of the property                                                                                                                                                      |
| \<nameOfProperty>.name         | (`String`) name of the property.                                                                                                                                                                                                                                                   |
| \<nameOfProperty>.valueString  | (`String`) value of the property. A property holds one typed value field: `valueString`, `valueInt`, `valueLong`, `valueFloat`, `valueDouble`, `valueBoolean`, `valueObject` or `valueList`.                                                                                       |
| \<nameOfProperty>.scope        | <p>(<code>String</code>) scope can be </p><p><code>step</code> (=valid one interaction [user input to user output]), </p><p><code>conversation</code> (=valid for the entire conversation), </p><p><code>longTerm</code> (=valid across conversations [based on given userId]), </p><p><code>secret</code> (=vaulted, the property holds a <code>${vault:…}</code> reference)</p> |
| conversationSteps              | (`Array`: <`conversationStep`>) Array of `conversationStep`.                                                                                                                                                                                                                       |
| conversationStep.key           | (`String`) the element key in the conversationStep e.g key : input:initial, actions                                                                                                                                                                                                |
| conversationStep.value         | (`String`) the element value of the conversationStep e.g in case of `actionq` as `key` it could be an array string `[ "current_weather_in_city" ]`.                                                                                                                                |
| timestamp.timestamp            | (`dateTime`) the timestamp in (ISO 8601) format                                                                                                                                                                                                                                    |

> **Note** `conversationProperties` can also be used in output templating e.g: `{properties.city}.`

### Sample Response

```javascript
{
  "agentId": "5bf5418c46e0fb000b7636d0",
  "agentVersion": 10,
  "userId": "anonymous-zj1p1GDtM5",
  "environment": "production",
  "conversationState": "READY",
  "undoAvailable": false,
  "redoAvailable": false,
  "conversationOutputs": [
    {
      "input": "madrid",
      "expressions": "unknown(madrid)",
      "intents": [
        "unknown"
      ],
      "actions": [
        "current_weather_in_city"
      ],
      "httpCalls": {
        "currentWeather": {
          "coord": {
            "lon": -3.7,
            "lat": 40.42
          },
          "weather": [
            {
              "id": 800,
              "main": "Clear",
              "description": "clear sky",
              "icon": "01n"
            }
          ],
          "base": "stations",
          "main": {
            "temp": 10.86,
            "pressure": 1019,
            "humidity": 66,
            "temp_min": 8.33,
            "temp_max": 13.33
          },
          "visibility": 10000,
          "wind": {
            "speed": 5.7,
            "deg": 240
          },
          "clouds": {
            "all": 0
          },
          "dt": 1551735805,
          "sys": {
            "type": 1,
            "id": 6443,
            "message": 0.0049,
            "country": "ES",
            "sunrise": 1551681788,
            "sunset": 1551723011
          },
          "id": 3117735,
          "name": "Madrid",
          "cod": 200
        }
      },
      "properties": {
        "currentWeather": {
          "coord": {
            "lon": -3.7,
            "lat": 40.42
          },
          "weather": [
            {
              "id": 800,
              "main": "Clear",
              "description": "clear sky",
              "icon": "01n"
            }
          ],
          "base": "stations",
          "main": {
            "temp": 10.86,
            "pressure": 1019,
            "humidity": 66,
            "temp_min": 8.33,
            "temp_max": 13.33
          },
          "visibility": 10000,
          "wind": {
            "speed": 5.7,
            "deg": 240
          },
          "clouds": {
            "all": 0
          },
          "dt": 1551735805,
          "sys": {
            "type": 1,
            "id": 6443,
            "message": 0.0049,
            "country": "ES",
            "sunrise": 1551681788,
            "sunset": 1551723011
          },
          "id": 3117735,
          "name": "Madrid",
          "cod": 200
        },
        "city": "madrid"
      },
      "output": [
        "The current weather situation of madrid is clear sky at 10.86 °C"
      ]
    }
  ],
  "conversationProperties": {
    "city": {
      "name": "city",
      "valueString": "madrid",
      "scope": "conversation"
    }
  },
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "input:initial",
          "value": "madrid"
        },
        {
          "key": "actions",
          "value": [
            "current_weather_in_city"
          ]
        },
        {
          "key": "output:text:current_weather_in_city",
          "value": "The current weather situation of madrid is clear sky at 10.86 °C"
        }
      ],
      "timestamp": 1551736024776
    }
  ]
}
```

The `conversationId` will be provided through the **`location`** **HTTP Header** of the response, you will use that later to submit messages to the Agent to maintain a conversation.

### Example _:_

_Request URL:_

`http://localhost:7070/agents/5ad2ab182de29719b44a792a/start`

_Response Body_

`no content`

_Response Code_

`201`

## Send/receive messages

### Send a message

### Send message in a conversation with an Agent REST API Endpoint

| Element               | Tags                                                                                                                                                                                                                                                                   |
| --------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| HTTP Method           | `POST`                                                                                                                                                                                                                                                                 |
| API endpoint          | `/agents/{conversationId}`                                                                                                                                                                                                                     |
| {conversationId}      | (`Path` **parameter**): `String Id` of the **conversation** that you wish to **send** the message to.                                                                                                                                                                  |
| returnDetailed        | (`Query` **parameter**):`Boolean` - **Default** : `false`                                                                                                                                                                                                              |
| returnCurrentStepOnly | (`Query` **parameter**):`Boolean` - **Default** : `true`                                                                                                                                                                                                               |
| Request Body          | <p>JSON Object , example : <code>{ "input": "the message", "context": {} }</code></p><p>The <code>context</code> here is where you pass context variables that can be evaluated by EDDI, we will be explaining this in more details in Passing Context Information</p> |

### Example :

_Request URL_

`http://localhost:7070/agents/5add1fe8a081a228a0588d1c?returnDetailed=false&returnCurrentStepOnly=true`

_Request Body_

```javascript
{
  "input": "Hi!",
  "context": {}
}
```

Response Code

`200`

Response Body

```javascript
{
  "agentId": "5aaf90e29f7dd421ac3c7dd4",
  "agentVersion": 1,
  "environment": "production",
  "conversationState": "READY",
  "undoAvailable": false,
  "redoAvailable": false,
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "input:initial",
          "value": "Hi!"
        }
      ],
      "timestamp": 1524441253098
    }
  ]
}
```

### When a message is refused or a turn runs too long

A request the server cannot act on is answered with `400` and a JSON body — `{"error": "bad_request", "message": "…"}` — that names what was wrong: a body that is not valid JSON (with line and column), a `context` value of the wrong shape (with its JSON path), a document nested past the parser's limit, or a query parameter of the wrong type (`?conversationState=BOGUS` lists the legal states; `?version=abc` says a number is expected). A value rejected inside a library rather than by EDDI itself — a malformed conversation id, for instance — is answered with `The request contains an invalid value (reference …)`; the library's own message, which can name internal classes or paths, is logged under that reference instead of being returned. Under `/v1` (the OpenAI-compatible API) the same errors use the OpenAI envelope, `{"error": {"message": "…", "type": "invalid_request_error", "code": "…"}}`.

The caller of a turn (`POST /agents/{conversationId}`) is answered `408 Request Timeout` once `systemRuntime.agentTimeoutInSeconds` (default `60`) has passed since its request **arrived**, so time the request spent waiting for a thread on a busy node counts. A request that has already used the whole budget before it reaches the engine is answered `408` at once and queues nothing. A turn still waiting in its conversation's queue when the time is up is not run either: its caller already has the `408`, so the message was **not** processed and can be sent again (`eddi.conversation.skip-turns-of-timed-out-callers`, on by default). Only a turn that started in time can still finish after its caller's `408`.

A turn that is still running when `systemRuntime.agentTimeoutInSeconds` (default `60`) expires is abandoned: the conversation is set to `EXECUTION_INTERRUPTED` and the turn is flagged cancelled. It stops before its next lifecycle task even when a model client or tool swallowed the interrupt, so it starts no further lifecycle tasks and writes no long-term properties. A model request already in flight is not cancelled with it: it runs to the model client's own timeout, and the client may retry it once that expires, so a timed-out turn can still cost a model call after the client was answered. Until it has actually stopped it stays reachable for `POST /agents/{conversationId}/cancel` and for GDPR erasure, which stops a user's in-flight turns. The next message on the conversation runs normally and returns it to `READY`. A rerun is refused while the conversation is `EXECUTION_INTERRUPTED` (after this timeout or a cancel), because it would repeat the turn before the interrupted one: send the message again.

### Receive a message

### Receive message in a conversation with an Agent REST API Endpoint

| Element          | Tags                                                                                                         |
| ---------------- | ------------------------------------------------------------------------------------------------------------ |
| HTTP Method      | `GET`                                                                                                        |
| API endpoint     | `/agents/{conversationId}`                                                           |
| {conversationId} | (`Path` **parameter**): `String Id` of the **conversation** that you wish to **receive** a the message from. |
| returnDetailed   | (`Query` **parameter**):`Boolean` - **Default** : `false`                                                    |
| returnCurrentStepOnly | (`Query` **parameter**):`Boolean` - **Default** : `true`. When `true`, only the latest conversation step is returned. Set it to `false` to get the full history. |
| returningFields  | (`Query` **parameter**, repeatable):`String` - restricts the snapshot to the named fields.                   |

### Example

_Request URL:_

`http://localhost:7070/agents/5add1fe8a081a228a0588d1c?returnDetailed=false&returnCurrentStepOnly=false`

_Response Body_

```javascript
{
  "agentId": "5aaf90e29f7dd421ac3c7dd4",
  "agentVersion": 1,
  "environment": "production",
  "conversationState": "READY",
  "undoAvailable": false,
  "redoAvailable": false,
  "conversationSteps": [
    {
      "conversationStep": [
        {
          "key": "actions",
          "value": [
            "global_menu"
          ]
        },
        {
          "key": "output:text:global_menu",
          "value": "What do you want to do?"
        },
        {
          "key": "quickReplies:global_menu",
          "value": [
            {
              "value": "Show me your skillz",
              "expressions": "confirmation(show_skills)",
              "default": false
            },
            {
              "value": "Tell me a joke",
              "expressions": "trigger(tell_a_joke)",
              "default": false
            }
          ]
        }
      ],
      "timestamp": 1524441064450
    },
    {
      "conversationStep": [
        {
          "key": "input:initial",
          "value": "Hi!"
        }
      ],
      "timestamp": 1524441253098
    }
  ]
}
```

Response Code

`200`


## Time Travel: Undo and Redo

One of EDDI's most powerful features is the ability to **go back in time** within a conversation. The undo/redo functionality allows you to step backward and forward through conversation history, perfect for:

- **User Correction**: User made a mistake and wants to retry
- **Testing**: Developers testing different conversation paths
- **Debugging**: Analyzing agent behavior at specific steps
- **User Experience**: Allowing users to explore different options

### How It Works

EDDI maintains a **redo cache** of undone conversation steps. When you undo a step, it's moved to this cache. You can then either:

- Redo the step (restores it from the cache), or
- Continue the conversation — which **discards** the cache: a new message starts a
  new step, and redo is no longer available

```
Step 1 → Step 2 → Step 3 (current)
         undo ↓
Step 1 → Step 2 (current) | [Step 3 in redo cache]
         redo ↓
Step 1 → Step 2 → Step 3 (current)
```

### Undo API

#### Check if Undo is Available

| Element      | Value                                                   |
| ------------ | ------------------------------------------------------- |
| HTTP Method  | `GET`                                                   |
| API Endpoint | `/agents/{conversationId}/undo` |
| Response     | `true` if undo is available, `false` otherwise          |

**Example:**

```bash
curl -X GET "http://localhost:7070/agents/CONV_ID/undo"
```

**Response:**

```json
true
```

#### Perform Undo

| Element      | Value                                                   |
| ------------ | ------------------------------------------------------- |
| HTTP Method  | `POST`                                                  |
| API Endpoint | `/agents/{conversationId}/undo` |
| Response     | HTTP 200 (no content)                                   |

**Example:**

```bash
curl -X POST "http://localhost:7070/agents/CONV_ID/undo"
```

**Response:** HTTP 200 (No Content); `409` when there is nothing to undo.

**Effect**: The last conversation step is removed from the conversation history and stored in the redo cache.

### Redo API

#### Check if Redo is Available

| Element      | Value                                                   |
| ------------ | ------------------------------------------------------- |
| HTTP Method  | `GET`                                                   |
| API Endpoint | `/agents/{conversationId}/redo` |
| Response     | `true` if redo is available, `false` otherwise          |

**Example:**

```bash
curl -X GET "http://localhost:7070/agents/CONV_ID/redo"
```

**Response:**

```json
true
```

#### Perform Redo

| Element      | Value                                                   |
| ------------ | ------------------------------------------------------- |
| HTTP Method  | `POST`                                                  |
| API Endpoint | `/agents/{conversationId}/redo` |
| Response     | HTTP 200 (no content)                                   |

**Example:**

```bash
curl -X POST "http://localhost:7070/agents/CONV_ID/redo"
```

**Response:** HTTP 200 (No Content); `409` when there is nothing to redo.

**Effect**: The last undone step is restored from the redo cache and added back to the conversation history.

### Complete Example Flow

```bash
# 1. Start conversation
curl -X POST "http://localhost:7070/agents/AGENT_ID/start" -d '{}'
# Returns: 201 with a Location header (no body), e.g.
#   eddi://ai.labs.conversation/conversationstore/conversations/CONV_ID
# The conversation id is the last path segment.

# 2. Send message
curl -X POST "http://localhost:7070/agents/CONV_ID" \
  -H "Content-Type: application/json" \
  -d '{"input": "Hello"}'
# Agent responds: "Hi! How can I help?"

# 3. Send another message
curl -X POST "http://localhost:7070/agents/CONV_ID" \
  -H "Content-Type: application/json" \
  -d '{"input": "Book a flight"}'
# Agent responds: "Where would you like to go?"

# 4. Oops, user meant hotel not flight! Undo last step
curl -X POST "http://localhost:7070/agents/CONV_ID/undo"
# Now back to: "Hi! How can I help?"

# 5. Try again with correct input
curl -X POST "http://localhost:7070/agents/CONV_ID" \
  -H "Content-Type: application/json" \
  -d '{"input": "Book a hotel"}'
# Agent responds: "Which city?"

# 6. Wait, maybe flight was right. Check if redo is available
curl -X GET "http://localhost:7070/agents/CONV_ID/redo"
# Returns: false — sending "Book a hotel" discarded the undone "Book a flight" step
```

### Redo Cache Behavior

**Important**: The redo cache **is cleared** when you send a new message after an
undo. Redo only restores steps undone since the last message; once the
conversation continues, the undone steps are gone for good. Several consecutive
undos can be redone one by one, as long as no message is sent in between.

```
Normal flow:
Step 1 → Step 2 → Step 3

After undo:
Step 1 → Step 2 | [Step 3 cached]
         ↓ can redo

After new message:
Step 1 → Step 2 → Step 4 | [cache empty]
         ↓ redo answers 409
```

The redo cache is part of the stored conversation, so it survives between
requests and across instances until the next message clears it.

### Checking Whether Undo / Redo Is Available

There are two ways to ask, and they answer different questions.

**`GET` the action's own path** — a bare JSON boolean, nothing else:

```bash
curl -X GET "http://localhost:7070/agents/CONV_ID/undo"   # → true | false
curl -X GET "http://localhost:7070/agents/CONV_ID/redo"   # → true | false
```

`GET` asks; `POST` to the same path performs the action. That symmetry is easy
to trip over — a `POST /agents/CONV_ID/undo` you meant as a check will actually
undo the step.

**Read the conversation snapshot**, which carries both flags alongside the rest
of the state:

```json
{
  "conversationId": "CONV_ID",
  "conversationState": "READY",
  "undoAvailable": true,
  "redoAvailable": false
}
```

These are **booleans, not depths**. The redo cache is a stack and can hold more
than one step, but neither the REST contract nor the snapshot exposes how many —
`redoAvailable: true` means "at least one", and that is all you can rely on.

### Use Cases

**1. User Correction**

```
User: "Book me a table at 7pm"
Agent: "For how many people?"
User: "Wait, I meant 8pm"
→ Undo and retry
```

**2. Exploring Options**

```
User: "Show me flights to Paris"
Agent: [Shows flights]
User: "Actually, let me see hotels instead"
→ Undo and try different path
```

**3. Testing Agent Behavior**

```
Developer tests:
1. Input A → Response X
2. Undo, redo → Back to Response X
3. Undo, Input B → Response Y (X can no longer be redone)
```

### Limitations

- Undo/redo only affects conversation **history** and **memory**
- External API calls made during undone steps are **not reversed**
  - Example: If a payment API was called, undoing won't refund the payment
- The redo cache is cleared by the next message; there is no separate size limit

### Best Practices

1. **Always check availability** before calling undo/redo to avoid errors
2. **Inform users** that continuing after an undo discards the undone step for good (UX consideration)
3. **Be careful with side effects** - undo doesn't reverse external API calls
4. **Use for user convenience** - great for conversational UX
5. **Log undo/redo** - helps with analytics and debugging

## Related API Endpoints

- `POST /agents/{agentId}/start` - Start conversation
- `POST /agents/{conversationId}` - Send message
- `POST /agents/{conversationId}/stream` - Send message, receive the turn as Server-Sent Events
- `GET /agents/{conversationId}` - Read the conversation
- `GET /agents/{conversationId}/status` - Read the conversation state
- `POST /agents/{conversationId}/undo` - Undo last step
- `POST /agents/{conversationId}/redo` - Redo last step
- `GET /agents/{conversationId}/undo` - Check undo availability
- `GET /agents/{conversationId}/redo` - Check redo availability
- `POST /agents/{conversationId}/endConversation` - End the conversation

Every conversation endpoint — including rerun, cancel, the approval endpoints,
the admin state reset, the conversation store and the streaming event contract —
is described with captured requests and responses in the
[REST API Reference](rest-api-reference.md).

## Sample Agent

> **Run it yourself.** The GitBook-hosted Postman collections that used to be linked here
> were lost in the migration. You do not need them: every request is shown inline above,
> and Postman can import EDDI's own spec directly — **Import → Link →**
> `<your-eddi-host>/openapi` (`http://localhost:7070/openapi` for a local install).
> It is generated from the running build, so unlike a committed collection it cannot go
> out of date. The same spec is browsable at `<your-eddi-host>/q/swagger-ui`.
