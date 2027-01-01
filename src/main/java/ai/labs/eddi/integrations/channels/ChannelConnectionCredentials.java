/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelKeyProof;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Credentials of a connection-backed channel type
 * ({@link ChannelTypeDescriptor#connectionBacked()}): the integration names an
 * EDDI connection in {@code platformConfig.connection} and holds no secret
 * itself.
 * <p>
 * <b>At save time</b> ({@link #validateForSave}) the caller must be allowed to
 * use the connection — a channel acts with its credential, so naming a
 * connection is using it, exactly as aiming a channel at an agent is (see
 * {@code RestChannelIntegrationStore.requireUseOnTargets}). A connection that
 * does not exist and one the caller may not use get the same answer, so the
 * check cannot be used to discover other people's connections. Then the
 * connection must be {@code SERVICE}-bound, of an accepted auth type, allowed
 * to reach the type's API origin and, for a type whose application id is its
 * OAuth client id, be that application's.
 * <p>
 * <b>On every send</b> ({@link #resolve}) the credential is resolved through
 * {@link ConnectionResolver#resolveService}, with the real destination and the
 * binding and auth type re-checked: the connection may have been edited since
 * the integration was saved, and nothing here caches a resolved value — the
 * connection layer already caches and refreshes tokens single-flight, and a
 * token kept next to the router's 60-second configuration cache would outlive a
 * rotation. It is resolved with no principal: an inbound chat event runs as no
 * verified EDDI user.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class ChannelConnectionCredentials {

    private static final Logger LOGGER = Logger.getLogger(ChannelConnectionCredentials.class);

    /** One segment of a connection reference: a tenant id or a name. */
    private static final Pattern SEGMENT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private static final String REFERENCE_PREFIX = "${connection:";

    private final Instance<ConnectionResolver> connectionResolver;
    private final ChannelTypeRegistry channelTypes;
    private final IConnectionStore connectionStore;
    private final ResourceAccessGuard accessGuard;

    /**
     * The live ownership proofs ({@link ChannelApplicationProof}); {@code null}
     * outside CDI.
     */
    private final Instance<ChannelApplicationProof> applicationProofs;

    /** How long a passed application proof is trusted at intake. */
    static final long PROVEN_TTL_MILLIS = 60L * 60 * 1000;
    /**
     * How long a failed one is remembered, so a refused binding is not re-proven
     * per request.
     */
    static final long UNPROVEN_TTL_MILLIS = 30L * 1000;
    /**
     * How long a proof made in the background (a binding with no stored proof) is
     * trusted.
     */
    static final long BACKGROUND_PROVEN_TTL_MILLIS = 24L * 60 * 60 * 1000;
    static final int MAX_BACKGROUND_PROOFS = 8;
    private static final int PROOF_CACHE_MAX = 1000;

    private final Set<String> inFlightProofs = ConcurrentHashMap.newKeySet();

    private record ProofOutcome(boolean proven, long expiresAtMillis) {
    }

    /**
     * Outcome of the application proof per binding (connection, application, key,
     * channel and servers): filled by a passed save and by
     * {@link #applicationProven}.
     */
    private final Map<String, ProofOutcome> proofOutcomes = new ConcurrentHashMap<>();

    public ChannelConnectionCredentials(Instance<ConnectionResolver> connectionResolver, ChannelTypeRegistry channelTypes,
            IConnectionStore connectionStore, ResourceAccessGuard accessGuard) {
        this(connectionResolver, channelTypes, connectionStore, accessGuard, null);
    }

    @Inject
    public ChannelConnectionCredentials(Instance<ConnectionResolver> connectionResolver, ChannelTypeRegistry channelTypes,
            IConnectionStore connectionStore, ResourceAccessGuard accessGuard, Instance<ChannelApplicationProof> applicationProofs) {
        this.applicationProofs = applicationProofs;
        this.connectionResolver = connectionResolver;
        this.channelTypes = channelTypes != null ? channelTypes : ChannelTypeRegistry.builtIns();
        this.connectionStore = connectionStore;
        this.accessGuard = accessGuard;
    }

    /**
     * The connection {@code platformConfig.connection} names: a bare name,
     * {@code tenant/name} for a workspace's connection, or the same wrapped as
     * {@code ${connection:…}}. Empty when absent or malformed.
     */
    public static Optional<ConnectionReference> connectionOf(Map<String, String> platformConfig) {
        return parseConnection(platformConfig == null ? null : platformConfig.get(ChannelTypeDescriptor.KEY_CONNECTION));
    }

    /**
     * One connection name in the forms {@link #connectionOf} accepts. Empty when
     * absent or malformed.
     */
    public static Optional<ConnectionReference> parseConnection(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String value = raw.trim();
        if (value.startsWith(REFERENCE_PREFIX) && value.endsWith("}")) {
            value = value.substring(REFERENCE_PREFIX.length(), value.length() - 1).trim();
        }
        String[] parts = value.split("/", -1);
        if (parts.length > 2) {
            return Optional.empty();
        }
        for (String part : parts) {
            if (!SEGMENT.matcher(part).matches()) {
                return Optional.empty();
            }
        }
        return Optional.of(parts.length == 2
                ? new ConnectionReference(parts[0], parts[1])
                : new ConnectionReference(ConnectionReference.DEFAULT_TENANT, parts[0]));
    }

    /**
     * The {@code ${connection:…}} reference an integration's configuration names,
     * or {@code null}.
     */
    public static String connectionReference(Map<String, String> platformConfig) {
        return connectionOf(platformConfig).map(ConnectionReference::toReferenceString).orElse(null);
    }

    /**
     * Save-time errors of a connection-backed integration's connection (see the
     * class comment). Empty for a type that is not connection-backed, or when the
     * name itself is malformed (reported by
     * {@link ChannelTypeRegistry#validatePlatformConfig}).
     */
    public List<String> validateForSave(ChannelTypeDescriptor descriptor, Map<String, String> platformConfig) {
        if (!descriptor.connectionBacked()) {
            return List.of();
        }
        Optional<ConnectionReference> parsed = connectionOf(platformConfig);
        if (parsed.isEmpty()) {
            return List.of();
        }
        ConnectionReference connection = parsed.get();
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            return reject(descriptor, "connections_unavailable",
                    "Connections are not available in this deployment, so platformConfig.connection cannot be checked.");
        }
        UseCheck usable = requireMayUse(connection);
        if (usable.refusal() != null) {
            return reject(descriptor, "connection_not_usable", usable.refusal());
        }
        Optional<String> applicationId = descriptor.applicationId(platformConfig).filter(id -> !id.isBlank());
        boolean claimsApplication = applicationId.isPresent() && descriptor.routingKeys(null, platformConfig)
                .contains(ChannelTypeDescriptor.applicationKey(applicationId.get()));
        if (claimsApplication && !mayEdit(usable.connectionId())) {
            // USE lets someone send through a shared connection; it must not let them
            // take over the application's direct messages. Existence is no secret here:
            // the caller already passed the USE check.
            return reject(descriptor, "application_needs_edit",
                    "platformConfig.connection: a channel-less integration answers application '" + applicationId.get()
                            + "''s direct messages, which needs edit access to connection '" + connection.name()
                            + "', not only use access.");
        }
        String reference = connection.toReferenceString();
        URI origin = descriptor.apiOrigin().orElse(null);
        ConnectionResolver resolver = connectionResolver.get();
        Optional<String> clientId;
        try {
            resolver.requireServiceTarget(reference, origin, descriptor.acceptedConnectionAuthTypes());
            clientId = descriptor.applicationIdIsConnectionClientId() ? resolver.oauthClientIdOf(reference) : Optional.empty();
        } catch (ConnectionException e) {
            if (e.getReason() == ConnectionException.Reason.TARGET_NOT_ALLOWED && origin != null) {
                return reject(descriptor, "connection_target", "platformConfig.connection: " + e.getMessage()
                        + " The connection's baseUrlAllowlist must contain " + origin + ".");
            }
            return reject(descriptor, "connection_invalid", "platformConfig.connection: " + e.getMessage());
        }
        // Compared ignoring case: the ids in question are GUIDs, which Entra shows in
        // lower case and other tools in upper case.
        if (descriptor.applicationIdIsConnectionClientId() && applicationId.isPresent()
                && !clientId.filter(applicationId.get()::equalsIgnoreCase).isPresent()) {
            // Not proof of the secret on its own — connection saves never test it — but
            // the application id is tied to a connection an administrator configured
            // with that client id, which this caller may use (and edit, when it claims
            // DMs). A type with a requiredConnectionIdentity adds the proof below.
            return reject(descriptor, "application_not_owned", "The " + descriptor.id() + " application id must be the OAuth client id "
                    + "of the connection in platformConfig.connection.");
        }
        Optional<ConnectionIdentityRequirement> identity = descriptor.requiredConnectionIdentity(platformConfig);
        if (identity.isPresent()) {
            ConnectionIdentityRequirement required = identity.get();
            try {
                // Proof of possession: one token from the pinned endpoint with the
                // connection's own secret or certificate.
                resolver.proveServiceIdentity(reference, required.clientId(), required.tokenUrl(), required.scope());
            } catch (ConnectionException e) {
                return reject(descriptor, "identity_not_proven", "platformConfig.connection: " + e.getMessage());
            }
        }
        for (String key : descriptor.additionalConnectionKeys()) {
            String raw = platformConfig.get(key);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Optional<ConnectionReference> extra = parseConnection(raw);
            if (extra.isEmpty()) {
                return reject(descriptor, "connection_invalid", "platformConfig." + key + " must name a connection: a name, "
                        + "tenant/name or ${connection:…}.");
            }
            UseCheck extraUse = requireMayUse(extra.get());
            if (extraUse.refusal() != null) {
                return reject(descriptor, "connection_not_usable", "platformConfig." + key + ": " + extraUse.refusal());
            }
            List<String> errors = descriptor.validateAdditionalConnection(key, platformConfig, extra.get().toReferenceString(), resolver);
            if (!errors.isEmpty()) {
                return reject(descriptor, "connection_invalid", String.join(" ", errors));
            }
        }
        List<String> proofErrors = proveApplication(descriptor, platformConfig, resolver, reference);
        if (proofErrors.isEmpty()) {
            rememberProof(descriptor, platformConfig, true, PROVEN_TTL_MILLIS);
        }
        return proofErrors;
    }

    /**
     * Whether the binding's application proof holds, for an inbound adapter about
     * to trust the binding's public key. <b>Never calls the remote API on the
     * caller's thread</b>: the request it serves has seconds to answer.
     * <ol>
     * <li>A proof this process made (a passed save, or an earlier background proof)
     * is trusted for {@link #PROVEN_TTL_MILLIS}.</li>
     * <li>The proof a save stored on the integration ({@link ChannelKeyProof}) is
     * trusted for as long as it digests the binding's current configuration, so a
     * saved binding is accepted after a restart without any call.</li>
     * <li>Otherwise (a restore, a migration, a direct store write) the answer is
     * {@code false} now and a background proof is started: deduplicated per
     * binding, at most {@link #MAX_BACKGROUND_PROOFS} at once, and a failure is
     * remembered for {@link #UNPROVEN_TTL_MILLIS}. When it passes, the next call
     * answers {@code true}.</li>
     * </ol>
     * Fails closed. A type with no registered proof answers {@code true}.
     */
    public boolean applicationProven(ChannelTypeDescriptor descriptor, ChannelIntegrationConfiguration integration) {
        if (descriptor == null || integration == null) {
            return false;
        }
        Map<String, String> platformConfig = integration.getPlatformConfig();
        if (!hasProof(descriptor)) {
            return true;
        }
        String cacheKey = proofKey(descriptor, platformConfig);
        ProofOutcome cached = proofOutcomes.get(cacheKey);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expiresAtMillis() > now) {
            return cached.proven();
        }
        ChannelKeyProof stored = integration.getKeyProof();
        if (stored != null && stored.getBinding() != null && stored.getBinding().equals(bindingDigest(cacheKey))) {
            return true;
        }
        startBackgroundProof(descriptor, integration, cacheKey);
        return false;
    }

    /**
     * The record to store on an integration whose save just passed its application
     * proof, or empty when this save proved nothing (the type has no proof).
     */
    public Optional<ChannelKeyProof> proofOfSave(ChannelTypeDescriptor descriptor, Map<String, String> platformConfig) {
        ProofOutcome outcome = proofOutcomes.get(proofKey(descriptor, platformConfig));
        if (outcome == null || !outcome.proven() || outcome.expiresAtMillis() <= System.currentTimeMillis()) {
            return Optional.empty();
        }
        return Optional.of(new ChannelKeyProof(bindingDigest(proofKey(descriptor, platformConfig)), Instant.now()));
    }

    private void startBackgroundProof(ChannelTypeDescriptor descriptor, ChannelIntegrationConfiguration integration, String cacheKey) {
        Map<String, String> platformConfig = integration.getPlatformConfig();
        String reference = connectionReference(platformConfig);
        if (reference == null || connectionResolver == null || !connectionResolver.isResolvable()) {
            rememberProof(descriptor, platformConfig, false, UNPROVEN_TTL_MILLIS);
            return;
        }
        if (inFlightProofs.size() >= MAX_BACKGROUND_PROOFS || !inFlightProofs.add(cacheKey)) {
            return;
        }
        String name = integration.getName();
        try {
            // A proof that ended after the caller looked stored its outcome before it gave
            // up the key: look again now that the key is held.
            ProofOutcome meanwhile = proofOutcomes.get(cacheKey);
            if (meanwhile != null && meanwhile.expiresAtMillis() > System.currentTimeMillis()) {
                inFlightProofs.remove(cacheKey);
                return;
            }
            Thread.startVirtualThread(OrgPropagation.wrap(() -> {
                boolean proven = false;
                try {
                    proven = proveApplication(descriptor, platformConfig, connectionResolver.get(), reference).isEmpty();
                } catch (RuntimeException e) {
                    LOGGER.warnf("The %s application proof for '%s' could not run: %s", descriptor.id(), sanitize(name), e.getMessage());
                } finally {
                    rememberProof(descriptor, platformConfig, proven, proven ? BACKGROUND_PROVEN_TTL_MILLIS : UNPROVEN_TTL_MILLIS);
                    inFlightProofs.remove(cacheKey);
                }
            }));
        } catch (RuntimeException | Error e) {
            inFlightProofs.remove(cacheKey);
            throw e;
        }
    }

    private boolean hasProof(ChannelTypeDescriptor descriptor) {
        if (applicationProofs == null) {
            return false;
        }
        for (ChannelApplicationProof proof : applicationProofs) {
            if (descriptor.id().equals(proof.channelType())) {
                return true;
            }
        }
        return false;
    }

    private void rememberProof(ChannelTypeDescriptor descriptor, Map<String, String> platformConfig, boolean proven, long ttlMillis) {
        if (proofOutcomes.size() >= PROOF_CACHE_MAX) {
            proofOutcomes.clear();
        }
        proofOutcomes.put(proofKey(descriptor, platformConfig), new ProofOutcome(proven, System.currentTimeMillis() + ttlMillis));
    }

    private static String proofKey(ChannelTypeDescriptor descriptor, Map<String, String> platformConfig) {
        return descriptor.id() + "|" + new TreeMap<>(platformConfig == null ? Map.of() : platformConfig);
    }

    private static String bindingDigest(String proofKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(proofKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The errors of every {@link ChannelApplicationProof} registered for the type,
     * each given the connection's credential per target. A proof that throws is a
     * refusal, not a pass.
     */
    private List<String> proveApplication(ChannelTypeDescriptor descriptor, Map<String, String> platformConfig, ConnectionResolver resolver,
                                          String reference) {
        if (applicationProofs == null) {
            return List.of();
        }
        List<String> errors = new ArrayList<>();
        for (ChannelApplicationProof proof : applicationProofs) {
            if (!descriptor.id().equals(proof.channelType())) {
                continue;
            }
            try {
                errors.addAll(proof.prove(platformConfig,
                        target -> resolver.resolveService(reference, target, descriptor.acceptedConnectionAuthTypes())));
            } catch (ConnectionException e) {
                errors.add("platformConfig.connection: " + e.getMessage());
            } catch (RuntimeException e) {
                LOGGER.warnf("The %s application proof failed: %s", descriptor.id(), e.getMessage());
                errors.add("The " + descriptor.id() + " application could not be verified right now. Please retry.");
            }
        }
        if (!errors.isEmpty()) {
            channelTypes.recordRejected(descriptor.id(), "application_not_proven");
        }
        return errors;
    }

    /**
     * Whether {@code integration}'s connection still holds the identity its type
     * demands ({@link ChannelTypeDescriptor#requiredConnectionIdentity}) and has
     * proven it for the connection exactly as it is now
     * ({@link ConnectionResolver#requireProvenServiceIdentity}: remembered from an
     * earlier proof, else one token exchange). An inbound adapter calls this before
     * trusting the integration with a verified application's traffic: save
     * validation is skipped by a ZIP import or a direct store write, and the
     * connection can be edited after the save.
     * <p>
     * {@code true} for a type that ties no identity to its connection;
     * {@code false} for one that does
     * ({@link ChannelTypeDescriptor#applicationIdIsConnectionClientId}) when the
     * configuration is too incomplete to say which identity.
     */
    public boolean holdsRequiredIdentity(ChannelTypeDescriptor descriptor, ChannelIntegrationConfiguration integration) {
        return checkRequiredIdentity(descriptor, integration) == IdentityCheck.HELD;
    }

    /** The outcome of {@link #checkRequiredIdentity}. */
    public enum IdentityCheck {
        /** The connection holds the identity and has proven it. */
        HELD,
        /**
         * The connection is not the identity the type demands, or the identity provider
         * refused its credential.
         */
        MISMATCH,
        /**
         * The identity could not be proven right now: the token endpoint was
         * unreachable or failed transiently, or the connection's client credential
         * changed while it was being used ({@code SECRET_CHANGING}). Nothing says the
         * connection is wrong; the proof is retried after
         * {@code ConnectionResolver.FAILED_PROOF_TTL}.
         */
        UNVERIFIED
    }

    /**
     * {@link #holdsRequiredIdentity}, telling a connection that is not the right
     * identity ({@link IdentityCheck#MISMATCH}) apart from one whose proof could
     * not be obtained because the token endpoint was unavailable
     * ({@link IdentityCheck#UNVERIFIED}). Both refuse the traffic; they are counted
     * apart ({@code identity_mismatch}, {@code identity_unverified}) so that an
     * outage at the identity provider does not read as a misconfiguration.
     */
    public IdentityCheck checkRequiredIdentity(ChannelTypeDescriptor descriptor, ChannelIntegrationConfiguration integration) {
        if (descriptor == null || integration == null) {
            return IdentityCheck.MISMATCH;
        }
        Optional<ConnectionIdentityRequirement> identity = descriptor.requiredConnectionIdentity(integration.getPlatformConfig());
        if (identity.isEmpty()) {
            return descriptor.applicationIdIsConnectionClientId() ? IdentityCheck.MISMATCH : IdentityCheck.HELD;
        }
        String reference = connectionReference(integration.getPlatformConfig());
        if (reference == null || connectionResolver == null || !connectionResolver.isResolvable()) {
            return IdentityCheck.MISMATCH;
        }
        ConnectionIdentityRequirement required = identity.get();
        try {
            connectionResolver.get().requireProvenServiceIdentity(reference, required.clientId(), required.tokenUrl(), required.scope());
            return IdentityCheck.HELD;
        } catch (ConnectionException e) {
            // A credential rotated during the proof is transient too: nothing says the
            // connection is the wrong identity, and the proof is retried.
            if (e.getReason() == ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE
                    || e.getReason() == ConnectionException.Reason.SECRET_CHANGING) {
                channelTypes.recordCredentialRefused(descriptor.id(), "identity_unverified");
                return IdentityCheck.UNVERIFIED;
            }
            channelTypes.recordCredentialRefused(descriptor.id(), "identity_mismatch");
            return IdentityCheck.MISMATCH;
        }
    }

    /**
     * The outcome of {@link #requireMayUse}: the connection's id when the caller
     * may use it, else the refusal.
     */
    private record UseCheck(String connectionId, String refusal) {
        static UseCheck refused(String refusal) {
            return new UseCheck(null, refusal);
        }
    }

    /**
     * Whether the caller may name connection {@code value} in {@code field} of a
     * channel integration that is not connection-backed (the email channel's mail
     * login and S/MIME signing connection): null when it may, else the one refusal
     * a missing and a forbidden connection share. Run it before any other check of
     * that connection, so no later error describes a connection the caller may not
     * use. A malformed name is null here; the field's own validation reports it.
     */
    public String useRefusal(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Optional<ConnectionReference> parsed = connectionOf(Map.of(ChannelTypeDescriptor.KEY_CONNECTION, value));
        return parsed.map(connection -> requireMayUse(connection, field).refusal()).orElse(null);
    }

    /**
     * The connection's id when the caller may use it, else the one message a
     * missing connection and a forbidden one share.
     */
    private UseCheck requireMayUse(ConnectionReference connection) {
        return requireMayUse(connection, "platformConfig.connection");
    }

    private UseCheck requireMayUse(ConnectionReference connection, String field) {
        String uniform = field + ": no usable connection '" + connection.name() + "' — it does not exist, or you "
                + "may not use it. Ask its owner to share it with you, or create your own.";
        String id;
        try {
            id = connectionStore == null ? null : connectionStore.idOfName(connection.tenantId(), connection.name());
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("Could not look up connection '%s' for a channel save: %s", sanitize(connection.name()), e.getMessage());
            return UseCheck.refused(field + " could not be checked right now. Please retry.");
        }
        if (id == null) {
            return UseCheck.refused(uniform);
        }
        if (accessGuard != null) {
            try {
                accessGuard.requireUseAccess(id, "connection");
            } catch (ForbiddenException e) {
                return UseCheck.refused(uniform);
            }
        }
        return new UseCheck(id, null);
    }

    /** Whether the caller holds EDIT on the connection with that id. */
    private boolean mayEdit(String connectionId) {
        if (accessGuard == null) {
            return true;
        }
        try {
            accessGuard.requireAccess(connectionId, AccessLevel.EDIT, "connection");
            return true;
        } catch (ForbiddenException e) {
            return false;
        }
    }

    private List<String> reject(ChannelTypeDescriptor descriptor, String reason, String message) {
        channelTypes.recordRejected(descriptor.id(), reason);
        return List.of(message);
    }

    /**
     * The credential header for one outbound call of {@code integration} to
     * {@code target}. Resolve it immediately before the call and drop it after;
     * never store it.
     *
     * @throws ConnectionException
     *             when the integration is not of a connection-backed type, names no
     *             usable connection, the connection is no longer
     *             {@code SERVICE}-bound or of an accepted auth type, may not be
     *             sent to {@code target}, or cannot be resolved
     */
    public ResolvedCredential resolve(ChannelIntegrationConfiguration integration, URI target) {
        if (integration == null) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "No channel integration to resolve for.");
        }
        ChannelTypeDescriptor descriptor = channelTypes.find(integration.getChannelType())
                .filter(ChannelTypeDescriptor::connectionBacked)
                .orElseThrow(() -> new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "Channel type '" + integration.getChannelType() + "' does not take its credential from a connection."));
        try {
            String reference = connectionReference(integration.getPlatformConfig());
            if (reference == null) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "The channel integration names no connection in platformConfig.connection.");
            }
            if (connectionResolver == null || !connectionResolver.isResolvable()) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "Connections are not available in this deployment.");
            }
            return connectionResolver.get().resolveService(reference, target, descriptor.acceptedConnectionAuthTypes());
        } catch (ConnectionException e) {
            channelTypes.recordCredentialRefused(descriptor.id(), e.getReason().name().toLowerCase(Locale.ROOT));
            throw e;
        }
    }
}
