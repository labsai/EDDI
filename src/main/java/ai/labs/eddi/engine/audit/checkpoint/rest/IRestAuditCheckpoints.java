/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.rest;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublisher.SinkStatus;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * The audit ledger's checkpoints: Merkle roots over the ledger's entries,
 * signed with a post-quantum (ML-DSA-87) key. See {@code docs/audit-ledger.md}.
 * <p>
 * Admin only, like the ledger itself ({@code IRestAuditStore}).
 *
 * @since 6.8.0
 */
@Path("/auditstore/checkpoints")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Security / Audit Trail", description = "Immutable audit ledger queries")
@RolesAllowed("eddi-admin")
public interface IRestAuditCheckpoints {

    /**
     * One checkpoint as served: the stored checkpoint plus the two values a
     * verifier derives from it.
     *
     * @param checkpoint
     *            the stored checkpoint
     * @param statement
     *            the exact text the signature covers
     * @param hash
     *            SHA-256 of the statement as hex: what the next checkpoint names as
     *            {@code previous}
     */
    record CheckpointView(AuditCheckpoint checkpoint, String statement, String hash) {
    }

    /**
     * One version of the checkpoint key, public half only.
     *
     * @param version
     *            the key version
     * @param algorithm
     *            {@code ML-DSA-87}
     * @param keyId
     *            SHA-256 of the SubjectPublicKeyInfo as hex; what a checkpoint
     *            signs as {@code key-id}
     * @param publicKey
     *            Base64 X.509 SubjectPublicKeyInfo (DER)
     * @param publicKeyPem
     *            the same key as a PEM block
     * @param current
     *            whether new checkpoints are signed with this version
     */
    record PublicKeyView(int version, String algorithm, String keyId, String publicKey, String publicKeyPem, boolean current) {
    }

    /**
     * Whether checkpoints are written, and how.
     *
     * @param enabled
     *            {@code eddi.audit.checkpoints.enabled}
     * @param intervalSeconds
     *            period of the scheduled run
     * @param checkpoints
     *            checkpoints stored
     * @param latest
     *            the newest checkpoint, or null
     * @param keys
     *            the checkpoint key versions the vault holds
     * @param publications
     *            per publication sink: whether it is on, the newest checkpoint it
     *            was sent and the last problem this node saw. A delivery queue, not
     *            evidence: what the receiver holds is the evidence
     */
    record StatusView(boolean enabled, long intervalSeconds, long checkpoints, AuditCheckpoint latest, List<PublicKeyView> keys,
            List<SinkStatus> publications) {
    }

    @GET
    @Operation(summary = "List audit checkpoints, newest first.")
    List<AuditCheckpoint> listCheckpoints(@QueryParam("skip")
    @DefaultValue("0") int skip,
                                          @QueryParam("limit")
                                          @DefaultValue("50") int limit);

    @GET
    @Path("/status")
    @Operation(summary = "Whether audit checkpoints are enabled, the newest checkpoint, the public checkpoint keys and the publication sinks.")
    StatusView getCheckpointStatus();

    /**
     * The public halves of the checkpoint keys, for pinning outside the deployment.
     * With checkpoints enabled, the current key version is created if it does not
     * exist yet, so the key can be pinned before the first checkpoint.
     */
    @GET
    @Path("/keys")
    @Operation(summary = "The public checkpoint keys (ML-DSA-87), to pin out of band.")
    List<PublicKeyView> getCheckpointKeys();

    /**
     * Re-check checkpoints against the ledger: signature, chain, Merkle root, every
     * covered entry, and the entries of each window no checkpoint covers.
     *
     * @param from
     *            number of the first checkpoint to verify (default 0)
     * @param limit
     *            how many checkpoints to verify (default 10, at most 100)
     */
    @GET
    @Path("/verify")
    @Operation(summary = "Verify one page of audit checkpoints; allValid covers only that page, so repeat with from=nextFrom until nextFrom is null.",
               description = "Verifies one page of checkpoints, `limit` at a time. `allValid` covers only the "
                       + "checkpoints returned in this response: while `nextFrom` is not null the chain has NOT been verified to its end, so call again with "
                       + "`from=nextFrom` until it is null before reporting the whole chain valid.")
    AuditCheckpointVerification verifyCheckpoints(@QueryParam("from")
    @DefaultValue("0") long from,
                                                  @QueryParam("limit")
                                                  @DefaultValue("10") int limit);

    @GET
    @Path("/{number: \\d+}")
    @Operation(summary = "One audit checkpoint with its signed statement.")
    CheckpointView getCheckpoint(@PathParam("number") long number);

    /**
     * The leaves of a checkpoint in tree order: which ledger entry each stands for,
     * and its leaf hash.
     *
     * @param skip
     *            index of the first leaf (default 0)
     * @param limit
     *            maximum leaves to return (default 1000, at most 10 000)
     */
    @GET
    @Path("/{number: \\d+}/leaves")
    @Operation(summary = "The leaves of an audit checkpoint, in tree order.")
    List<AuditCheckpointLeaf> getCheckpointLeaves(@PathParam("number") long number, @QueryParam("skip")
    @DefaultValue("0") long skip,
                                                  @QueryParam("limit")
                                                  @DefaultValue("1000") int limit);

    /**
     * Write a checkpoint now instead of waiting for the schedule. Refused with 409
     * while {@code eddi.audit.checkpoints.enabled} is false.
     *
     * @param lookback
     *            ISO-8601 duration to look back for entries that arrived too late
     *            for the scheduled runs (optional; default: the configured
     *            look-back)
     */
    @POST
    @Operation(summary = "Write an audit checkpoint now.")
    RunResult writeCheckpointNow(@QueryParam("lookback") String lookback);
}
