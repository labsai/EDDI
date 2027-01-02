/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.migration;

import ai.labs.eddi.configs.migration.model.MigrationLog;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which legacy channel connectors of agents may be served: the ones an
 * administrator has put into production.
 * <p>
 * Whoever knows a connector's signing secret can run turns as any user of its
 * Slack workspace. Connectors saved before only administrators could write them
 * may be anybody's, and a version that has one can come into service without
 * anybody deploying it (an older version after an undeploy, an on-demand
 * deployment for an open conversation). So the router asks for a mark that says
 * <em>exactly this connector</em> was approved.
 * <p>
 * <b>The mark</b> is an entry of the migration log, which both datastores keep
 * and every node reads. Its key holds the agent id and a digest of all settings
 * of the connector: a changed channel, secret, token or group is another
 * connector, and the same one on another agent too. Only
 * {@link #approve(String, Map)} writes it, called once a deployment succeeded
 * in which an administrator asked for it; no stored document does. It is never
 * removed.
 * <p>
 * <b>The digest covers references, not the values behind them</b>, so a mark
 * does not help a connector whose author could point it at another workspace
 * later ({@link #isBarred}).
 * <p>
 * <b>Until {@link ChannelConnectorMigration} is complete</b> no administrator
 * can have approved what 6.7 served. Then a connector is also served without a
 * mark when its author cannot forge events with it
 * ({@link #signedByAdministratorsSecret}), or when workspaces are not enforced.
 */
@ApplicationScoped
public class LegacyConnectorApprovals {

    private static final String PREFIX = "legacy-channel-connector-approved:";
    /**
     * How the vault entries start that EDDI writes for an editor: an API key given
     * to the agent setup, a {@code scope: secret} property of a conversation.
     */
    private static final String VAULTED_FOR_AN_EDITOR = "Auto-vaulted";

    private final IMigrationLogStore log;
    private final ISecretProvider secretProvider;
    private final WorkspaceSettings workspaceSettings;
    /** Never unset: a completed migration does not run again. */
    private volatile boolean migrationComplete;

    @Inject
    public LegacyConnectorApprovals(IMigrationLogStore log, ISecretProvider secretProvider, WorkspaceSettings workspaceSettings) {
        this.log = log;
        this.secretProvider = secretProvider;
        this.workspaceSettings = workspaceSettings;
    }

    public boolean isApproved(String agentId, Map<String, String> connector) {
        return log.readMigrationLog(keyOf(agentId, connector)) != null;
    }

    /**
     * Records that an administrator puts this connector into service.
     *
     * @return whether it was not approved before
     * @throws IllegalStateException
     *             when the mark was not stored: a store may only log a failed
     *             write, so it is read back
     */
    public boolean approve(String agentId, Map<String, String> connector) {
        if (isApproved(agentId, connector)) {
            return false;
        }
        log.createMigrationLog(new MigrationLog(keyOf(agentId, connector)));
        if (!isApproved(agentId, connector)) {
            throw new IllegalStateException("The approval of the legacy channel connector of agent " + agentId + " was not stored");
        }
        return true;
    }

    /**
     * Whether the router may serve this connector.
     *
     * @throws RuntimeException
     *             when that cannot be read; it is not served then
     */
    public boolean mayServe(String agentId, Map<String, String> connector) {
        if (isApproved(agentId, connector)) {
            return !isBarred(connector);
        }
        if (!migrationComplete) {
            migrationComplete = log.readMigrationLog(ChannelConnectorMigration.MIGRATION_KEY) != null;
        }
        return !migrationComplete && (!workspaceSettings.isEnforcing() || signedByAdministratorsSecret(connector));
    }

    /**
     * Whether no approval puts this connector into service, because its author can
     * {@linkplain #canChangeWorkspace move it to another workspace}. Never without
     * authorization, where nobody is less than an administrator.
     *
     * @throws IllegalStateException
     *             when the vault cannot say
     */
    public boolean isBarred(Map<String, String> connector) {
        // Ownership is stamped exactly when authorization is on.
        return workspaceSettings.isStampingOwnership() && canChangeWorkspace(connector);
    }

    /**
     * Whether the connector's author can sign its events and also write the value
     * behind its bot token. The workspace of an event is the one Slack names for
     * the token, so after any check or approval they could store a token of a
     * workspace that is not theirs and name its users. A literal token is part of
     * what was checked, and only administrators write the other kind
     * ({@link #isAdministratorsSecret}).
     *
     * @throws IllegalStateException
     *             when the vault cannot say
     */
    boolean canChangeWorkspace(Map<String, String> connector) {
        String botToken = connector.get("botToken");
        return botToken != null && botToken.contains("${") && !signedByAdministratorsSecret(connector) && !isAdministratorsSecret(botToken);
    }

    /**
     * Whether only administrators can know and write the connector's signing
     * secret.
     *
     * @throws IllegalStateException
     *             when the vault cannot say
     */
    boolean signedByAdministratorsSecret(Map<String, String> connector) {
        return isAdministratorsSecret(connector.get("signingSecret"));
    }

    /**
     * Whether only administrators can know and write what this setting stands for:
     * it is exactly one reference to an existing secret of the shared vault. Not a
     * literal, a global variable or a secret of a space, which its members write,
     * and not an entry EDDI stored for an editor: agent setup vaults the key it is
     * given in the shared vault, under a name the caller may choose. A secret that
     * does not exist counts as one an editor may still create that way.
     *
     * @throws IllegalStateException
     *             when the vault cannot say
     */
    private boolean isAdministratorsSecret(String setting) {
        var references = SecretReference.scanner().findAll(setting == null ? "" : setting);
        if (references.size() != 1 || !references.get(0).text().equals(setting.trim()) || !secretProvider.isAvailable()) {
            return false;
        }
        SecretReference reference = SecretReference.of(references.get(0));
        if (!SecretReference.DEFAULT_TENANT.equals(reference.tenantId())) {
            return false;
        }
        try {
            String description = secretProvider.getStoredMetadata(reference).description();
            return description == null || !description.startsWith(VAULTED_FOR_AN_EDITOR);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return false;
        } catch (ISecretProvider.SecretProviderException e) {
            throw new IllegalStateException("The vault could not be asked who wrote a secret of a legacy channel connector", e);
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
