/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.migration;

import ai.labs.eddi.configs.migration.model.MigrationLog;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * The legacy channel connectors {@link ChannelConnectorMigration} refused to
 * turn into channel integrations. They were deployed before only an
 * administrator could write one, and nobody has judged them since, so
 * {@code ChannelTargetRouter} does not serve them either.
 * <p>
 * A connector is remembered by its agent and its exact settings, in the
 * migration log, which both datastores keep. A connector an administrator
 * changes is another one and is served again; the ordinary way out is a channel
 * integration for the channel.
 */
@ApplicationScoped
public class HeldLegacyConnectors {

    private static final String PREFIX = "legacy-channel-connector-held:";

    private final IMigrationLogStore log;

    @Inject
    public HeldLegacyConnectors(IMigrationLogStore log) {
        this.log = log;
    }

    public boolean isHeld(String agentId, Map<String, String> connector) {
        return log.readMigrationLog(keyOf(agentId, connector)) != null;
    }

    void hold(String agentId, Map<String, String> connector) {
        if (!isHeld(agentId, connector)) {
            log.createMigrationLog(new MigrationLog(keyOf(agentId, connector)));
        }
    }

    /** Only a digest of the settings: they can hold plaintext credentials. */
    static String keyOf(String agentId, Map<String, String> connector) {
        var content = new StringBuilder();
        new TreeMap<>(connector).forEach((key, value) -> content.append(key.length()).append(':').append(key).append('=')
                .append(value == null ? -1 : value.length()).append(':').append(value));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.toString().getBytes(StandardCharsets.UTF_8));
            return PREFIX + agentId + ":" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
