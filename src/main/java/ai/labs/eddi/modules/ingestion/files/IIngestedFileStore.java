/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The files an upload source holds, kept so every run can re-read them.
 *
 * <p>
 * Keyed by source key — {@code <ragConfigId>:<sourceId>}, the same key
 * {@code IIngestionStateStore} uses — so a file, the document state derived
 * from it, and the vectors it produced are all addressed the same way, and a
 * purge or a delete cannot leave two of the three disagreeing.
 *
 * <p>
 * A file's id is derived from its name, so uploading {@code handbook.pdf} twice
 * replaces it rather than accumulating a second copy that retrieval would then
 * return alongside the first. That is also what makes an upload source
 * re-runnable: the run sees one document per name, whatever the upload history.
 */
public interface IIngestedFileStore {

    /**
     * Stores a file, replacing any file of the same name under the same source.
     *
     * @throws IngestedFileStoreException
     *             when the store cannot accept it
     */
    StoredFile store(String sourceKey, String fileName, String mimeType, byte[] content);

    /** Every file of a source, oldest upload first. */
    List<StoredFile> list(String sourceKey);

    /** One file's metadata. */
    Optional<StoredFile> find(String sourceKey, String fileId);

    /**
     * One file's bytes.
     *
     * @return empty when no such file exists — a file deleted between a run's
     *         listing and its read is an ordinary race, not an error
     */
    Optional<byte[]> load(String sourceKey, String fileId);

    /** @return whether a file was removed */
    boolean delete(String sourceKey, String fileId);

    /**
     * Removes one stored version of a file — the one {@code listed} describes, as
     * {@link #list} or {@link #find} returned it — and never a version stored
     * since.
     *
     * <p>
     * For a caller that decided to delete a file from a listing taken earlier: a
     * file's id is derived from its name, so a same-name upload in between replaces
     * the listed file under the same id, and {@link #delete} would take the
     * replacement with it — identical bytes included, which a content-hash check
     * cannot tell apart (#1179). The condition is part of the delete itself, not a
     * read before it: on PostgreSQL one conditional {@code DELETE}; on MongoDB the
     * listed GridFS copy by its own immutable id, which a replacement never shares.
     * A copy the listed version had superseded (MongoDB keeps a spare one when two
     * same-name uploads race) goes with it, so the older copy cannot come back as
     * the current file.
     *
     * @param listed
     *            the version to remove, as read from this store under
     *            {@code sourceKey}; its {@link StoredFile#version()} must be the
     *            one the store gave it
     * @return whether the listed version was removed — false when it was gone
     *         already or has been replaced
     */
    boolean deleteVersion(String sourceKey, StoredFile listed);

    /**
     * {@link #deleteVersion} for a caller that deletes under a source's ingestion
     * claim — an owed removal — and so must not delete once it has lost that claim.
     *
     * <p>
     * A node whose claim was reaped (its heartbeat stalled) may still be midway
     * through its list of files while another node has taken the source over, and
     * that node's re-added source may own files of the same names. Checking the
     * lease before each delete leaves a window between the check and the delete, so
     * the store makes the claim part of the delete: on PostgreSQL one conditional
     * {@code DELETE} in a transaction that holds a row lock on {@code claimId}'s
     * {@code RUNNING} run row, so the claim cannot be reaped before the commit; on
     * MongoDB, which cannot condition a GridFS delete on another collection, the
     * claim is read immediately before each copy is deleted (a window of one round
     * trip, with the version check still deciding which copy goes).
     *
     * @param claimId
     *            the run id of the claim the caller holds on {@code sourceKey}
     * @return whether the listed version was removed — false when it was gone
     *         already or has been replaced
     * @throws ClaimNotHeldException
     *             when {@code claimId} is not the source's running claim; nothing
     *             was deleted (on MongoDB, nothing after the point it was noticed)
     */
    boolean deleteVersionUnderClaim(String sourceKey, StoredFile listed, String claimId);

    /**
     * Runs {@code action} while holding the source's upload admission across every
     * instance that shares this store, so that reading what the source holds,
     * measuring a new file against its limits and storing it are one step: two
     * uploads can no longer both see the same headroom. PostgreSQL holds a
     * session-level advisory lock on a dedicated connection; MongoDB a short lease
     * document that expires on its own, so an instance that dies inside the action
     * does not block the source.
     *
     * <p>
     * The default runs the action unguarded, for a store that is used by one
     * process.
     *
     * @throws IngestedFileStoreException
     *             when the admission could not be taken in time; {@code action} did
     *             not run
     */
    default <T> T withUploadAdmission(String sourceKey, Supplier<T> action) {
        return action.get();
    }

    /** Removes every file of a source. */
    long deleteAll(String sourceKey);

    /** What a source currently holds, for enforcing its limits. */
    Usage usage(String sourceKey);

    /**
     * A stored file.
     *
     * @param fileId
     *            derived from the name, stable across re-uploads, and the document
     *            id the ingestion state and the vectors are keyed by
     * @param contentHash
     *            SHA-256 of the bytes, so the Manager can show that a re-upload
     *            really changed something
     * @param version
     *            opaque and unique to this one upload: a re-upload under the same
     *            name, even of identical bytes, gets another. What
     *            {@link #deleteVersion} matches on. {@code null} only for a row
     *            stored before versions were recorded (PostgreSQL), and for files
     *            not read from a store
     */
    record StoredFile(
            String fileId,
            String sourceKey,
            String fileName,
            String mimeType,
            long sizeBytes,
            String contentHash,
            Instant uploadedAt,
            String version) {

        /** A file with no recorded version — see {@link #version()}. */
        public StoredFile(String fileId, String sourceKey, String fileName, String mimeType, long sizeBytes,
                String contentHash, Instant uploadedAt) {
            this(fileId, sourceKey, fileName, mimeType, sizeBytes, contentHash, uploadedAt, null);
        }
    }

    /** How many files a source holds and how much space they take. */
    record Usage(int fileCount, long totalBytes) {

        public static Usage empty() {
            return new Usage(0, 0L);
        }
    }

    /**
     * A delete under an ingestion claim that is no longer held — a lease handoff
     * happened. Not a store failure: the caller stops and leaves the removal owed
     * for the claim's new holder.
     */
    class ClaimNotHeldException extends RuntimeException {

        public ClaimNotHeldException(String sourceKey, String claimId) {
            super("The claim " + claimId + " on source " + sourceKey + " is no longer held");
        }
    }

    /**
     * A store failure. Never thrown for "no such file" — that is an empty result.
     */
    class IngestedFileStoreException extends RuntimeException {

        public IngestedFileStoreException(String message) {
            super(message);
        }

        public IngestedFileStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
