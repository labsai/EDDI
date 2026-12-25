## Document jobs: limits that hold across instances, and a second look at lost jobs (2026-12-25)

**Repo:** EDDI. **Branch:** `fix/document-jobs-followups`, on top of `fix/document-jobs-live-findings`.

Follow-up to the background job fixes of 2026-12-24.

- **The per-user and per-team limits hold across instances.** Two instances that counted the running jobs at the same moment both found room. A claim now takes one of the user's and one of the team's numbered places (`ClaimPlaces`), and a partial unique index in MongoDB and PostgreSQL gives each place to one running job. The one that finds no place leaves the job queued, without using an attempt. The lock that let the looks of one instance take turns is no longer needed for that and is gone from the sweep and from a request's own start. Exceptions are listed in [scheduling](../scheduling.md#document-job-sweeper): a job whose document moves to a team while it runs, and a MongoDB that cannot build the indexes: then claims take no place and the running jobs are only counted, as before, and jobs are still accepted. A later try builds the indexes.
- **A job that stopped reporting too often is not lost for good.** When an instance was replaced during an outage, nobody wrote that the outage had ended the job, and the staleness rule ended it instead, which was final. A tool call may now run it again after the same wait, while it was run again fewer than two times. A job that itself brings its instance down is so claimed at most nine times by default, and never after that.
- **A tool's automatic request compares the whole end it judged** (state, claim number, number of re-runs and reason), not only the number of re-runs. Before, a job whose runner had corrected its end in the meantime, for example to a damaged file, was run again all the same.
- **A streamed download from a conversation announces its length.** The body was sent in chunks, so when a stored file lost its end the server could close the response as if it were complete. `Content-Length` now tells the client that bytes are missing, and the stream never gives more or fewer bytes than announced.
- **A `HEAD` request closes the stored file**, for a conversation download and for a library document. The body of such a request is never written, and only writing it closed the stream.

### Design decisions

- **Places and a unique index instead of a lock or a counter.** A counter has to be given back by an instance that may be gone; a place belongs to the `RUNNING` record itself and is free as soon as that state ends.
- **The bound on lost jobs uses `reopens`**, which also counts re-runs after an outage. A job that was run again twice after outages and then stops reporting is final. That is on the safe side, and needs no new field.
