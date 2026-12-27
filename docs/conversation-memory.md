# Conversation Memory and State Management

[![Version](https://img.shields.io/github/v/release/labsai/EDDI?label=version&color=blue)](https://github.com/labsai/EDDI/releases)

## Overview

**Conversation Memory** (`IConversationMemory`) is the heart of EDDI's stateful architecture. It's a Java object that represents the complete state of a conversation, including history, user data, context, and intermediate processing results. This object is passed through the entire Lifecycle Pipeline, with each task reading from and writing to it.

## What is Conversation Memory?

Think of Conversation Memory as a **living document** that captures everything about a conversation:

- **Who**: User ID and agent ID
- **What**: All messages exchanged (both user inputs and agent outputs)
- **When**: Timestamp of each interaction
- **Context**: Data passed from external systems (user profile, session info, etc.)
- **State**: Current processing stage (READY, IN_PROGRESS, ENDED, etc.)
- **Properties**: Extracted and stored data (user preferences, entities, variables)
- **History**: Complete record of all previous conversation steps

## Key Concepts

### 1. Conversation Steps

A conversation is divided into **steps**, where each step represents one complete interaction cycle:

```
Step 1: User says "Hello" → Agent responds "Hi, how can I help?"
Step 2: User says "What's the weather?" → Agent responds "The weather is sunny, 75°F"
Step 3: ...
```

Each step contains:

- **Input**: What the user said
- **Actions**: Actions triggered by behavior rules
- **Data**: Results from lifecycle tasks (parsed expressions, API responses, LLM outputs)
- **Output**: Agent's response

### 2. Current Step vs Previous Steps

```java
IWritableConversationStep getCurrentStep();  // The step being processed right now
IConversationStepStack getPreviousSteps();    // All completed steps (history)
```

- **Current Step**: Writable, being built during lifecycle execution
- **Previous Steps**: Read-only, provides conversation history

### 3. Memory Scopes

EDDI supports different scopes for storing data:

| Scope          | Lifetime             | Use Case                                                     |
| -------------- | -------------------- | ------------------------------------------------------------ |
| `step`         | Single interaction   | Temporary data needed only for this response. Cleared at the end of the turn, however it ends — except a HITL pause, whose turn is not over |
| `conversation` | Entire conversation  | User preferences, extracted entities (persists across steps) |
| `longTerm`     | Across conversations | User profile data that should persist between sessions. Written to the user memory store when a turn completes |
| `secret`       | Entire conversation  | API keys, tokens and other credentials. The plaintext goes into the [Secrets Vault](secrets-vault.md) the moment the instruction runs, and the property holds only a `${vault:...}` reference. Needs `EDDI_VAULT_MASTER_KEY`; without it the turn fails rather than storing plaintext. See [Properties](properties.md) |

These are the values of the `Property.Scope` enum (`step`, `conversation`, `longTerm`, `secret`).

### 4. Undo/Redo Support

Conversation Memory supports undo/redo operations:

```java
void undoLastStep();       // Go back to previous step
boolean isUndoAvailable(); // Check if undo is possible
void redoLastStep();       // Re-apply undone step
boolean isRedoAvailable(); // Check if redo is possible
```

This enables scenarios like:

- User makes a mistake and wants to go back
- Testing different conversation paths
- Debugging agent behavior

Undo and redo carry the **conversation properties** with the step. Each completed turn records which
properties it changed (step data `properties:changes`, uncommitted and non-public, so the LLM never
sees it); undo restores their values from before the turn — including removing a property the turn
created — and redo re-applies them. For `longTerm` properties the change is carried into the user
memory store as well, but only where the store still holds exactly the value the undone turn wrote: a
value another conversation or agent has written since is left alone. A new turn clears the redo stack,
because the undone steps now belong to an abandoned branch. A turn completed through a HITL resume
records no property changes; undoing it leaves its properties as they are.

## Conversation Memory Structure

### Core Properties

```java
public interface IConversationMemory {
    // Identity
    String getConversationId();
    String getAgentId();
    Integer getAgentVersion();
    String getUserId();

    // State
    ConversationState getConversationState();
    void setConversationState(ConversationState state);

    // Steps
    IWritableConversationStep getCurrentStep();
    IConversationStepStack getPreviousSteps();
    IConversationStepStack getAllSteps();
    int size();  // Total number of steps

    // Properties
    IConversationProperties getConversationProperties();

    // Output
    List<ConversationOutput> getConversationOutputs();

    // History management
    void undoLastStep();
    void redoLastStep();
    Stack<IConversationStep> getRedoCache();
}
```

### Conversation States

```java
public enum ConversationState {
    READY,           // Agent is ready to process next input
    IN_PROGRESS,     // Currently processing a message
    EXECUTION_INTERRUPTED,  // Processing was interrupted
    ERROR,           // An error occurred
    ENDED,           // Conversation has ended
    AWAITING_HUMAN   // Paused awaiting human approval (HITL) — see hitl.md
}
```

## How Lifecycle Tasks Use Memory

Each lifecycle task follows this pattern:

```java
@Override
public void execute(IConversationMemory memory, Object component) {
    // 1. Read from memory
    String userInput = memory.getCurrentStep().getLatestData("input").getResult();

    // 2. Perform task logic
    String processed = process(userInput);

    // 3. Write results back to memory
    IData<String> data = dataFactory.createData("output", processed);
    memory.getCurrentStep().storeData(data);
}
```

### Example: Behavior Rules Task

```java
// Reads conversation memory to check conditions
IData<List<String>> expressionsData =
    memory.getCurrentStep().getLatestData("expressions");

// If conditions match, stores actions in memory
memory.getCurrentStep().storeData(
    dataFactory.createData("actions", List.of("welcome_action"))
);
```

### Example: Reading history

The snippets on this page are illustrative sketches, not copy-paste code. Real keys are the constants in `MemoryKeys` (`input`, `input:initial`, `expressions:parsed`, `actions`, `output:*`, `context:*`, `taskErrors`, `properties:changes`).

```java
// Previous steps are an IConversationStepStack: get(i), size(), getAllLatestData(prefix) ...
List<IData<String>> pastInputs = memory.getPreviousSteps().getAllLatestData("input");
```

The LLM task does not read this raw history. It builds its message list through `ConversationHistoryBuilder` (see [What the LLM sees](#what-the-llm-sees)).

### Example: HTTP Calls Task

```java
// Reads a context entry the client sent with this turn. Each entry is stored
// as step data under "context:<name>", holding the Context ({type, value})
IData<Context> userIdContext = memory.getCurrentStep().getLatestData("context:userId");
if (userIdContext == null || userIdContext.getResult() == null || userIdContext.getResult().getValue() == null) {
    return; // no userId sent with this turn: skip the lookup rather than call /users/null
}
String userId = String.valueOf(userIdContext.getResult().getValue());

// Makes API call
JsonObject response = httpClient.get("/users/" + userId);

// Stores response for use in output templates
memory.getCurrentStep().storeData(
    dataFactory.createData("userProfile", response)
);
```

## Accessing Memory in Configurations

### In Output Templates (Qute)

```html
<!-- Access current input -->
You said: {memory.current.input}

<!-- Access previous step data -->
Previously, you mentioned: {memory.last.userPreference}

<!-- Access context data -->
Welcome, {context.userName}!

<!-- Access HTTP call response -->
The weather is: {memory.current.httpCalls.weatherResponse.temperature}

<!-- Access LLM response -->
AI says: {memory.current.output}
```

### In HTTP Call Body Templates

```json
{
  "userId": "{context.userId}",
  "message": "{memory.current.input}",
  "conversationId": "{conversationInfo.conversationId}"
}
```

### In Behavior Rule Conditions

```json
{
  "type": "contextmatcher",
  "configs": {
    "contextKey": "userName",
    "contextType": "string"
  }
}
```

## Memory Persistence

### Storage Mechanism

1. **During a turn**: the memory is a Java object on the heap, read and written by the pipeline's tasks
2. **After the turn**: it is converted to a `ConversationMemorySnapshot` and saved to the datastore — MongoDB or PostgreSQL, whichever the deployment uses. A turn that only added a step is appended; undo, redo, rerun and HITL pause/resume rewrite the document. Writes are guarded by an optimistic revision (`_rev`), so two writers cannot silently overwrite each other
3. **Then the caller is answered**: the reply (REST response, the stream's `done` event, the `/v1` completion) is sent only once the write has succeeded — see [When a turn is not stored](#when-a-turn-is-not-stored)
4. **On the next turn**: the snapshot is loaded from the datastore again and converted back into a live memory object

### When a turn is not stored

A turn's write can fail after the turn has run: the document would exceed `eddi.conversations.max-document-bytes` (default 14 MiB, compared with an *estimate* of the stored size taken before the write on both backends — the estimate counts raw UTF-8 and is calibrated against the BSON of the test fixtures (never below it there, at most about a third above), not guaranteed for every document: JSON escaping can make a stored document larger than its estimate on PostgreSQL. The limit applies to the estimate, and refusals can start well below it in real size; MongoDB's own limit is 16 MB, on PostgreSQL the limit is a policy, not a database limit), the database refuses the content (a PostgreSQL data error), another request or node changed or ended the conversation meanwhile (revision conflict, cluster fence, lost lease — and an end or a delete that lands while the turn is still running, which stops the turn before its write), or the database does not confirm the write. Then:

- **the turn is not in the conversation** (or, for an unconfirmed write, may not be), and the long-term properties it set are not written to the user memory store — that write runs only after a successful store;
- **the caller is told**, never with a `200` or a `done` event. The REST say and rerun answer with `{"error": {"code": "TURN_NOT_STORED", "errorType": "<reason>", …}}` and the reason's status: `507` `conversation_too_large`, `422` `data_rejected`, `409` `conflict` / `fenced` (with `Retry-After`), `410` `conversation_ended`, `503` `store_failure` (the database did not confirm the write — it *may not* have been stored) and `503` `outcome_unknown` (the turn did not finish in time or failed after its answer was produced). For the last two the turn *may* have been stored: read the conversation before sending the message again. (A turn that failed after its answer never reached its write and is not stored; it shares `outcome_unknown` with a turn the watchdog gave up on, whose write may still have been running, because for such a turn the two are reported by racing paths.) A turn that would have paused for approval and is not stored stores no pause either: its caller is never told `AWAITING_HUMAN` for it, and the conversation keeps the state it had (or `ERROR`). A request that arrived with the same `Idempotency-Key` while the turn ran gets the same error (a stream: the same `error` event); it does not run the input again. A retry with the same `Idempotency-Key` is caught only when the earlier turn is already in the conversation; on a single node the abandoned write is fenced off once its caller has been told, when the store confirms the fence (if raising it fails, a late write may still land, so an absent turn on the first read does not rule out a later commit), in a cluster it is fenced when the conversation's next turn starts. A stream ends with an `error` event `{"code": "turn_not_stored", "reason": …}` instead of `done` (its tokens were already sent). Every other surface (`/v1`, A2A, MCP, Slack, schedules, group members, sub-agent tools) receives the turn as failed: state `ERROR`, the same error, and no outputs — nothing it could present as the answer;
- **the conversation is marked `ERROR`** after a failed write, except after a conflict, a fence or an end, where the writer that won owns the document and its state stands. The next turn runs normally;
- dead letters of such turns (cluster mode) are kept as traces and are not replayable — the caller was told to send it again;
- it is counted as `eddi_turn_not_stored_total{reason}` and logged with the conversation, the agent and the reason.

**A conversation over the size limit** is refused before a turn runs: the REST say and rerun answer `507` with `error.code` `CONVERSATION_TOO_LARGE` (a stream: an `error` event with `code` `conversation_too_large`), and nothing is spent on the turn. Undo, redo, end and the resume of a pending approval keep working on such a conversation. Start a new conversation. On PostgreSQL this limit is new: conversations there had no size limit before.

**The HITL resume path is the exception:** a resumed turn still answers its caller before its own write. If that **conversation** write fails, the conversation is marked `ERROR`. Its long-term memory writes do wait for the conversation write, and if a **long-term memory** write fails, the resumed turn stays stored and the write is made up later, as below.

So what is guaranteed is: every say turn its caller was told succeeded is stored, and a stored conversation is never rewritten or pruned by windowing or summaries. A turn refused with a confirmed reason (`conversation_too_large`, `data_rejected`, `conflict`, `conversation_ended`, `fenced` — `fenced` is only answered while no write of the turn has started, and none starts after it) is not in it, and neither is a turn cancelled before its snapshot write. A cancel that races the write may land after the turn was committed and only changes the stored state: check the conversation before retrying. A turn that failed with `store_failure` or `outcome_unknown`, including one the watchdog abandoned, may or may not be: read the conversation before sending it again.

**Long-term memories after the store.** The keys a turn's long-term properties owe the user memory store stay recorded in the stored conversation (`pendingLongTermWrites`, with the time the conversation changed each) until the write has succeeded; then they are cleared with a second, conditional write of the document, made after the caller has its answer. If the user-memory write fails, or the node stops in between, the stored turn is still reported as stored, the failure is counted (`eddi_turn_long_term_writes_total{outcome="failed"}`), and the next turn makes the owed keys up — except a key whose stored value is newer than the change (another conversation of the same user wrote it since) or already equal: that newer value stands (`outcome="skipped_newer"`). The make-up write is conditional on the entry it read (`IUserMemoryStore#upsertIfUnchanged`: one atomic write on PostgreSQL; on MongoDB too, except that filling a slot that was empty relies on its unique identity indexes), so a value another conversation writes between that read and the write also stands, and an entry removed in between stays removed; both are counted the same way. Filling an empty slot also asks for an [erasure](gdpr-compliance.md) of the user, before and after the write: a memory from before the erasure is given up (`outcome="skipped_erased"`), and while that cannot be read the key stays owed. A member's conversation of a group discussion that gets no further turn, because other people joined or it was replaced, makes its owed keys up without one ([user-memory.md](user-memory.md#in-a-discussion-other-people-take-part-in)). A key changed in the current turn is written as before: the last writer wins. This also holds for the conversation's start turn. The answer of a turn therefore waits for the conversation write and, when long-term properties changed, for the user-memory write.
### What Is Cached

**Conversation memory is not cached.** Every turn loads it from the datastore and saves it back:

```
Request → Load snapshot from datastore → Execute lifecycle → Save snapshot to datastore
```

What *is* cached is the conversation **state** (`READY`, `IN_PROGRESS`, …): `ConversationService` keeps it in a Caffeine cache named `conversationState` with a 30-second TTL, so clients polling `GET /agents/{conversationId}/status` during a running turn do not hit the database on every poll. The cache is local to each instance; in a NATS cluster a node that changes a conversation's state tells the others to drop their copy, and the TTL bounds how stale an entry can be in any case.

### Stored Document Structure

In MongoDB the snapshot is a document in the `conversationmemories` collection; in PostgreSQL the same JSON is the `data` column (JSONB) of the `conversation_memories` table. Abridged, with the HITL bookkeeping fields omitted:

```javascript
{
  "_id": "<conversationId>",
  "_rev": 4,                     // optimistic-concurrency revision
  "_histRev": 1,                 // revision of the last write that rewrote history
  "schemaVersion": 1,
  "agentId": "agent-123",
  "agentVersion": 1,
  "userId": "user-456",
  "environment": "production",
  "conversationState": "READY",
  "conversationSteps": [
    {
      "workflows": [             // one entry per workflow of the agent
        {
          "lifecycleTasks": [    // the step's data, in the order it was stored
            { "key": "input:initial", "result": "Hello", "timestamp": "...",
              "originWorkflowId": "<workflowId>", "public": true, "committed": true },
            { "key": "expressions:parsed", "result": "greeting(hello)", "public": false, "committed": true },
            { "key": "actions", "result": ["welcome_action"], "public": true, "committed": true },
            { "key": "output:text:welcome_action", "result": { "type": "text", "text": "Hi! How can I help you?" } }
          ]
        }
      ]
    }
  ],
  "conversationOutputs": [       // one per step: what the client and the LLM history see
    { "input": "Hello", "actions": ["welcome_action"],
      "output": [ { "type": "text", "text": "Hi! How can I help you?" } ] }
  ],
  "conversationProperties": {    // Property objects, not raw values
    "userName": { "name": "userName", "valueString": "John", "scope": "conversation" }
  },
  "pendingLongTermWrites": [],
  "redoCache": []                // steps removed by undo, available for redo
}
```

Two things the shape makes visible: a step's data lives under `workflows[].lifecycleTasks[]`, keyed by memory key (prefixed keys such as `input:initial` and `output:text:<action>`), not as a flat list; and the rendered outputs are stored separately in `conversationOutputs`, which is what the conversation log and the LLM's history are built from.

## Best Practices

### 1. Use Appropriate Scopes

```java
// ❌ Don't store temporary data in conversation scope
propertyInstruction.setScope("conversation");  // This persists!

// ✅ Use step scope for temporary data
propertyInstruction.setScope("step");  // Cleaned after this step
```

### 2. Bound Large API Responses

A saved API response stays in the conversation step it was received in — that step is persisted, and memory is loaded on every turn. Extract the values later turns need into properties, and cap the size of what is kept:

```json
{
  "name": "getWeather",
  "saveResponse": true,
  "responseObjectName": "weatherResponse",
  "maxResponseSizeInBytes": 100000,
  "postResponse": {
    "propertyInstructions": [
      {
        "name": "temperature",
        "fromObjectPath": "weatherResponse.current.temperature",
        "scope": "conversation"
      }
    ]
  }
}
```

The `postResponse` instruction **adds** `temperature` as a property; it does not remove the saved response, which remains under `memory.current.httpCalls.weatherResponse` for that step. What bounds it is `maxResponseSizeInBytes` (default 2 MB, `eddi.httpcalls.default-max-response-size-bytes`): a longer body is truncated before it is stored. `saveResponse: false` keeps the body out of memory entirely, but then no `postResponse` instruction can read it either. Inside the call's own `postResponse` the path starts at its `responseObjectName`; the value is stored with its type (a number stays a number). Later turns read the property (`{properties.temperature}`), not the old step's response.

### 3. Leverage History for Context

When calling LLMs, you can control how much history is sent:

```json
{
  "parameters": {
    "includeFirstAgentMessage": "true",
    "logSizeLimit": "10"
  }
}
```

### 4. Use Context for External Data

Pass data from your application via context instead of hardcoding:

```javascript
// API Request — the conversationId comes from POST /agents/{agentId}/start
POST /agents/conversation123
{
  "input": "What's my order status?",
  "context": {
    "userId": { "type": "string", "value": "user-789" },
    "sessionId": { "type": "string", "value": "session-xyz" }
  }
}
```

Then access in agent logic:

```
{context.userId}
```

## Memory Flow Example

Let's trace how memory flows through a complete conversation step:

### 1. User Request

```http
POST /agents/conv-123
{
  "input": "What's the weather in Paris?",
  "context": {
    "userId": { "type": "string", "value": "john-doe" }
  }
}
```

### 2. Memory Load and Step Preparation

The conversation already exists (`POST /agents/{agentId}/start` created it and ran its first, `CONVERSATION_START` step). For this turn:

```java
// ConversationService: load the stored snapshot, convert it to live memory
IConversationMemory memory = loadConversationMemory("conv-123");

// Conversation.say(): state READY → IN_PROGRESS, start a new step, then store
// the turn's input and context as step data
//   "input:initial"  → "What's the weather in Paris?"
//   "context:userId" → Context{type=string, value="john-doe"}
```

Context entries are **step data** (`context:<name>`), not conversation properties: they belong to the turn they arrive with. Templates read them as `{context.userId}`.

### 3. Parser Task Execution

```java
// Reads input
String input = memory.getCurrentStep().getLatestData("input").getResult();

// Parses input
List<String> expressions = parse(input);
// Result: ["question(what)", "entity(weather)", "location(paris)"]

// Stores in memory
memory.getCurrentStep().storeData(
    dataFactory.createData("expressions", expressions)
);
```

### 4. Behavior Rules Execution

```java
// Reads expressions
List<String> expressions = memory.getCurrentStep()
    .getLatestData("expressions").getResult();

// Evaluates: if expressions contains "entity(weather)" → trigger "fetch_weather"
if (matchesRule(expressions, "entity(weather)")) {
    memory.getCurrentStep().storeData(
        dataFactory.createData("actions", List.of("fetch_weather"))
    );
}
```

### 5. HTTP Call Execution

```java
// Reads action
List<String> actions = memory.getCurrentStep()
    .getLatestData("actions").getResult();

if (actions.contains("fetch_weather")) {
    // Extract location from expressions
    String location = extractLocation(expressions);  // "paris"

    // Make API call
    JsonObject weather = weatherApi.get(location);

    // Store response
    memory.getCurrentStep().storeData(
        dataFactory.createData("weatherData", weather)
    );
}
```

### 6. Output Generation

```java
// Reads weather data
JsonObject weather = memory.getCurrentStep()
    .getLatestData("weatherData").getResult();

// Applies template
String output = applyTemplate(
    "The weather in {weatherData.location} is {weatherData.description}",
    memory
);
// Result: "The weather in Paris is sunny with 22°C"

// Stores output
memory.getCurrentStep().storeData(
    dataFactory.createData("output", List.of(output))
);
```

### 7. Memory Persistence

```java
// Conversation: step-scoped properties dropped, state IN_PROGRESS → READY,
// the longTerm write handed to the committer

// ConversationStepRunner: size guard, then the snapshot saved to the datastore
// (MongoDB or PostgreSQL)
conversationMemoryStore.storeConversationMemorySnapshot(snapshot);

// ...then the changed longTerm properties upserted to the user memory store,
// the state cached for 30 seconds, and only now the caller answered
cacheConversationState("conv-123", ConversationState.READY);
```

### 8. Response to User

```json
{
  "conversationState": "READY",
  "conversationOutputs": [
    {
      "input": "What's the weather in Paris?",
      "actions": ["fetch_weather"],
      "output": [
        { "type": "text", "text": "The weather in Paris is sunny with 22°C", "delay": 0 }
      ]
    }
  ]
}
```

## Advanced Topics

### Accessing Nested Data

```java
// In Java
IData<JsonObject> httpData = memory.getCurrentStep()
    .getLatestData("httpCalls.userProfile");
String userName = httpData.getResult().getString("name");

// In Qute
{memory.current.httpCalls.userProfile.name}
```

### Iterating Over History

```java
IConversationStepStack previousSteps = memory.getPreviousSteps();
for (int i = 0; i < previousSteps.size(); i++) {
    IConversationStep step = previousSteps.get(i);
    IData<String> inputData = step.getLatestData("input");
    if (inputData != null) {
        String pastInput = inputData.getResult();
        // Process historical input
    }
}
```

### Conditional Memory Access

```
{#if memory.current.weatherData}
  Temperature: {memory.current.weatherData.temperature}
{#else}
  N/A
{/if}
```

---

## Template Variable Reference

When tasks process templates (system prompts, HTTP call bodies, property instructions, output templates), `MemoryItemConverter.convert(memory)` produces a map with these top-level keys:

| Key | Type | Source | Example Access |
|---|---|---|---|
| `context` | `Map<String, Object>` | Input context variables set per turn | `{context.language}` |
| `properties` | `Map<String, Object>` (**raw values**) | **All conversation properties** — includes both session-scoped and `longTerm` properties loaded from persistent storage | `{properties.preferred_language}` |
| `memory` | `Map` with `current`, `last`, `past` | Conversation step data from the pipeline | `{memory.current.output}`, `{memory.last.input}` |
| `snippets` | `Map<String, Object>` | Prompt Snippets — auto-injected from `PromptSnippetService` | `{snippets.cautious_mode}` |
| `vars` | `Map<String, Object>` | Global Variables — deployment-wide config from `GlobalVariableResolver` | `{vars.default-model}` |
| `userInfo` | `Map` with `userId` | Authenticated user identity | `{userInfo.userId}` |
| `conversationInfo` | `Map` with `conversationId`, `agentId`, etc. | Conversation metadata | `{conversationInfo.agentId}` |
| `conversationLog` | `String` | Formatted conversation history | `{conversationLog}` |

> **Key insight**: `longTerm` properties are loaded into `conversationProperties` at conversation init and are immediately available via `{properties.key}` in any template. You do NOT need a separate template namespace for persistent data — properties IS the namespace.

> ⚠️ **`properties` holds raw values, not `Property` objects.** `MemoryItemConverter.convert()` inserts `ConversationProperties.toMap()`, and `toMap()` returns the unwrapped Java value (`String`, `Integer`, `Boolean`, `List`, `Map`) that was stored — the `Property` wrapper is gone by the time a template sees it. Write `{properties.preferred_language}`; `{properties.preferred_language.valueString}` resolves against a `String` and fails at render time. See [Agent Config Authoring](agent-config-authoring.md#template-syntax) for the authoritative template data model.

### When to Use Which

| Need | Use | Why |
|---|---|---|
| Data from your application | `{context.X}` | Per-request, set by caller |
| Persistent user preferences | `{properties.X}` | Survives across conversations (scope=longTerm) |
| Current turn's input/output | `{memory.current.X}` | Step-level data from the pipeline |
| Previous turn's data | `{memory.last.X}` | One step back |
| Who the user is | `{userInfo.userId}` | Authenticated identity |
| Which agent/conversation | `{conversationInfo.agentId}` | Conversation metadata |
| Full conversation history | `{conversationLog}` | Formatted string of all turns |

---

## Conversation Lifecycle: Init and Teardown

Understanding what happens at conversation boundaries is critical for features that manage persistent state.

### Initialization (`Conversation.init()`)

`init()` runs **once**, when the conversation is created by `POST /agents/{agentId}/start` (`Agent.startConversation`). It does not load anything from the conversation store — the memory is new:

```
Agent.startConversation(userId, context)
  ├─→ new ConversationMemory(agentId, agentVersion, userId)
  └─→ Conversation.init(context)
        ├─→ state = READY
        ├─→ current step gets the CONVERSATION_START action
        ├─→ loadUserProperties()
        │     └─→ IUserMemoryStore.getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries)
        │     └─→ self + group + global entries; the most specific scope wins per key
        │     └─→ put into conversationProperties with scope=longTerm
        │     └─→ available as {properties.key} in all templates
        └─→ runs the pipeline for this first step (context included)
```

Recalled `longTerm` properties then travel inside the conversation document; later turns do not reload them from the user memory store.

### Each Turn (`Conversation.say()`)

```
ConversationService
  ├─→ load snapshot from the datastore → live memory
  └─→ Agent.continueConversation(memory) → Conversation.say(message, context)
        ├─→ EXECUTION_INTERRUPTED is auto-recovered to READY;
        │   IN_PROGRESS or AWAITING_HUMAN refuse the turn
        ├─→ state = IN_PROGRESS, start a new step
        ├─→ store input:initial and context:<name> step data
        └─→ run every workflow's lifecycle
```

### Pipeline Execution

The `LifecycleManager` of each workflow runs its configured tasks in sequence, for example:

```
LifecycleManager.executeLifecycle(memory)
  ├─→ Input Parser
  ├─→ Behavior Rules → emit actions
  ├─→ PropertySetterTask → set properties based on actions
  ├─→ ApiCallsTask → execute API calls based on actions
  ├─→ LlmTask → call LLM based on actions
  └─→ OutputGenerationTask → format response
```

### Teardown

After the pipeline, still inside `Conversation`:

```
on every exit of the turn
  ├─→ secret context values scrubbed
  ├─→ step-scoped properties dropped (unless the turn paused for HITL)
  └─→ changed longTerm keys recorded as owed (pendingLongTermWrites)

if the turn completed (not paused, cancelled or abandoned):
  postConversationLifecycleTasks()
    ├─→ record the turn's property changes (for undo/redo)
    └─→ hand storePropertiesPermanently() to the committer (it runs after the store)

state: IN_PROGRESS → READY (ENDED on CONVERSATION_END, ERROR on failure)
```

`ConversationStepRunner` then saves the snapshot to the datastore. Only when that succeeds does it run `storePropertiesPermanently()` — only longTerm properties that changed (or are owed) are upserted to `IUserMemoryStore`, with visibility applied at this boundary — update the cached state and answer the caller. A turn whose store fails writes no user memories. When the store succeeds but the user-memory write fails, the turn stays stored and the owed keys recorded in it are written by the next turn. `secret` properties are not handled here: they were vaulted when their property instruction ran.

> **Key insight**: Persistent state is a **session concern** handled in `Conversation.java` init/teardown — NOT a pipeline task. If a feature needs to load/save cross-conversation state, it extends the Conversation init/teardown logic. The pipeline processes data for a single turn; session boundaries manage what persists between turns.

## What the LLM sees

Conversation memory has two audiences. Pipeline tasks (behavior rules, property setter, and so on) see the **full memory**: every step and every data key. The LLM sees only a **windowed view** that `ConversationHistoryBuilder` assembles from the last N conversation outputs, converted to chat messages. "The conversation is too long" is therefore two different problems: the LLM context window (what the model sees) and the stored document size. Windowing and summaries change only the first; they never remove anything from the stored conversation, which keeps every turn that was stored (see [When a turn is not stored](#when-a-turn-is-not-stored) for the turns that are not). See [Conversation Window Management](langchain.md#conversation-window-management) and [Rolling Conversation Summary](langchain.md#rolling-conversation-summary), and [Memory Policy](memory-policy.md) for what is hidden from the model after a failed task. The windowed view carries only each turn's user input and reply text: the tool calls of an earlier turn reach the model again only when the LLM task sets [`toolContext`](langchain.md#tool-activity-from-earlier-turns-toolcontext), which adds a digest of its stored traces to the system message.

## Conversation store and lifecycle

The stored snapshot is served by `/conversationstore/conversations` (read a simple or raw log, list, `DELETE` one conversation or a set, `POST end-inactive` and `POST end` to end conversations, `GET active/{agentId}`). Deleting a conversation goes through `ConversationPurgeService`, which removes the conversation together with what hangs off it: vault slots, attachments, checkpoints, the HITL journal, the stored memory and the conversation descriptor. Checkpoints (`IConversationCheckpointStore`) are saved snapshots of the conversation properties and the step index (`MemoryCheckpoint`), not of the steps or outputs. A rollback restores the properties only, so a checkpoint is not a backup of the whole conversation. For erasure on behalf of a data subject see [GDPR compliance](gdpr-compliance.md).

## Related Documentation

- [Architecture Overview](architecture.md) - Understanding the big picture
- [Properties](properties.md) - Property system, scopes, and persistence
- [Behavior Rules](behavior-rules.md) - Using memory in conditions
- [Output Templating](output-templating.md) - Accessing memory in outputs
- [HTTP Calls](httpcalls.md) - Storing API responses in memory
- [LLM Integration](langchain.md) - Using conversation history with LLMs
- [Passing Context Information](passing-context-information.md) - Injecting external data
