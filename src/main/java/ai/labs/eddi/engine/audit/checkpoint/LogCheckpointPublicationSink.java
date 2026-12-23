/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Writes one INFO line per checkpoint to the logger {@value #LOGGER_NAME}, for
 * a log pipeline that ships it out of the deployment.
 * <p>
 * The line carries the statement hash, the root and the fields a reader needs
 * to find the checkpoint again, and not the 6 KB signature: log pipelines cut
 * long lines, and the hash is what an auditor compares with an export
 * ({@code VerifyAuditCheckpoints --head <number>:<hash>}). Its field names are
 * chosen so the log redaction rules, which match names such as {@code token} or
 * {@code secret}, leave it alone.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class LogCheckpointPublicationSink implements AuditCheckpointPublicationSink {

    /** The dedicated logger name, so operators can route the lines. */
    public static final String LOGGER_NAME = "eddi.audit.checkpoint.publication";

    static final String NAME = "log";

    private static final Logger PUBLICATION_LOG = Logger.getLogger(LOGGER_NAME);

    private final AuditCheckpointPublicationSettings settings;
    private final Logger publicationLog;

    @Inject
    public LogCheckpointPublicationSink(AuditCheckpointPublicationSettings settings) {
        this(settings, PUBLICATION_LOG);
    }

    LogCheckpointPublicationSink(AuditCheckpointPublicationSettings settings, Logger publicationLog) {
        this.settings = settings;
        this.publicationLog = publicationLog;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean enabled() {
        return settings.logEnabled();
    }

    @Override
    public void publish(AuditCheckpoint checkpoint, String statement, String hash) throws PublicationException {
        // A line that is not emitted is not delivered.
        if (!publicationLog.isInfoEnabled()) {
            throw new PublicationException("The logger " + LOGGER_NAME + " is below INFO, so the line would not be written");
        }
        publicationLog.info(line(checkpoint, hash));
    }

    /** The published line: one line, ASCII, space-separated {@code name=value}. */
    static String line(AuditCheckpoint checkpoint, String hash) {
        return "audit-checkpoint format=" + checkpoint.format() + " number=" + checkpoint.number() + " hash=" + hash + " root="
                + checkpoint.merkleRoot() + " key-id=" + checkpoint.keyId() + " key-version=" + checkpoint.keyVersion() + " created="
                + checkpoint.createdAt() + " from=" + checkpoint.fromInclusive() + " to=" + checkpoint.toExclusive() + " leaves="
                + checkpoint.leafCount();
    }
}
