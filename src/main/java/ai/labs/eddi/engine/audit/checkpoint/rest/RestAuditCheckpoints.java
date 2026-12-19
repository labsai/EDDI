/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.rest;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointFormat;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.PublicCheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKeyException;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublisher;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSettings;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.org.PlatformPlane;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * REST implementation of the audit checkpoints.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@PlatformPlane("audit checkpoints sign the one ledger that spans every org (plan §8.9)")
public class RestAuditCheckpoints implements IRestAuditCheckpoints {

    static final int DEFAULT_LIST_LIMIT = 50;
    static final int MAX_LIST_LIMIT = 500;
    static final int DEFAULT_LEAF_LIMIT = 1_000;
    static final int MAX_LEAF_LIMIT = 10_000;
    static final int DEFAULT_VERIFY_LIMIT = 10;
    static final int MAX_VERIFY_LIMIT = 100;

    /**
     * Longest look-back a manual run accepts; it bounds how much of the ledger one
     * request re-reads.
     */
    static final Duration MAX_LOOKBACK = Duration.ofDays(366);

    private final IAuditCheckpointStore store;
    private final AuditCheckpointService service;
    private final AuditCheckpointKeys keys;
    private final AuditCheckpointSettings settings;
    private final AuditCheckpointPublisher publisher;

    @Inject
    public RestAuditCheckpoints(IAuditCheckpointStore store, AuditCheckpointService service, AuditCheckpointKeys keys,
            AuditCheckpointSettings settings, AuditCheckpointPublisher publisher) {
        this.store = store;
        this.service = service;
        this.keys = keys;
        this.settings = settings;
        this.publisher = publisher;
    }

    /** Without publication: the status lists no sinks. */
    RestAuditCheckpoints(IAuditCheckpointStore store, AuditCheckpointService service, AuditCheckpointKeys keys, AuditCheckpointSettings settings) {
        this(store, service, keys, settings, null);
    }

    @Override
    public List<AuditCheckpoint> listCheckpoints(int skip, int limit) {
        return store.list(Math.max(0, skip), clamp(limit, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT));
    }

    @Override
    public StatusView getCheckpointStatus() {
        List<PublicKeyView> publicKeys;
        try {
            publicKeys = publicKeys(false);
        } catch (CheckpointKeyException e) {
            // The status must stay readable without a vault: that is one of the things
            // it is read to find out.
            publicKeys = List.of();
        }
        return new StatusView(settings.enabled(), settings.interval().toSeconds(), store.count(), store.latest().orElse(null), publicKeys,
                publisher == null ? List.of() : publisher.status());
    }

    @Override
    public List<PublicKeyView> getCheckpointKeys() {
        try {
            return publicKeys(settings.enabled());
        } catch (CheckpointKeyException e) {
            throw new WebApplicationException(Response.status(Response.Status.SERVICE_UNAVAILABLE).type(MediaType.APPLICATION_JSON)
                    .entity(ErrorResponses.body("checkpoint_key_unavailable", e.getMessage())).build());
        }
    }

    /**
     * Every key version the vault holds that a checkpoint was signed with or that
     * lies at or below the current one.
     * <p>
     * The versions that signed come from the checkpoint store, not from a scan for
     * consecutive numbers: after a rollback to a lower key-version, or a history
     * with gaps, the higher versions' checkpoints still need their public keys for
     * offline verification.
     *
     * @param createCurrent
     *            whether to create the current version when it does not exist
     */
    private List<PublicKeyView> publicKeys(boolean createCurrent) {
        List<PublicKeyView> result = new ArrayList<>();
        int current = settings.keyVersion();
        TreeSet<Integer> versions = new TreeSet<>(store.signingKeyVersions());
        for (int version = 1; version <= current; version++) {
            versions.add(version);
        }
        for (int version : versions) {
            Optional<PublicCheckpointKey> key = version == current && createCurrent
                    ? Optional.of(service.signingPublicKey())
                    : keys.existingPublicKey(version);
            key.ifPresent(k -> result.add(view(k, version == current)));
        }
        return result;
    }

    private static PublicKeyView view(PublicCheckpointKey key, boolean current) {
        String base64 = key.publicKeyBase64();
        String pem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.publicKey().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
        return new PublicKeyView(key.version(), AuditCheckpointFormat.ALGORITHM, key.keyId(), base64, pem, current);
    }

    @Override
    public AuditCheckpointVerification verifyCheckpoints(long from, int limit) {
        return service.verify(Math.max(0, from), clamp(limit, DEFAULT_VERIFY_LIMIT, MAX_VERIFY_LIMIT));
    }

    @Override
    public CheckpointView getCheckpoint(long number) {
        AuditCheckpoint checkpoint = require(number);
        try {
            byte[] statement = AuditCheckpointFormat.statement(checkpoint);
            return new CheckpointView(checkpoint, new String(statement, StandardCharsets.US_ASCII), AuditCheckpointFormat.sha256Hex(statement));
        } catch (IllegalArgumentException malformed) {
            // A stored checkpoint with a malformed field has no statement; it is still
            // served, so it can be looked at, and the verify endpoint says what is wrong.
            return new CheckpointView(checkpoint, null, null);
        }
    }

    @Override
    public List<AuditCheckpointLeaf> getCheckpointLeaves(long number, long skip, int limit) {
        return store.leaves(require(number).id(), Math.max(0, skip), clamp(limit, DEFAULT_LEAF_LIMIT, MAX_LEAF_LIMIT));
    }

    @Override
    public RunResult writeCheckpointNow(String lookback) {
        Duration override = null;
        if (lookback != null && !lookback.isBlank()) {
            try {
                override = Duration.parse(lookback.trim());
            } catch (DateTimeParseException e) {
                throw new WebApplicationException(ErrorResponses.badRequest("lookback must be an ISO-8601 duration such as P7D or PT12H"));
            }
            if (override.isNegative() || override.compareTo(MAX_LOOKBACK) > 0) {
                throw new WebApplicationException(ErrorResponses.badRequest("lookback must be between PT0S and " + MAX_LOOKBACK));
            }
        }
        RunResult result = service.run(override);
        if (result.outcome() == Outcome.DISABLED) {
            throw new WebApplicationException(Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                    .entity(ErrorResponses.body("checkpoints_disabled",
                            "Audit checkpoints are switched off. Set eddi.audit.checkpoints.enabled=true and restart to write them."))
                    .build());
        }
        return result;
    }

    private AuditCheckpoint require(long number) {
        return store.byNumber(number).orElseThrow(() -> new WebApplicationException(Response.status(Response.Status.NOT_FOUND)
                .type(MediaType.APPLICATION_JSON).entity(ErrorResponses.body("not_found", "No audit checkpoint " + number)).build()));
    }

    private static int clamp(int value, int fallback, int max) {
        return value < 1 ? fallback : Math.min(value, max);
    }
}
