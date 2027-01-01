/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import java.time.Instant;

/**
 * One team library as the deployment knows it (WP-5b.3): the documents are
 * filed under the owner key, which cannot be turned back into a team, so the
 * team is recorded beside its settings when the library first gets a document.
 *
 * @param ownerKey
 *            the team space's tenant id
 * @param spaceId
 *            the canonical space id, {@code team:<encoded path>}; {@code null}
 *            in a record that never learned it
 * @param orphanedSince
 *            since when the space is known not to exist any more; {@code null}
 *            while it exists or nobody can tell
 * @since 6.8.0
 */
public record TeamLibraryRecord(String ownerKey, String spaceId, Instant orphanedSince) {
}
