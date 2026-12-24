/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.modules.rag.RagIngestionService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * How a document job that builds a root's semantic index is named: its stages
 * and its {@code configHash}, which carries the document index it writes to and
 * the owner it was requested for.
 *
 * <h2>Why the owner is in the hash</h2>
 * <p>
 * A job's idempotency key already holds its owner key, but a root's jobs are
 * moved to the new owner when the root changes owner
 * ({@code IDocumentJobStore.rekeyOwner}). A READY index job moved that way
 * would read as "this root is indexed for its new owner" although its chunks
 * were written under the old owner's {@code sourceKey} and have been deleted.
 * With a digest of the requesting owner in the hash, a moved job no longer
 * matches the hash computed for the current owner, so search falls back to
 * lexical until a job requested for the new owner is READY — whatever order the
 * owner-change observers run in.
 *
 * @since 6.8.0
 */
public final class DocumentIndexJobs {

    /**
     * The stages of an index job: the document is read first (its windows are
     * skipped when a reading job stored them already), then indexed from the stored
     * text.
     */
    public static final List<Stage> STAGES = List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX);

    /** The part of an index job's {@code configHash} that names the index. */
    static final String INDEX_MARKER = ";index-v1:rag=";

    /** The part that names the owner's digest. */
    static final String OWNER_MARKER = ";owner=";

    private DocumentIndexJobs() {
    }

    /**
     * The {@code configHash} of an index job.
     *
     * @param structureHash
     *            the reading job's hash ({@code DocumentProcessing.configHash()}),
     *            which decides the windows the text is stored in
     * @param index
     *            the document index
     * @param ownerKey
     *            the root's owner key when the job is requested
     */
    public static String configHash(String structureHash, Reference index, String ownerKey) {
        return structureHash + INDEX_MARKER + index.id() + (index.version() == null ? "" : "@" + index.version()) + OWNER_MARKER
                + ownerDigest(ownerKey);
    }

    /** The document index an index job's hash names, if it names one. */
    public static Optional<Reference> indexOf(String configHash) {
        if (configHash == null) {
            return Optional.empty();
        }
        int start = configHash.indexOf(INDEX_MARKER);
        int end = configHash.indexOf(OWNER_MARKER);
        if (start < 0 || end < start) {
            return Optional.empty();
        }
        String named = configHash.substring(start + INDEX_MARKER.length(), end);
        int at = named.indexOf('@');
        try {
            String id = at < 0 ? named : named.substring(0, at);
            Integer version = at < 0 ? null : Integer.valueOf(named.substring(at + 1));
            return id.isBlank() ? Optional.empty() : Optional.of(new Reference(id, version));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether an index job's hash was computed for this owner: false for a job that
     * was moved to the root's new owner ({@code IDocumentJobStore.rekeyOwner}).
     */
    public static boolean requestedFor(String configHash, String ownerKey) {
        return configHash != null && configHash.endsWith(OWNER_MARKER + ownerDigest(ownerKey));
    }

    /**
     * Whether an index job's hash was made from the reading job's hash
     * {@code structureHash}: both cut the document into the same windows, so what
     * one stores the other reads.
     */
    public static boolean readsWindowsOf(String configHash, String structureHash) {
        return configHash != null && configHash.startsWith(structureHash + INDEX_MARKER);
    }

    /** Whether {@code job} builds a semantic index. */
    public static boolean isIndexJob(DocumentJob job) {
        return job != null && job.stages().contains(Stage.INDEX);
    }

    /** A chunk's {@code sourceKey} for a root owned by {@code ownerKey}. */
    public static String sourceKey(String ownerKey) {
        return RagIngestionService.DOCLIB_SOURCE_KEY_PREFIX + ownerKey;
    }

    /**
     * The ingestion id one claim of an index job writes its chunks under: a re-run
     * after a crash or a postponement writes under a new id, and the finished run
     * removes every other.
     */
    public static String ingestionId(DocumentJob job) {
        return "doc-index:" + job.id() + ":" + job.claims();
    }

    /** The first 16 hex digits of the SHA-256 of the owner key. */
    static String ownerDigest(String ownerKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(String.valueOf(ownerKey).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
