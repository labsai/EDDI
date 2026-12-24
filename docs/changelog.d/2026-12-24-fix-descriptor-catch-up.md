## 🐛 fix(descriptors): a configuration whose descriptor missed a version can be saved again (2026-12-24)

**Repo:** EDDI (`fix/descriptor-catch-up`)

Once the descriptor of a configuration (its listing entry) had missed one version, every later `PUT` or `PATCH` was stored
and then answered with `404 Resource not found`, and the new versions could not be deployed.

- **Why a version was missed.** The descriptor is moved by
  [`DocumentDescriptorFilter`](../../src/main/java/ai/labs/eddi/engine/runtime/rest/interceptors/DocumentDescriptorFilter.java)
  after the configuration is stored. Quarkus skips a response filter once the client has closed the connection, so a client
  that gave up on a slow save left the descriptor behind. A database error during the descriptor write did the same, and
  so did two saves whose answers reached the filter in the other order.
- **The filter now runs after a disconnect too.** It is declared with `@ServerResponseFilter(cancellable = false)`, which a
  `@Provider` filter cannot express.
- **A lagging descriptor catches up on the next save.** The filter looked for the descriptor exactly one version behind. It
  now uses `IDocumentDescriptorStore.advanceDescriptor`, which starts from the descriptor's own version and writes one
  descriptor version per resource version, because deployment and conversation start look it up by the resource's version.
  The versions it missed get no change-log row from that catch-up: who wrote them is not known there.
- **One change-log row per saved version.** A save whose version a later save's catch-up had filled in lost its row, and a
  version overtaken after its store had recorded it got a second one. Every writer now claims the version it wrote, and the
  change log keeps the first claim: the row id of an `UPDATE`, `IMPORT` or `SYNC` is derived from the resource and its
  version (`IConfigChangeStore.appendIfAbsent`, one insert against the primary key, no schema change). A save without a
  descriptor, or one whose descriptor writers kept moving, now gets its row too, when the save goes through `advanceDescriptor`. A version still has no row when the process
  stops, or the descriptor write or the change log fails, between storing the version and recording it
  ([limits](../config-change-history.md#limits)). A merge import no longer takes a descriptor back that a newer save has
  moved on.
- **A delete stays a delete.** A save that had read the descriptor before a `DELETE` flagged it could move it afterwards
  with `deleted=false`, and the deleted resource was listed again. The descriptor store keeps a stored deleted flag on
  every descriptor write, and carries a delete on to a version that was moved in while the delete ran.
- **A stored save is no longer answered 404 or 400** because its descriptor is missing or other writers kept moving it; that
  is logged. No descriptor is created on a save, as that would make the editor the owner. A stale `version` in the request
  is still refused with `409`, and a database error is still a `500`.
- **`DELETE`** flags the descriptor at its own current version. With a lagging descriptor a completed delete was answered 404.
- **Direct callers.** Agent key changes and applied autonomy recommendations (`RestAgentStore.advanceDescriptor`), the API
  agent sync, a merge import and the channel integration's name on its descriptor made the same one-version assumption and
  now catch up as well. Groups and channel sender lists already used `advanceDescriptor` and get it from there.
  `RestVersionInfo` already flagged a delete at the descriptor's own version. Conversation descriptors stay at version 0 and
  are not moved by this filter.
- **Upgrade note:** nothing to do. Rows written by older releases keep their random ids. A descriptor that lags today catches up when its configuration is next saved.
- **Tests:** `DescriptorCatchUpParityTest` runs the real stores, change log included, on MongoDB and PostgreSQL.
