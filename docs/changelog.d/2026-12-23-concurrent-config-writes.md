## fix(sharing): a descriptor write no longer undoes a revoke or an erasure (2026-12-23)

**Repo:** EDDI (`fix/concurrent-config-writes`), issue 1736

Sharing changes, the descriptor `PATCH` and the version advance on every save read a descriptor,
changed the copy and stored it unconditionally. A write that started before a revoke or a GDPR
erasure and finished after it put the grant, or the erased name, back.

- **Every descriptor write is conditional on the row it read**, on MongoDB and PostgreSQL, and is
  worked out again on the new row when that one changed. That includes the archive copy a version
  advance leaves behind, a change of a historic version, and the archive row and tombstone a storage
  delete writes ([`ModifiableHistorizedResourceStore`](../../src/main/java/ai/labs/eddi/datastore/ModifiableHistorizedResourceStore.java)).
- **Owner, space, visibility and shares come from the stored row** on every write that is not about
  sharing ([`DocumentDescriptorStore`](../../src/main/java/ai/labs/eddi/configs/descriptors/mongo/DocumentDescriptorStore.java)).
- **A sharing change checks the caller's permission again** on the row it ends up changing, so an
  owner replaced meanwhile gets the refusal rather than the write.
- A descriptor `PATCH` that loses against a new version answers `409` and changes nothing.

Not covered: name and description are still last-write-wins between two editors.
[GDPR compliance](../gdpr-compliance.md) names what an erasure can still miss, a configuration newly
created for or shared with the erased user.
