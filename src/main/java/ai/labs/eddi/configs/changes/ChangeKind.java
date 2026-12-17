/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

/**
 * What a write to a configuration descriptor did, as recorded in the change
 * log.
 * <p>
 * Every mutation of {@code IDocumentDescriptorStore} names one, so a new writer
 * cannot compile without deciding what it records.
 */
public enum ChangeKind {
    /** A new resource, at its first version. */
    CREATE,
    /** A new version of an existing resource. */
    UPDATE,
    /** Marked deleted; the versions are still stored. */
    DELETE,
    /** Removed for good, descriptor and all. */
    DELETE_PERMANENT,
    /** The display name or description changed; no new resource version. */
    RENAME,
    /** Owner, space, visibility or grants changed; no new resource version. */
    SHARING,
    /** Written by a ZIP import. */
    IMPORT,
    /** Written by a sync from another instance. */
    SYNC,
    /** An import's own undo of a write it had made. */
    ROLLBACK,
    /**
     * Housekeeping that changes nothing a person would call a change, such as an
     * index backfill or a name mirrored from the resource. Records nothing. Every
     * use says why in a comment at the call site.
     */
    NONE
}
