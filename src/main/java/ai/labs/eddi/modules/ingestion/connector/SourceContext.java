/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.connector;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.connections.IngestionSourceRef;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The run a connector is working for.
 *
 * @param source
 *            the source's configuration, including the connector's own typed
 *            block
 * @param sourceKey
 *            the state key of the source within its knowledge base — what its
 *            stored files, document state and chunks are all keyed by
 * @param runId
 *            the run's id, or a unique {@code "preview-…"} id for a preview
 * @param preview
 *            the run only reports what would change; a connector must not write
 *            anything to the provider in either mode, and in a preview it
 *            should also avoid anything expensive it can skip
 * @param credentials
 *            where a connector that calls an authenticated provider gets the
 *            credential for each request — {@code SERVICE} connections only.
 *            Never null; {@link SourceCredentials#NONE} when the run has no
 *            connections
 * @param mediaSignature
 *            a fingerprint of the knowledge base's media settings that shape an
 *            image's entries (vector mode, companion model); null when media is
 *            off. A connector that keeps a cursor includes it in what the
 *            cursor was read under, so a change re-lists the source in full
 * @param deadline
 *            when the run's time budget ends — the same instant as
 *            {@link DiscoveryContext#deadline()}, set before the connector's
 *            access check so that check, discovery and every fetch draw on one
 *            budget. A connector bounds its waits and retries by it. Null when
 *            the run has none
 * @param stored
 *            names the stored source this run is for, for a connector that
 *            reads the knowledge base owner's own account; null when there is
 *            none, and such a connector then refuses
 * @param stillWanted
 *            whether the run would still use what is being fetched: false once
 *            its time is up or its source has been purged or taken over. Asked
 *            on the run's own thread; never null
 */
public record SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
        SourceCredentials credentials, Instant deadline, Set<MediaModality> mediaModalities, String mediaSignature,
        IngestionSourceRef stored, BooleanSupplier stillWanted) {

    /** How long a run without a deadline waits for something to come free. */
    private static final Duration DEFAULT_WAIT = Duration.ofMinutes(10);

    public SourceContext {
        stillWanted = stillWanted == null ? () -> true : stillWanted;
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sourceKey, "sourceKey");
        credentials = credentials == null ? SourceCredentials.NONE : credentials;
        mediaModalities = mediaModalities == null || mediaModalities.isEmpty()
                ? Set.of()
                : Set.copyOf(EnumSet.copyOf(mediaModalities));
    }

    /** What is left of the run: the longest anything may be waited for. */
    public Duration timeLeft() {
        if (deadline == null) {
            return DEFAULT_WAIT;
        }
        Duration left = Duration.between(Instant.now(), deadline);
        return left.isNegative() ? Duration.ZERO : left;
    }

    /** A run nobody takes away. */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials, Instant deadline, Set<MediaModality> mediaModalities, String mediaSignature,
            IngestionSourceRef stored) {
        this(source, sourceKey, runId, preview, credentials, deadline, mediaModalities, mediaSignature, stored, null);
    }

    /** A run for a stored source, with media off. */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials, Instant deadline, IngestionSourceRef stored) {
        this(source, sourceKey, runId, preview, credentials, deadline, Set.of(), null, stored);
    }

    /** A run that names no stored source. */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials, Instant deadline, Set<MediaModality> mediaModalities, String mediaSignature) {
        this(source, sourceKey, runId, preview, credentials, deadline, mediaModalities, mediaSignature, null);
    }

    /**
     * A run whose media settings carry no signature: a connector then keys nothing
     * on the vector mode or the companion model.
     */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials, Instant deadline, Set<MediaModality> mediaModalities) {
        this(source, sourceKey, runId, preview, credentials, deadline, mediaModalities, null);
    }

    /**
     * A context with media off. {@code mediaModalities} — what the source's
     * {@code settings.media} reads within its knowledge base's {@code multimodal}
     * block — is the framework's to work out, since a connector cannot see the
     * knowledge base: a connector lists a media file only when its modality is in
     * it.
     */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials) {
        this(source, sourceKey, runId, preview, credentials, null, Set.of());
    }

    /** A run with a deadline of its own and media off. */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview,
            SourceCredentials credentials, Instant deadline) {
        this(source, sourceKey, runId, preview, credentials, deadline, Set.of());
    }

    /** A run of a source that needs no credential. */
    public SourceContext(IngestionSource source, String sourceKey, String runId, boolean preview) {
        this(source, sourceKey, runId, preview, SourceCredentials.NONE);
    }
}
