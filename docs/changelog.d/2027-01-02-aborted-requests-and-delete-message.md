## 🐛 fix(rest, groups): no NullPointerException for a request dropped before its answer, and a failed sheet cleanup says what to do (2027-01-02)

**Repo:** EDDI (`fix/aborted-requests-and-delete-message`)

### What changed and why

All were found while testing the 6.8.0 image.

- **A client that disconnects before there is an answer no longer logs a NullPointerException.** Since `DocumentDescriptorFilter` runs
  for disconnected clients too (so that a stored configuration always gets its descriptor), it also
  ran for requests that never got a response, and asking for the status threw a
  `NullPointerException`. Quarkus logged it with a stack trace. 6.7.1 did not do this. The filter now
  stops when there is no response. No descriptor is lost: a write that returns a `Response` has one as
  soon as the method returns, connected or not.
  The filter takes Quarkus's own request type: for a plain `ContainerRequestContext` Quarkus passes a
  wrapper that hides whether there is a response, which mocked tests do not show. Checked on a running
  build with 360 aborted reads and 200 aborted saves. Still logged as an ERROR, and not changed here:
  a client that leaves while its answer is being written (`JacksonIOException: Connection …`).
- **A permanent group delete whose evidence sheets could not be removed now says so.** The 500 had an
  empty body, because the message was only on the exception. It now carries
  `{"error": "…Repeat the same permanent delete, with the same version number, to remove them."}`,
  and the log line names the same remedy. The database's own message stays out of the answer.
- **The evidence sheet page says who can reach a sheet.** The REST calls also need the admin or editor
  role, the group check depends on `eddi.workspaces.enabled`, and the tools act for the group rather
  than for the person in the discussion. Behaviour is unchanged.

**Files:** [`evidence-sheets.md`](../evidence-sheets.md), [`DocumentDescriptorFilter.java`](../../src/main/java/ai/labs/eddi/engine/runtime/rest/interceptors/DocumentDescriptorFilter.java),
[`RestAgentGroupStore.java`](../../src/main/java/ai/labs/eddi/configs/groups/rest/RestAgentGroupStore.java)
