## 🐛 fix(documents): background jobs survive an outage and start without waiting (2026-12-24)

**Repo:** EDDI (`fix/document-jobs-live-findings`)

Live tests on MongoDB and PostgreSQL ran the document tools, the team libraries and their operator surfaces. This change repairs what they found in the background jobs.

### Document processing

- **One document takes one waiting place.** A search of a large document asked for an index job and a reading job, so one question used two of the three places of `eddi.documents.processing.max-queued-per-user`. The limit now counts documents (a summary still counts per job), a document already waiting gets no second place, and an index job that reads the document itself no longer brings a reading job with it. This replaces the decision "a large document may get two jobs, both count" of the index stage. The limit itself is unchanged.
- **`pagesDone` counts what is read**, whichever job reads it; it stayed 0 while the index job had made 100 pages searchable.
- **A job stopped by the daily page limit says so**: it goes on after midnight UTC, not "in a while".
- **An unreachable vector store is named**, without host, credentials or driver message; those are in the log.
- "failed.." and "1 model calls" are gone, and the estimate for a document nobody has read yet no longer pretends to know its size.
- **A finished job starts the next one.** Waiting jobs were started only by the sweep, once a minute, so 40 waiting documents took 20 minutes although each took seconds. A node now looks for the next waiting job when one of its own ends: same order, limits and claim. A job that went back without using an attempt (a spend ceiling, a full work directory) is passed over until the next sweep.
- **An outage no longer fails documents at once.** An index job that cannot reach the vector store or the embedding provider, and any job that cannot read or write the attachment store, goes back to the queue and uses one of its three attempts; before, it failed for good. It also covers the store going away exactly while a job checks who owns its file: nothing is stored unchecked, and the job no longer keeps its place until its heartbeat is stale, nor ends for a reason that is not the true one. Only connection failures count, listed by type: an HTTP 401 or a malformed answer still fails the job, although Elasticsearch and Jackson report both as an `IOException`.
- **An index that cannot be reached holds up only its own jobs.** The live re-test found a healthy document of another user waiting almost three minutes behind two broken ones, with the places mostly empty. A node now goes on after a failed attempt and passes over the jobs that need the same index (every job, when it was the attachment store) until the next sweep. Fresh and delayed jobs start in turn, so neither starves the other. Two attempts of one job start at least 45 seconds apart; before, two could be gone after half a minute.
- **Trouble with one file is told apart from an outage of the store.** A missing file, a missing chunk, a row without bytes, an upload that held a lock: every one of them would have held back all jobs of the node. Only a lost connection does. A file that is not in the storage and a busy store cost one job its three attempts; damaged or refused files end it at once. The reason says which, whichever way the file is read (`StoreFailure`). A large file on PostgreSQL that has lost its last chunk is now noticed at all: it was handed on cut short.
- **A document whose index or reading job an outage ended is processed after all.** Nothing asked for such a job again, so search stayed lexical for good. The next search or document tool call 15 minutes or more after the last attempt now puts it back in the queue; the wait doubles each time, up to a day, because an index job embeds the document from its first window on every attempt. The same now holds for a reading job that `max-job-minutes` ended after it had stored a new window, which the texts promised and nothing did; one that stored none is final and says so. Which job is asked about no longer depends on an earlier `window-pages`. Every other end stays final for these calls, so a search never repeats the cost of a job that would fail again.
- **Refused credentials are named.** After a 401 from the embedding provider the tool said only "The index stage failed."
- **A delayed job says so, and why** (an outage, a spend ceiling, a full work directory, an interrupted attempt), without a host or an error, instead of "its semantic index is being built". The log no longer says that a job waits in the queue when it has just failed.
- **A drained or stopping node gives its index jobs back instead of failing them for good.** It could not take the cluster lease on the document's chunks, and the job ended `FAILED` with nothing to run it again. Now the job keeps its attempts and waits for another node, and the drained node claims no index job. Every node looks at the queue once a minute by itself, so another one finds the job also when the drained one holds every sweep; the claim and the limits decide as before. Without NATS it waits as in any other outage. A lease held elsewhere for too long, or lost during a write, uses up one attempt.
- **What a summary spent during a store outage is no longer forgotten.** When the check broke during a model call, the cost was missing from the job, from `maxCostPerDocument` and from the user's daily ceiling. Before the user is charged after such a check, the job is read once more: only a claim that can be read and is still held charges the user; otherwise, as after an erasure, the spend counts for the tenant and not for the user. A summary part the store could not take now postpones the job on both databases; PostgreSQL blamed the model.
- **MongoDB and PostgreSQL agree on an outage in the index stage**, also when the driver has just given the server up. A postponement that could not be written in time takes back the end the staleness rule wrote, as a finished state already did.
- **A job whose time ends while it indexes says so**, not that it read only a part of the document. A range read of a large stored file reports missing bytes instead of ending early.
- `docs/metrics.md` lists the `index` stage.

### After review

- **A tool's automatic request runs only the end it judged** (`reopens`, compared and set in both stores), so a request that lost a race does not run a job again that has ended for another reason since. An explicit summary request still runs any ended summary job.
- **The wait after an outage starts at the later of the last heartbeat and the write of the end**; an end written after an outage no longer waits less.
- **Starts on one node take turns** (sweep and nudge too), so they no longer exceed the per-user or per-team limit together. Across nodes a brief excess stays possible and is documented.
- **An index job at work is reported before a reading job that ended**, and an ended index job that read further no longer hides it.
- **An answer with an HTTP status is never a dropped connection**, whatever its body says.
- **A RAG configuration that cannot be read holds back the index's other jobs only when the connection failed.**
- **A summary that runs out of time after storing a part keeps the reason that says it continues.**

### Design decisions

- **Whether a job may run again is read from its stored reason** (`DocumentJob.endedByOutage`, `endedByTime`), and the spacing of attempts from its stored heartbeat. One new field, `reopens`, counts how often a request ran it again: `claims` also counts claims given back while a job waited for a limit, so it cannot measure repeated failure. PostgreSQL adds the column by itself; a MongoDB document without it reads as 0.
- **An index job is not made resumable.** Only a complete index is searched, and its writes are keyed to one run. The growing wait bounds the repeated cost instead.
- **A job's state is written even when the check of its owner cannot be made; its content never is.** The next claim checks again, and an erasure still deletes the job.
- **`VectorStoreUnreachableException` is decided by the cause's type or SQL state, not by its message.** A store that answers with a refusal is not reported as unreachable.
