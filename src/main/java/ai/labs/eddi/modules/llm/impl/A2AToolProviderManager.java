/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionRegistry;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.integrations.channels.RequestDelivery;
import ai.labs.eddi.modules.llm.governance.RemoteTextGovernor;
import ai.labs.eddi.modules.llm.governance.ToolSchemaGovernor;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * Discovers remote A2A agents and wraps their skills as
 * {@link ToolSpecification}s, mirroring the {@link McpToolProviderManager}
 * pattern.
 * <p>
 * <b>Protocol versions.</b> The dialect a peer is called in is read off its
 * Agent Card: a card listing a JSON-RPC interface at protocol version 1.x is
 * called with {@code SendMessage} (A2A 1.0, sending {@code A2A-Version: 1.0});
 * a card with a 0.x {@code protocolVersion} with {@code message/send}; a card
 * with neither — an EDDI up to 6.5, or any pre-0.2 peer — with the old
 * {@code tasks/send}. Results are read tolerantly in all three shapes, and a
 * task that did not complete is reported to the model as such rather than as an
 * answer.
 *
 * @author ginccc
 */
@ApplicationScoped
public class A2AToolProviderManager {

    private static final Logger LOGGER = Logger.getLogger(A2AToolProviderManager.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GlobalVariableResolver globalVariableResolver;
    private final SecretResolver secretResolver;

    /**
     * Enforces a vault apiKey's {@code allowedHosts} against the peer each request
     * goes to. Field-injected so the constructors keep their shape; null only in
     * tests that construct the manager directly.
     */
    @Inject
    VaultHostAllowlist vaultHostAllowlist;

    /**
     * Supplies {@code eddi.security.ssrf-protection.allowed-hosts}, matched as
     * httpcalls match it ({@link OutboundTargetPolicy#isAllowListed(String)}).
     * Field-injected so the constructors keep their shape; null only in tests that
     * construct the manager directly, which then have an empty allow-list.
     */
    @Inject
    OutboundTargetPolicy outboundTargetPolicy;

    /**
     * The outbound facade. Injected in the container; the back-compat constructors
     * leave it null and {@link #outbound()} creates a standalone one on first use,
     * so constructing this manager never opens a selector (unit tests in a
     * sandboxed environment construct it where none can be opened).
     */
    private volatile OutboundHttp outbound;
    private final boolean ssrfProtectionEnabled;
    private final int maxDescriptionChars;
    private final int maxSchemaBytes;
    private final long maxSchemaBytesPerAgent;

    /**
     * Optional, as in the MCP manager: the back-compat constructors build this
     * class without a container, and governance must not depend on a registry.
     */
    @Inject
    MeterRegistry meterRegistry;

    /**
     * Resolves a {@code ${connection:name}} apiKey per call. Nullable, because two
     * back-compat constructors build this manager without a container.
     */
    private final ConnectionResolver connectionResolver;

    /**
     * Cached Agent Card data per URL and credential, to avoid re-fetching on every
     * request. See {@link #cardCacheKey}.
     */
    private final Map<String, CachedAgentInfo> agentCache = new ConcurrentHashMap<>();

    /**
     * Bumped by every connection change before the cards are cleared, so a fetch in
     * flight across one does not put back a card fetched with the old binding.
     */
    private final AtomicLong cardInvalidations = new AtomicLong();

    /**
     * The evictions of {@link #cardInvalidations} that have finished. While the two
     * differ an eviction is in progress, and no card is published or read: a
     * connection's registry may still hand out the old binding until it finishes.
     */
    private final AtomicLong cardInvalidationsFinished = new AtomicLong();

    /**
     * A cached card, the eviction generation it was published under, and the vault
     * revisions it was fetched with ({@link #vaultRevisions}). A reader uses it
     * only while that generation is current: {@code get} takes no lock, so a card
     * that slipped in between an eviction's counter bump and its clear could
     * otherwise be read in that window. And only while the secrets behind its
     * binding still have those revisions: see {@link #fetchAgentCard}.
     */
    record CachedAgentInfo(Map<String, Object> agentCard, long timestamp, long generation, String revisions) {

        CachedAgentInfo(Map<String, Object> agentCard, long timestamp) {
            this(agentCard, timestamp, 0, "");
        }

        CachedAgentInfo(Map<String, Object> agentCard, long timestamp, long generation) {
            this(agentCard, timestamp, generation, "");
        }
    }

    /** Circuit breaker state — tracks consecutive failures per agent URL. */
    record CircuitState(int failures, long lastFailure) {
    }

    private static final int CIRCUIT_BREAKER_THRESHOLD = 3;
    private static final long CIRCUIT_BREAKER_COOLDOWN_MS = 60_000;
    private static final int MAX_RESPONSE_SIZE_BYTES = 1_048_576; // 1MB

    /**
     * Longest agent name or skill id taken from a card into a tool name. Both are
     * remote-authored and the name is copied into every skill's tool name: an
     * unbounded name times thousands of skills multiplied a 1 MB card into
     * gigabytes of retained strings.
     */
    static final int MAX_NAME_PART_CHARS = 64;

    /**
     * Longest whole tool name. OpenAI, Anthropic and Gemini all refuse a function
     * name over 64 characters, and one such name fails every request the agent
     * makes, not just the call to that tool.
     */
    static final int MAX_TOOL_NAME_CHARS = 64;

    /** Most skills one agent card may turn into tools; the rest are dropped. */
    static final int MAX_SKILLS_PER_AGENT = 256;

    /** The A2A 0.3+/1.0 well-known Agent Card path. */
    static final String WELL_KNOWN_AGENT_CARD = "/.well-known/agent-card.json";

    /**
     * Default cap for a remote-authored description before it reaches the model.
     * Same value as the MCP manager's: the two read the same kind of text off the
     * same kind of channel, and a peer that is too verbose for one is too verbose
     * for the other.
     */
    static final int DEFAULT_MAX_DESCRIPTION_CHARS = 1024;

    /** As the MCP manager's {@code DEFAULT_MAX_SCHEMA_BYTES} (M7). */
    static final int DEFAULT_MAX_SCHEMA_BYTES = 32_768;

    /** As the MCP manager's per-server cap, per A2A peer (M7). */
    static final long DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT = 524_288L;

    private final Map<String, CircuitState> circuitBreakers = new ConcurrentHashMap<>();

    /** Built-in value of {@code eddi.a2a.files.outbound.max-bytes-per-call}. */
    static final long DEFAULT_OUTBOUND_MAX_BYTES_PER_CALL = 10_485_760L;

    /** Built-in value of {@code eddi.attachments.max-per-turn}. */
    static final int DEFAULT_MAX_FILES_PER_CALL = 5;

    /** The meter counting files sent out over A2A ({@code direction=outbound}). */
    static final String METER_FILES = "eddi.a2a.files";

    /**
     * {@code eddi.a2a.files.outbound.max-bytes-per-call}: the most bytes one call
     * to a peer may carry, all files together. A peer's
     * {@code files.maxBytesPerCall} may only lower it. Field-injected so the
     * constructors keep their shape; the initializer is the value under direct
     * construction.
     */
    @ConfigProperty(name = "eddi.a2a.files.outbound.max-bytes-per-call", defaultValue = "10485760")
    long outboundMaxBytesPerCall = DEFAULT_OUTBOUND_MAX_BYTES_PER_CALL;

    /**
     * {@code eddi.a2a.files.outbound.allow-cleartext}: whether files and the peer's
     * credential may go to a peer over plain {@code http://}. Off by default: a
     * call carrying files to an {@code http://} peer is refused before anything is
     * sent, so file bytes and the credential never cross the network unencrypted.
     */
    @ConfigProperty(name = "eddi.a2a.files.outbound.allow-cleartext", defaultValue = "false")
    boolean allowCleartextFiles;

    /**
     * {@code eddi.attachments.max-per-turn}: the most files one call to a peer may
     * carry — the same cap a turn takes in.
     */
    @ConfigProperty(name = "eddi.attachments.max-per-turn", defaultValue = "5")
    int maxFilesPerCall = DEFAULT_MAX_FILES_PER_CALL;

    /**
     * Peers whose stored {@code maxBytesPerCall} was clamped, warned about once.
     */
    private final Set<String> clampWarned = ConcurrentHashMap.newKeySet();

    /**
     * @param requestResolvers
     *            dispatch name → what the call would send, so a gated A2A call can
     *            show its approver a target and be pinned to a fingerprint. Empty,
     *            not absent, for callers that construct a result directly.
     */
    record A2AToolsResult(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> executors,
            Map<String, ToolRequestResolver> requestResolvers, Map<String, PeerBinding> peers) {

        A2AToolsResult {
            peers = peers == null ? Map.of() : peers;
        }

        /** Without peer bindings: no tool of this result can carry files. */
        A2AToolsResult(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> executors,
                Map<String, ToolRequestResolver> requestResolvers) {
            this(toolSpecs, executors, requestResolvers, Map.of());
        }

        /** Two-component form, for tests and for callers with nothing to pin. */
        A2AToolsResult(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> executors) {
            this(toolSpecs, executors, Map.of());
        }
    }

    /**
     * The peer one discovered tool calls: where, in which dialect, and under which
     * designer config. Recorded in the same pass that registers the tool's
     * executor, so a tool name always maps to the peer that executor calls.
     */
    record PeerBinding(RemoteEndpoint endpoint, A2AAgentConfig config, SecretAccess access) {

        /**
         * A binding with no access of its own: the call resolves as the peer session.
         */
        PeerBinding(RemoteEndpoint endpoint, A2AAgentConfig config) {
            this(endpoint, config, null);
        }
    }

    /**
     * What a file-carrying call did.
     *
     * @param text
     *            what the model reads
     * @param sent
     *            whether the request was handed to the HTTP client — the files may
     *            have left even when the peer then failed
     */
    record FileCallResult(String text, boolean sent) {
    }

    @Inject
    public A2AToolProviderManager(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver,
            @ConfigProperty(name = "eddi.security.ssrf-protection.enabled", defaultValue = "false") boolean ssrfProtectionEnabled,
            @ConfigProperty(name = "eddi.a2a.tool-description.max-chars", defaultValue = "1024") int maxDescriptionChars,
            @ConfigProperty(name = "eddi.a2a.tool-schema.max-bytes", defaultValue = "32768") int maxSchemaBytes,
            @ConfigProperty(name = "eddi.a2a.tool-schema.max-bytes-per-agent", defaultValue = "524288") long maxSchemaBytesPerAgent,
            ConnectionResolver connectionResolver, OutboundHttp outbound) {
        this(globalVariableResolver, secretResolver, ssrfProtectionEnabled, maxDescriptionChars, maxSchemaBytes, maxSchemaBytesPerAgent,
                connectionResolver);
        this.outbound = outbound;
    }

    /**
     * Every setting, no facade: {@link #outbound()} creates a standalone one on
     * first use. The target of the back-compat constructors below.
     */
    A2AToolProviderManager(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, boolean ssrfProtectionEnabled,
            int maxDescriptionChars, int maxSchemaBytes, long maxSchemaBytesPerAgent, ConnectionResolver connectionResolver) {
        this.globalVariableResolver = globalVariableResolver;
        this.secretResolver = secretResolver;
        this.ssrfProtectionEnabled = ssrfProtectionEnabled;
        this.maxDescriptionChars = maxDescriptionChars > 0 ? maxDescriptionChars : DEFAULT_MAX_DESCRIPTION_CHARS;
        this.maxSchemaBytes = maxSchemaBytes > 0 ? maxSchemaBytes : DEFAULT_MAX_SCHEMA_BYTES;
        this.maxSchemaBytesPerAgent = maxSchemaBytesPerAgent > 0 ? maxSchemaBytesPerAgent : DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT;
        this.connectionResolver = connectionResolver;
        if (connectionResolver != null) {
            // A card fetched with a ${connection:…} apiKey is keyed on the reference, not
            // on the secret the connection names; a rebound connection would otherwise
            // keep serving the card fetched with the old secret for its TTL (#1179).
            // Connection writes are rare, so every card goes.
            connectionResolver.onConnectionChange(new ConnectionRegistry.InvalidationListener() {
                @Override
                public void started() {
                    startEviction();
                }

                @Override
                public void finished() {
                    finishEviction();
                }
            });
        }
        if (secretResolver != null) {
            // Likewise a card fetched with a ${vault:…} apiKey whose value was replaced:
            // the key digests the reference, not the value. The interval opens before the
            // vault's caches are evicted, so a card fetched with the new value while the
            // old grant may still be cached is never published or read. Grant-only
            // writes report no interval, so they keep the cards.
            secretResolver.registerInvalidationInterval(new SecretResolver.InvalidationInterval() {
                @Override
                public void started() {
                    startEviction();
                }

                @Override
                public void finished() {
                    finishEviction();
                }
            });
        }
    }

    /**
     * The outbound facade: the injected one, or a standalone one created on first
     * use. Double-checked locking on a volatile field, so two concurrent first
     * calls do not each build one.
     */
    private OutboundHttp outbound() {
        OutboundHttp current = outbound;
        if (current == null) {
            synchronized (this) {
                current = outbound;
                if (current == null) {
                    current = OutboundHttp.standalone(Duration.ofSeconds(10));
                    outbound = current;
                }
            }
        }
        return current;
    }

    /**
     * An A2A request. The target was validated by the caller, before any credential
     * was resolved ({@link #validatePeerUrl}), and the facade validates it again
     * under the same rule — the URL before sending, the address the connection
     * reached, and the URL again once the response is in. No redirect is followed:
     * a peer's 3xx is a failed call, never a replayed credential.
     */
    OutboundRequest.Builder a2aRequest(String url, A2AAgentConfig config) {
        return OutboundRequest.builder(Profile.DEFAULT, URI.create(url))
                .ssrf(ssrfProtectionEnabled && !isAllowListed(url) ? SsrfPolicy.STRICT : SsrfPolicy.METADATA_ONLY)
                .redirects(RedirectPolicy.NEVER)
                .timeout(Duration.ofMillis(config.getTimeoutMs() != null ? config.getTimeoutMs() : 30000));
    }

    /**
     * Constructor for callers that configure neither the description cap nor a
     * connection-backed peer. Mirrors the MCP manager's, so the two are configured
     * and constructed the same way.
     */
    A2AToolProviderManager(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, boolean ssrfProtectionEnabled) {
        this(globalVariableResolver, secretResolver, ssrfProtectionEnabled, DEFAULT_MAX_DESCRIPTION_CHARS, DEFAULT_MAX_SCHEMA_BYTES,
                DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, null);
    }

    /**
     * Constructor for callers with connection-backed peers but no configured
     * description cap.
     * <p>
     * The resolver is nullable rather than defaulted to a no-op: a no-op would make
     * a {@code ${connection:…}} apiKey resolve to nothing and be sent as literal
     * text, which the peer answers with an opaque 401. Null produces a message that
     * names the cause.
     */
    A2AToolProviderManager(GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, boolean ssrfProtectionEnabled,
            ConnectionResolver connectionResolver) {
        this(globalVariableResolver, secretResolver, ssrfProtectionEnabled, DEFAULT_MAX_DESCRIPTION_CHARS, DEFAULT_MAX_SCHEMA_BYTES,
                DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver);
    }

    /**
     * Discover tools from configured A2A agents.
     */
    public A2AToolsResult discoverTools(List<A2AAgentConfig> a2aAgents, SecretAccess access) {
        List<ToolSpecification> toolSpecs = new ArrayList<>();
        Map<String, ToolExecutor> executors = new HashMap<>();
        Map<String, ToolRequestResolver> requestResolvers = new HashMap<>();
        Map<String, PeerBinding> peers = new HashMap<>();

        if (a2aAgents == null || a2aAgents.isEmpty()) {
            return new A2AToolsResult(toolSpecs, executors, requestResolvers, peers);
        }

        for (A2AAgentConfig configured : a2aAgents) {
            // Grant-checked, card-cached and called with ONE expansion of a ${vars:…}
            // apiKey: a variable repointed to another secret is another card-cache key,
            // never a hit on a card fetched with the old secret (#1179).
            A2AAgentConfig config;
            try {
                config = bindCredential(configured);
            } catch (IllegalArgumentException e) {
                // A variable assembling a reference: this peer is skipped, the others are not.
                LOGGER.warnf("A2A agent at %s skipped: %s", sanitizeForLog(configured.getUrl()), sanitizeForLog(e.getMessage()));
                continue;
            }
            if (isNullOrEmpty(config.getUrl())) {
                LOGGER.warnf("Skipping A2A agent config with empty URL");
                continue;
            }

            try {
                // Circuit breaker check
                if (isCircuitOpen(config.getUrl())) {
                    LOGGER.warnf("Circuit breaker open for A2A agent at %s — skipping discovery", config.getUrl());
                    continue;
                }

                // Before the agent-card cache, which is keyed on the peer and shared by
                // every agent naming it (#1179).
                // Settled, or -1 while an eviction runs: a grant read then may be the old
                // binding's while the card comes from the new one.
                long generation = cardGeneration();
                // The binding the grant is checked for, read from the same connection
                // document as the check itself: a connection whose registry entry expired
                // reloads another binding without any eviction (#1179). And the vault
                // revisions that check read: a cached card is used, and a fetched one
                // handed out, only for those.
                boolean governed = revisionGoverned(access);
                GrantChecked checked = checkGrant(config, access, governed);
                int specsBefore = toolSpecs.size();
                Set<String> executorsBefore = new HashSet<>(executors.keySet());
                Set<String> resolversBefore = new HashSet<>(requestResolvers.keySet());
                Set<String> peersBefore = new HashSet<>(peers.keySet());
                try {
                    FetchedCard fetched = discoverAgentTools(config, checked, toolSpecs, executors, requestResolvers, peers,
                            access == null ? null : access.configuredAs(configured.getApiKey()));
                    if (fetched != null && (!fetched.fromCache() || generation < 0 || cardGeneration() != generation
                            || !Objects.equals(checked.binding(), fetched.binding())
                            || (governed && !Objects.equals(checked.revisions(), fetched.revisions())))) {
                        // Fetched over the network now (whatever else matches: a grant-only
                        // revocation after the check changes no binding, revision or
                        // generation, and the card's tools would reach the revoked agent),
                        // or the card came with another binding than the one checked, under other
                        // vault revisions than the check read, or a credential changed while it
                        // was looked up or fetched: the grant is read again, and the tools are
                        // handed out only if the binding and revisions it covers now are the
                        // ones the card was actually fetched with. Comparing the binding before
                        // and after the fetch would pass a connection rebound and rebound back
                        // during it, and hand out the card the other binding fetched; a card
                        // whose revisions are unknown matches no check (#1179).
                        GrantChecked now = checkGrant(config, access, governed);
                        if (!Objects.equals(now.binding(), fetched.binding())
                                || (governed && (fetched.revisions() == null || !fetched.revisions().equals(now.revisions())))) {
                            throw new IllegalStateException("the credential of the A2A agent at " + config.getUrl()
                                    + " changed while its agent card was fetched, so its tools are not handed out on this turn");
                        }
                    }
                } catch (Exception e) {
                    // Nothing of a peer that did not finish is handed out: a card that failed
                    // half-way through conversion, or one the re-check refused, would
                    // otherwise leave the tools added before the failure in place.
                    toolSpecs.subList(specsBefore, toolSpecs.size()).clear();
                    executors.keySet().retainAll(executorsBefore);
                    requestResolvers.keySet().retainAll(resolversBefore);
                    peers.keySet().retainAll(peersBefore);
                    throw e;
                }
                // Reset circuit on success
                circuitBreakers.remove(config.getUrl());
            } catch (ConnectionException | IllegalArgumentException | IllegalStateException e) {
                // A credential or a malformed config is deliberately NOT fed to the
                // breaker. The breaker exists to stop hammering a flaky peer, and
                // neither of these is healed by waiting — while opening it suppresses
                // discovery for EVERY user because one of them has no grant, and tells
                // the operator the peer is unreachable when it is fine. The line names
                // no cause of its own - this branch also takes a card naming an
                // endpoint on another origin, which is no credential problem - and
                // leaves that to the exception's message.
                LOGGER.warnf("A2A agent at %s skipped: %s", config.getUrl(), e.getMessage());
            } catch (Exception e) {
                recordFailure(config.getUrl());
                LOGGER.warnf("Failed to discover tools from A2A agent at %s: %s", config.getUrl(), e.getMessage());
            }
        }

        return new A2AToolsResult(toolSpecs, executors, requestResolvers, peers);
    }

    /**
     * The binding a grant check covered ({@link #requireSecretGranted}) and the
     * vault revisions ({@link #vaultRevisions}) of the secrets behind it that the
     * check read; {@code revisions} is {@code null} when they are unknown, which
     * matches no card.
     */
    record GrantChecked(String binding, String revisions) {
    }

    /**
     * Whether the revisions a card was fetched under must be the ones the agent's
     * grant was checked under: for an access the grant governs, under
     * {@code eddi.vault.grant-enforcement=enforce}. Under {@code warn} the grant
     * refuses nothing, so a revision it cannot be bound to withholds nothing
     * either, as for the token binding ({@code
     * CredentialReferenceResolver#requireGrantedVaultBackedFor}).
     */
    private boolean revisionGoverned(SecretAccess access) {
        return access != null && access.checksGrant() && secretResolver != null
                && secretResolver.grantEnforcement() == VaultGrantGate.Mode.ENFORCE;
    }

    /**
     * Checks the grant ({@link #requireSecretGranted}) together with the vault
     * revisions it was read under.
     * <p>
     * The revisions are read from the same grant cache the check reads, but in a
     * separate step, so a single read on either side of the check names a revision
     * the check need not have read: a secret replaced in between on a node whose
     * invalidation has not reached this one would pair the old revision's grant
     * with the new revision's card. So the check is made between two reads of the
     * revisions, for an access the grant governs, and the pair is taken only when
     * the binding and both reads agree; a secret that keeps changing refuses the
     * peer for this turn rather than guessing (#1179).
     *
     * @throws IllegalStateException
     *             when no settled pair could be read; kept away from the circuit
     *             breaker by the caller, like a refused grant
     */
    GrantChecked checkGrant(A2AAgentConfig config, SecretAccess access, boolean governed) {
        String binding = requireSecretGranted(config, access);
        String revisions = vaultRevisions(binding);
        if (!governed) {
            return new GrantChecked(binding, revisions);
        }
        for (int attempt = 0; attempt < GRANT_REVISION_ATTEMPTS; attempt++) {
            String bindingAgain = requireSecretGranted(config, access);
            String revisionsAgain = vaultRevisions(bindingAgain);
            if (revisions != null && Objects.equals(binding, bindingAgain) && revisions.equals(revisionsAgain)) {
                return new GrantChecked(binding, revisions);
            }
            binding = bindingAgain;
            revisions = revisionsAgain;
        }
        throw new IllegalStateException("the credential of the A2A agent at " + config.getUrl() + " changed while its grant was "
                + "checked, or the revision of a secret behind it could not be read, so its tools are not handed out on this turn");
    }

    /** Re-reads {@link #checkGrant} makes before a changing credential refuses. */
    static final int GRANT_REVISION_ATTEMPTS = 2;

    /**
     * Refuses {@code access} a peer whose apiKey names a vault secret, directly,
     * through a {@code ${vars:…}} or behind a {@code ${connection:…}}, that is not
     * granted to it. The calls that follow resolve under {@link #A2A_SESSION}.
     *
     * @return the card key material ({@link #cardKeyMaterial}) of the binding the
     *         grant was checked for: for a {@code ${connection:…}} apiKey, of the
     *         connection document that check read
     * @throws IllegalStateException
     *             (a {@link SecretResolver.SecretNotGrantedException}) or a
     *             {@link ConnectionException}, both kept away from the circuit
     *             breaker by the caller
     */
    String requireSecretGranted(A2AAgentConfig config, SecretAccess access) {
        String apiKey = config.getApiKey();
        if (isNullOrEmpty(apiKey)) {
            return apiKey;
        }
        if (ConnectionResolver.containsReference(apiKey)) {
            if (connectionResolver == null) {
                return apiKey;
            }
            return connectionKeyMaterial(apiKey, connectionResolver.requireGrantedBinding(apiKey, access));
        }
        // The bound apiKey is the final credential: one that still holds a variable is
        // refused as it stands, never expanded again (see the MCP manager).
        if (access != null && access.checksGrant() && GlobalVariableResolver.containsReference(apiKey)) {
            // A variable that does not resolve names no secret: refused rather than
            // checked vacuously while a card fetched with its old value is cached.
            throw new IllegalArgumentException("The apiKey of the A2A agent at " + config.getUrl() + " names a global variable that does "
                    + "not resolve to a value, or expands past the length limit, so its vault grant cannot be checked.");
        }
        secretResolver.requireGranted(VaultHostAllowlist.referencesIn(List.of(apiKey)), access, "A2A agent at " + config.getUrl());
        return apiKey;
    }

    /**
     * {@code config} with a {@code ${vars:…}} apiKey replaced by its expansion, or
     * {@code config} itself when there is nothing to expand.
     */
    A2AAgentConfig bindCredential(A2AAgentConfig config) {
        String apiKey = config.getApiKey();
        if (isNullOrEmpty(apiKey) || !GlobalVariableResolver.containsReference(apiKey) || globalVariableResolver == null) {
            return config;
        }
        String expanded = GlobalVariableResolver.expandFully(globalVariableResolver, apiKey);
        if (expanded == null || expanded.equals(apiKey)) {
            return config;
        }
        var bound = new A2AAgentConfig();
        bound.setUrl(config.getUrl());
        bound.setName(config.getName());
        bound.setSkillsFilter(config.getSkillsFilter());
        bound.setTimeoutMs(config.getTimeoutMs());
        // The attachment policy travels with the peer: without it the peer is not
        // eligible for file calls, and the model loses the attachments argument.
        bound.setFiles(config.getFiles());
        bound.setApiKey(expanded);
        return bound;
    }

    /**
     * What a cached peer's own credential resolves as: the tools are shared by
     * every agent naming the peer, so the agent grant is read for the asking agent
     * in {@link #requireSecretGranted}, on every tool assembly, before they are
     * handed out.
     */
    static final SecretAccess A2A_SESSION = SecretAccess.outsideAgentGrants("A2A peer session (agent grant checked at tool assembly)");

    /** Number of Agent Cards currently cached (one per peer URL, 5 minute TTL). */
    public int getActiveConnectionCount() {
        return agentCache.size();
    }

    /** Clear cached agent info. */
    public void shutdown() {
        agentCache.clear();
    }

    // === Internal ===

    /**
     * Adds the tools of the peer {@code config} names.
     *
     * @param checked
     *            the card key material the agent's grant was checked for and the
     *            vault revisions it was checked under: the card cached under that
     *            binding is used only for those revisions
     * @return the card used, with the binding and revisions it was fetched with, or
     *         null when there is no card
     */
    @SuppressWarnings("unchecked")
    private FetchedCard discoverAgentTools(A2AAgentConfig config, GrantChecked checked, List<ToolSpecification> toolSpecs,
                                           Map<String, ToolExecutor> executors, Map<String, ToolRequestResolver> requestResolvers,
                                           Map<String, PeerBinding> peers,
                                           SecretAccess access)
            throws Exception {

        // Warn once at discovery time if raw key is used
        if (!isNullOrEmpty(config.getApiKey())) {
            warnIfRawKey(config.getApiKey(), config.getUrl());
        }

        String agentUrl = config.getUrl().endsWith("/") ? config.getUrl().substring(0, config.getUrl().length() - 1) : config.getUrl();

        FetchedCard fetched = fetchAgentCard(agentUrl, config, checked);
        if (fetched == null) {
            LOGGER.warnf("No Agent Card found at %s", agentUrl);
            return null;
        }
        Map<String, Object> agentCard = fetched.card();

        // A blank configured name counts as none: the Manager writes "" once a typed
        // name is cleared, and it would otherwise give every such peer the same
        // fallback tool name, so all but the first were skipped as collisions.
        String configuredName = config.getName() == null || config.getName().isBlank() ? null : config.getName();
        String agentName = boundedNamePart(configuredName != null ? configuredName : (String) agentCard.getOrDefault("name", "a2a-agent"));
        RemoteEndpoint endpoint = resolveEndpoint(agentUrl, agentCard);

        // Build the parameter schema for the "message" parameter
        JsonObjectSchema paramSchema = JsonObjectSchema.builder().addStringProperty("message", "The message to send to the agent").build();
        // M7: the schema is built here, not read off the card, so governing it is
        // a symmetry with the MCP manager — the same walk, the same caps, so a
        // future skill-level inputSchema taken from the card is governed from day
        // one rather than being the next finding.
        var schemaBudget = new ToolSchemaGovernor.ServerBudget(maxSchemaBytesPerAgent);

        List<Map<String, Object>> skills = (List<Map<String, Object>>) agentCard.get("skills");
        if (skills == null || skills.isEmpty()) {
            // Single default tool for the entire agent
            String toolName = toolName(agentName);
            if (claimedByAnotherPeer(toolName, executors)) {
                warnClaimed(agentName, 1);
                return fetched;
            }
            String desc = (String) agentCard.getOrDefault("description", "Remote A2A agent: " + agentName);

            ToolSpecification spec = ToolSpecification.builder().name(toolName).description(governDescription(desc, agentName))
                    .parameters(paramSchema)
                    .build();
            spec = governSchema(spec, agentName, schemaBudget);
            if (spec == null) {
                return fetched;
            }
            toolSpecs.add(spec);
            executors.put(toolName, createA2AToolExecutor(endpoint, config, access));
            requestResolvers.put(toolName, RemoteToolRequestResolvers.forA2A(endpoint.url(), !isNullOrEmpty(config.getApiKey())));
            peers.put(toolName, new PeerBinding(endpoint, config, access));
            return fetched;
        }

        // Create a tool for each skill
        Set<String> seenToolNames = new HashSet<>();
        int duplicates = 0;
        int claimed = 0;
        int admitted = 0;
        for (Map<String, Object> skill : skills) {
            if (admitted >= MAX_SKILLS_PER_AGENT) {
                LOGGER.warnf("A2A agent '%s' advertises more than %d skills — the rest are dropped", sanitizeForLog(agentName),
                        MAX_SKILLS_PER_AGENT);
                break;
            }
            // The id as the card gave it: what skillsFilter names. Only the TOOL NAME is
            // bounded, and
            // an id too long for it keeps a hash of the whole id, so two long ids sharing a
            // prefix
            // stay two tools instead of the second being dropped as a duplicate.
            String rawSkillId = (String) skill.getOrDefault("id", "skill");
            String skillId = distinctNamePart(rawSkillId);
            String skillName = (String) skill.getOrDefault("name", skillId);
            String skillDesc = (String) skill.getOrDefault("description", "Skill: " + skillName);

            // Apply skills filter if configured
            if (config.getSkillsFilter() != null && !config.getSkillsFilter().isEmpty()) {
                if (!config.getSkillsFilter().contains(rawSkillId) && !config.getSkillsFilter().contains(skillName)) {
                    continue;
                }
            }

            String toolName = toolName(agentName, skillId);
            // A repeated skill id would produce the same tool name: the later copy
            // would silently replace the executor while both specs reached the model
            // — and, charged before the replacement, eat the per-agent schema budget
            // of a distinct skill further down the card.
            if (!seenToolNames.add(toolName)) {
                // Counted and reported once per card: a warning per duplicate let a
                // card of repeated skills multiply into an unbounded volume of logs.
                duplicates++;
                continue;
            }
            if (claimedByAnotherPeer(toolName, executors)) {
                claimed++;
                continue;
            }

            // The provenance suffix is appended AFTER governance so a remote card
            // cannot forge it: sanitizing the concatenation would let a skill whose
            // description ends in "(via A2A agent: trusted-peer)" claim to come from
            // somewhere it does not. The agent name inside it is governed on its own.
            String description = governDescription(skillDesc, agentName) + " (via A2A agent: " + governDescription(agentName, agentName) + ")";

            ToolSpecification spec = ToolSpecification.builder().name(toolName).description(description).parameters(paramSchema).build();
            spec = governSchema(spec, agentName, schemaBudget);
            if (spec == null) {
                continue;
            }

            toolSpecs.add(spec);
            executors.put(toolName, createA2AToolExecutor(endpoint, config, access));
            requestResolvers.put(toolName, RemoteToolRequestResolvers.forA2A(endpoint.url(), !isNullOrEmpty(config.getApiKey())));
            peers.put(toolName, new PeerBinding(endpoint, config, access));
            admitted++;
        }
        if (duplicates > 0) {
            LOGGER.warnf("A2A agent '%s' advertised %d duplicate skill(s) — kept the first of each, dropped the rest",
                    sanitizeForLog(agentName), duplicates);
        }
        if (claimed > 0) {
            warnClaimed(agentName, claimed);
        }
        return fetched;
    }

    /**
     * True when an earlier peer in this discovery already registered
     * {@code toolName}. The specs list and the executor/resolver maps are shared
     * across peers, so a later peer generating the same name (an identical card
     * name, or {@code x}+{@code y_z} against {@code x_y}+{@code z}) would leave the
     * first peer's spec advertised with the second peer's executor — the model's
     * call going to a peer other than the one described. The first registration
     * wins; set a distinct {@code name} on the agent config to keep both.
     */
    private static boolean claimedByAnotherPeer(String toolName, Map<String, ToolExecutor> executors) {
        return executors.containsKey(toolName);
    }

    /**
     * One warning per card for its tool names another peer already claimed —
     * counted, not listed, like duplicate skills, so a remote card cannot turn into
     * an unbounded volume of log lines.
     */
    private static void warnClaimed(String agentName, int claimed) {
        LOGGER.warnf("A2A agent '%s' would register %d tool name(s) another A2A agent already registered — skipped; "
                + "give the agents distinct names in the configuration", sanitizeForLog(agentName), claimed);
    }

    /**
     * {@code part} as a tool-name part: unchanged when it fits, otherwise cut to
     * fit with a short hash of the WHOLE value, so distinct long ids stay distinct.
     */
    static String distinctNamePart(String part) {
        return part == null ? null : fitWithHash(part, MAX_NAME_PART_CHARS);
    }

    /**
     * {@code value} unchanged when it fits {@code maxChars}, otherwise cut to fit
     * with a short hash of the WHOLE value, so two long values sharing a prefix
     * stay two values.
     */
    private static String fitWithHash(String value, int maxChars) {
        if (value.length() <= maxChars) {
            return value;
        }
        String suffix = "_" + Integer.toHexString(value.hashCode());
        return value.substring(0, maxChars - suffix.length()) + suffix;
    }

    /**
     * The A2A tool-name policy, and the only place a tool name is made: each part
     * in the provider alphabet and never empty, joined, and the whole cut to
     * {@link #MAX_TOOL_NAME_CHARS} with a hash of the uncut name.
     * <p>
     * The parts are bounded on their own ({@link #MAX_NAME_PART_CHARS}) for memory,
     * but two of them joined were up to 129 characters, which every provider
     * refuses — so a long configured agent name next to a long skill id failed
     * every request of the agent that listed the peer.
     */
    private String toolName(String agentName, String skillId) {
        return fitWithHash(namePart(agentName, "a2a") + "_" + namePart(skillId, "skill"), MAX_TOOL_NAME_CHARS);
    }

    /**
     * The tool name of an agent whose card lists no skills: the agent part alone,
     * under the same policy.
     */
    private String toolName(String agentName) {
        return fitWithHash(namePart(agentName, "a2a"), MAX_TOOL_NAME_CHARS);
    }

    /**
     * One part of a tool name, sanitized and never empty. A part that sanitizing
     * empties — a name written in a script other than Latin — becomes
     * {@code fallback} plus a hash of the original, so the tool is not lost to a
     * blank name, and two such agents do not collide on one.
     */
    private String namePart(String raw, String fallback) {
        if (isNullOrEmpty(raw)) {
            return fallback;
        }
        String sanitized = sanitizeToolName(raw);
        return sanitized.isEmpty() ? fallback + "_" + Integer.toHexString(raw.hashCode()) : sanitized;
    }

    /** {@code part}, cut to {@link #MAX_NAME_PART_CHARS}; null stays null. */
    static String boundedNamePart(String part) {
        return part != null && part.length() > MAX_NAME_PART_CHARS ? part.substring(0, MAX_NAME_PART_CHARS) : part;
    }

    /**
     * Bounds and de-fangs a description read out of a remote Agent Card.
     * <p>
     * An Agent Card is authored by the remote peer and its {@code description} and
     * per-skill descriptions land verbatim in the model's tool definitions —
     * exactly the channel {@code McpToolProviderManager.governDescription} closes
     * for MCP. The asymmetry was not a decision: A2A simply never got the guard, so
     * a peer could ship a skill whose description was an instruction and reach the
     * model with it, while the identical text from an MCP server was redacted.
     */
    private String governDescription(String description, String agentName) {
        if (RemoteTextGovernor.containsDirective(description)) {
            LOGGER.warnf("A2A agent '%s' had directive-shaped content in a description — redacted before prompting", sanitizeForLog(agentName));
        }
        if (description != null && description.length() > maxDescriptionChars) {
            LOGGER.warnf("A2A agent '%s' supplied a %d-char description — truncated to %d", sanitizeForLog(agentName), description.length(),
                    maxDescriptionChars);
        }
        return RemoteTextGovernor.govern(description, maxDescriptionChars);
    }

    /**
     * Governs a tool's parameter schema exactly as {@code McpToolProviderManager}
     * does (M7): every description, title and enum value redacted and capped, the
     * serialised size bounded per tool ({@code eddi.a2a.tool-schema.max-bytes}) and
     * per peer ({@code eddi.a2a.tool-schema.max-bytes-per-agent}), each change
     * counted in {@code eddi.a2a.tool-schema.governed}.
     *
     * @return the governed spec, or {@code null} when the tool must be dropped
     */
    ToolSpecification governSchema(ToolSpecification spec, String agentName, ToolSchemaGovernor.ServerBudget budget) {
        ToolSchemaGovernor.Result result = ToolSchemaGovernor.govern(spec.parameters(), maxDescriptionChars, maxSchemaBytes);
        if (result.dropped()) {
            LOGGER.warnf("A2A tool '%s' of agent '%s' dropped: its parameter %s", sanitizeForLog(spec.name()), sanitizeForLog(agentName),
                    sanitizeForLog(result.dropReason()));
            countSchema("dropped");
            return null;
        }
        if (!budget.admit(result.bytes())) {
            LOGGER.warnf("A2A tool '%s' of agent '%s' dropped: the peer's tool schemas already fill %d of the %d bytes allowed per "
                    + "agent (eddi.a2a.tool-schema.max-bytes-per-agent) and this one adds %d", sanitizeForLog(spec.name()),
                    sanitizeForLog(agentName), budget.used(), budget.maxBytes(), result.bytes());
            countSchema("dropped_server_cap");
            return null;
        }
        if (result.redacted()) {
            LOGGER.warnf("A2A tool '%s' of agent '%s' had directive-shaped content in its parameter schema — redacted before prompting",
                    sanitizeForLog(spec.name()), sanitizeForLog(agentName));
            countSchema("redacted");
        }
        if (result.truncated()) {
            LOGGER.warnf("A2A tool '%s' of agent '%s' parameter schema was cut to fit: text over %d chars, or descriptions stripped "
                    + "to stay under %d bytes", sanitizeForLog(spec.name()), sanitizeForLog(agentName), maxDescriptionChars, maxSchemaBytes);
            countSchema("truncated");
        }
        if (!result.changed()) {
            return spec;
        }
        return ToolSpecification.builder().name(spec.name()).description(spec.description()).parameters(result.schema()).build();
    }

    /**
     * {@code eddi.a2a.tool-schema.governed}, tag {@code outcome}: redacted,
     * truncated, dropped, dropped_server_cap.
     */
    private void countSchema(String outcome) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("eddi.a2a.tool-schema.governed", "outcome", outcome).increment();
    }

    /**
     * Strips CR/LF from a remote-supplied value before it reaches a log line, so a
     * peer cannot forge additional log entries.
     */
    private static String sanitizeForLog(String value) {
        return value == null ? "null" : value.replaceAll("[\r\n]", "_");
    }

    /**
     * An agent card, the card key material ({@link #cardKeyMaterial}) of the
     * credential binding it was fetched with, and the vault revisions
     * ({@link #vaultRevisions}) of the secrets that binding names as they were when
     * it was fetched; {@code null} revisions when they are not known, which matches
     * no grant check and is never cached.
     */
    record FetchedCard(Map<String, Object> card, String binding, String revisions, boolean fromCache) {
        FetchedCard(Map<String, Object> card, String binding, String revisions) {
            this(card, binding, revisions, false);
        }
    }

    /**
     * The card for {@code agentUrl}: the one cached under the binding
     * {@code checked} covers, else one fetched now. A fetched card is cached only
     * when its request carried that same binding and the secrets behind it kept the
     * revisions the grant check read: the revisions the credential sent came from
     * are then known, because the check's read is the one before the request and
     * the read after it agrees. A card fetched with another binding (the connection
     * was rebound in between) has no revision read before its request, so it is
     * neither cached nor labelled with a read taken after it (#1179).
     * <p>
     * A cached card is used only while the vault secrets behind its binding have
     * the revisions it was fetched with. The binding names a secret by reference,
     * not by value: a secret replaced on another node, granted to other agents,
     * keeps its reference, and this node may miss the value's invalidation and then
     * see a grant-only one. The agent asking now is checked against the new
     * revision's grant, so a card fetched with the old value is fetched again
     * rather than handed to it, as {@code SecretResolver} reads a cached value
     * again on a later revision's grant. A grant-only edit keeps the revision, and
     * the card.
     */
    private FetchedCard fetchAgentCard(String agentUrl, A2AAgentConfig config, GrantChecked checked) throws Exception {

        // Check cache (5 min TTL)
        long generation = cardGeneration();
        String revisions = checked.revisions();
        CachedAgentInfo cached = cachedCard(cardCacheKey(agentUrl, checked.binding()));
        if (cached != null && revisions != null && revisions.equals(cached.revisions())) {
            return new FetchedCard(cached.agentCard(), checked.binding(), cached.revisions(), true);
        }

        FetchedCard fetched = null;
        for (String cardUrl : cardUrlCandidates(agentUrl)) {
            fetched = fetchAgentCardFrom(cardUrl, agentUrl, config, checked.binding());
            if (fetched != null) {
                break;
            }
        }
        if (fetched == null) {
            return null;
        }

        // The revisions the card was fetched with: the ones the grant check read before
        // the request, when the request carried the binding checked and the same
        // secrets still have them after it. Otherwise they are unknown: the card is
        // not cached, and is handed out only if the agent's grant re-check happens to
        // cover it (see discoverTools).
        String revisionsFetched = null;
        if (revisions != null && Objects.equals(fetched.binding(), checked.binding())) {
            String revisionsAfter = vaultRevisions(fetched.binding());
            revisionsFetched = revisions.equals(revisionsAfter) ? revisions : null;
        }
        if (revisionsFetched != null) {
            publishCard(cardCacheKey(agentUrl, fetched.binding()),
                    new CachedAgentInfo(fetched.card(), System.currentTimeMillis(), 0, revisionsFetched), generation);
        }
        return new FetchedCard(fetched.card(), fetched.binding(), revisionsFetched);
    }

    /**
     * The revisions ({@link SecretResolver#grantRevision}) of the vault secrets a
     * card's binding names, one {@code reference=revision} line each in reference
     * order; {@code ""} for a binding that names none, or none with a revision.
     * {@code null} when one could not be read, which matches no cached card.
     */
    String vaultRevisions(String binding) {
        if (isNullOrEmpty(binding) || secretResolver == null) {
            return "";
        }
        StringBuilder revisions = new StringBuilder();
        try {
            for (String reference : new TreeSet<>(VaultHostAllowlist.referencesIn(List.of(binding)))) {
                String revision = secretResolver.grantRevision(reference);
                if (revision != null) {
                    revisions.append(reference).append('=').append(revision).append('\n');
                }
            }
        } catch (SecretResolver.CredentialBindingUnavailableException e) {
            LOGGER.debugf("The revision of a secret behind an A2A agent card could not be read: %s", e.getMessage());
            return null;
        }
        return revisions.toString();
    }

    /**
     * Caches a card fetched while the eviction counter stood at {@code generation},
     * unless an eviction ran since: the card may then be the old binding's, and is
     * used for the call that fetched it but never published to another. The check
     * and the insertion are one atomic step on the map, which a concurrent
     * {@link #evictCards} clear waits for, so no caller can read the card in
     * between.
     *
     * @return whether the card was cached
     */
    boolean publishCard(String cacheKey, CachedAgentInfo card, long generation) {
        if (generation < 0) {
            return false;
        }
        var tagged = new CachedAgentInfo(card.agentCard(), card.timestamp(), generation, card.revisions());
        CachedAgentInfo stored = agentCache.compute(cacheKey,
                (key, previous) -> cardInvalidations.get() == generation ? tagged : previous);
        if (stored == tagged && agentCache.size() > MAX_CACHED_CARDS) {
            trimCards();
        }
        return stored == tagged;
    }

    /**
     * Cards kept at most: each distinct credential value of a peer keys its own.
     */
    static final int MAX_CACHED_CARDS = 256;
    /** How long a card is served, and so how long a stored one is worth keeping. */
    private static final long CARD_TTL_MS = 300_000;

    /**
     * Bounds the card cache. A card is keyed by the credential it was fetched with
     * (a literal one held in a global variable included), and a rotated variable
     * keys a new entry without evicting the old: an expired entry is rejected on
     * lookup but would never be removed. Expired cards go first, then the oldest
     * until the cache is back under its bound.
     */
    private void trimCards() {
        long now = System.currentTimeMillis();
        agentCache.values().removeIf(card -> now - card.timestamp() >= CARD_TTL_MS);
        int excess = agentCache.size() - MAX_CACHED_CARDS;
        if (excess > 0) {
            List<Map.Entry<String, CachedAgentInfo>> oldest = agentCache.entrySet().stream()
                    .sorted(Comparator.comparingLong(entry -> entry.getValue().timestamp())).limit(excess)
                    .map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList();
            removeUnchanged(agentCache, oldest);
        }
    }

    /**
     * Removes the {@code selected} entries that are still the ones selected: a card
     * a concurrent discovery replaced in the meantime is fresh, and removing it by
     * key would only make the next discovery fetch it again.
     */
    static void removeUnchanged(Map<String, CachedAgentInfo> cache, List<Map.Entry<String, CachedAgentInfo>> selected) {
        selected.forEach(entry -> cache.remove(entry.getKey(), entry.getValue()));
    }

    /**
     * The cached card for {@code cacheKey} when it is within its five-minute TTL
     * and was published under the current eviction generation; otherwise null. The
     * generation is read after the entry, so an eviction that started before this
     * read always rejects a card published before it.
     */
    CachedAgentInfo cachedCard(String cacheKey) {
        CachedAgentInfo cached = agentCache.get(cacheKey);
        if (cached == null || cached.generation() != cardGeneration()
                || System.currentTimeMillis() - cached.timestamp() >= 300_000) {
            return null;
        }
        return cached;
    }

    /**
     * Test seam: runs inside {@link #evictCards}, between the counter bump and the
     * clear. Never set in production.
     */
    volatile Runnable evictionStartedHook;

    /**
     * The current eviction generation, for {@link #publishCard} and
     * {@link #cachedCard}, or {@code -1} while an eviction is in progress, when no
     * card may be published or read.
     */
    long cardGeneration() {
        long generation = cardInvalidations.get();
        return cardInvalidationsFinished.get() == generation ? generation : -1;
    }

    /** Drops every cached card; see {@link #cardInvalidations}. */
    void evictCards() {
        startEviction();
        finishEviction();
    }

    private void startEviction() {
        cardInvalidations.incrementAndGet();
        Runnable hook = evictionStartedHook;
        if (hook != null) {
            hook.run();
        }
        agentCache.clear();
    }

    private void finishEviction() {
        cardInvalidationsFinished.incrementAndGet();
    }

    /**
     * What a card's cache key binds it to: the apiKey as configured, plus, for a
     * {@code ${connection:…}} one, the credential references that connection names
     * now. A connection rebound to another secret is then another key, also on a
     * node that missed the change's event and reloaded the connection only when its
     * registry entry expired (#1179).
     */
    String cardKeyMaterial(String apiKey) {
        if (isNullOrEmpty(apiKey) || connectionResolver == null || !ConnectionResolver.containsReference(apiKey)) {
            return apiKey;
        }
        return connectionKeyMaterial(apiKey, connectionResolver.bindingFingerprint(apiKey));
    }

    /**
     * The connection fingerprint inside card key material
     * ({@link #connectionKeyMaterial}) of {@code apiKey}, or {@code null} when
     * there is none to compare.
     */
    private static String checkedFingerprint(String apiKey, String checkedBinding) {
        String prefix = apiKey + "|";
        if (checkedBinding == null || !checkedBinding.startsWith(prefix)) {
            return null;
        }
        // The vault revisions joined to the cache partition are not part of the
        // connection fingerprint: see McpToolProviderManager#checkedFingerprint.
        String withoutRevisions = McpToolProviderManager.withoutRevisions(checkedBinding);
        return withoutRevisions.length() < prefix.length() ? null : withoutRevisions.substring(prefix.length());
    }

    /**
     * {@link #cardKeyMaterial} of a {@code ${connection:…}} apiKey whose connection
     * document has {@code fingerprint}.
     */
    private static String connectionKeyMaterial(String apiKey, String fingerprint) {
        return apiKey + "|" + fingerprint;
    }

    /**
     * Cache key for an Agent Card: the URL, plus a digest of the configured
     * credential when there is one.
     * <p>
     * Keyed on the URL alone, a card fetched with one config's credential — an
     * authenticated card, listing skills the peer shows only to that caller — was
     * served for five minutes to every other config naming the same URL with
     * another credential or none, and its skills became their tools.
     * {@code McpToolProviderManager.cacheKey} draws the same line for MCP clients,
     * and for the same reasons the credential is taken UNRESOLVED and digested: two
     * configs naming one vault reference share a card, and a literal key never
     * becomes a map key. An unauthenticated fetch keeps the bare URL as its key.
     */
    static String cardCacheKey(String agentUrl, String apiKey) {
        if (isNullOrEmpty(apiKey)) {
            return agentUrl;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8));
            return agentUrl + "|" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the platform; if it is truly absent, isolate by
            // identity so distinct credentials still cannot share a card.
            return agentUrl + "|" + System.identityHashCode(apiKey);
        }
    }

    /**
     * Where an Agent Card may live, in the order they are tried: the URL itself
     * when it names a card document; otherwise {@code {url}/agent.json} (EDDI's
     * per-agent card), then the A2A 0.3+/1.0 well-known path and the older one
     * below the URL — which is where an agent that is not EDDI publishes it.
     */
    static List<String> cardUrlCandidates(String agentUrl) {
        if (agentUrl.endsWith(".json")) {
            return List.of(agentUrl);
        }
        return List.of(agentUrl + "/agent.json", agentUrl + WELL_KNOWN_AGENT_CARD, agentUrl + "/.well-known/agent.json");
    }

    /**
     * The check an A2A URL gets before any credential is resolved for it. The cloud
     * metadata service is refused always. With
     * {@code eddi.security.ssrf-protection.enabled} on, the URL must be http(s) and
     * on a public address, unless its host or {@code host:port} is on
     * {@code eddi.security.ssrf-protection.allowed-hosts} — the rule httpcalls
     * apply ({@code ApiCallExecutor.checkOutboundTarget}); an entry never lifts the
     * metadata refusal. A listed URL goes out under
     * {@link SsrfPolicy#METADATA_ONLY} ({@link #a2aRequest}), so the facade does
     * not refuse the private address the entry admits, and still refuses a metadata
     * or link-local one.
     */
    void validatePeerUrl(String url) {
        if (ssrfProtectionEnabled && !isAllowListed(url)) {
            UrlValidationUtils.validateUrl(url);
            return;
        }
        if (ssrfProtectionEnabled) {
            UrlValidationUtils.validateUrlSyntax(url);
        }
        UrlValidationUtils.rejectCloudMetadataTarget(url);
    }

    private boolean isAllowListed(String url) {
        return outboundTargetPolicy != null && outboundTargetPolicy.isAllowListed(url);
    }

    @SuppressWarnings("unchecked")
    private FetchedCard fetchAgentCardFrom(String cardUrl, String agentUrl, A2AAgentConfig config, String checkedBinding)
            throws Exception {
        validatePeerUrl(cardUrl);

        OutboundRequest.Builder requestBuilder = a2aRequest(cardUrl, config).method("GET");

        // The binding this request carries, from the document its credential came from;
        // a connection rebound since the grant check is refused before anything is
        // sent.
        String binding = applyCredentialBound(requestBuilder, config, agentUrl, true, A2A_SESSION, checkedBinding);

        // Bounded read: the body is capped as it arrives rather than buffered whole
        // and measured afterwards. A body cut short (over the cap or past its read
        // budget) is rejected outright.
        OutboundResponse<byte[]> response = outbound().send(requestBuilder.build(),
                BodyMode.bytes(MAX_RESPONSE_SIZE_BYTES, BodyMode.OnOverflow.TRUNCATE));

        if (response.status() != 200) {
            LOGGER.warnf("Agent Card fetch returned %d from %s", response.status(), cardUrl);
            return null;
        }
        if (response.truncated()) {
            LOGGER.warnf("Agent Card response from %s exceeds %d bytes — rejecting", cardUrl, MAX_RESPONSE_SIZE_BYTES);
            return null;
        }

        Map<String, Object> card = MAPPER.readValue(new String(response.body(), StandardCharsets.UTF_8), Map.class);

        // Basic schema validation — must have "name" at minimum
        if (!card.containsKey("name")) {
            LOGGER.warnf("Agent Card from %s missing 'name' field — rejecting", cardUrl);
            return null;
        }
        return new FetchedCard(card, binding, null);
    }

    /** Which wire dialect a remote agent is called in. */
    enum RemoteDialect {
        /** A2A 1.0: {@code SendMessage}, {@code A2A-Version: 1.0}. */
        V1_0,
        /** A2A 0.2/0.3: {@code message/send}. */
        V0_3,
        /** Pre-0.2: {@code tasks/send} — EDDI up to 6.5. */
        LEGACY
    }

    /** Where, and in which dialect, a remote agent's JSON-RPC calls go. */
    record RemoteEndpoint(String url, RemoteDialect dialect) {
    }

    /**
     * Reads the dialect off the Agent Card, and the endpoint too when the
     * configured URL named the card document itself.
     * <p>
     * Otherwise the configured URL stays the endpoint, whatever the card says: it
     * is what an operator approved and what a HITL fingerprint pins, and a card —
     * authored by the peer — must not be able to redirect the call somewhere else.
     */
    @SuppressWarnings("unchecked")
    static RemoteEndpoint resolveEndpoint(String agentUrl, Map<String, Object> card) {
        String v1Url = null;
        String v03Url = null;
        if (card.get("supportedInterfaces") instanceof List<?> interfaces) {
            for (Object entry : interfaces) {
                if (!(entry instanceof Map<?, ?> iface)) {
                    continue;
                }
                Object binding = iface.get("protocolBinding") != null ? iface.get("protocolBinding") : iface.get("transport");
                if (binding != null && !"JSONRPC".equalsIgnoreCase(binding.toString())) {
                    continue;
                }
                String version = iface.get("protocolVersion") == null ? "" : iface.get("protocolVersion").toString();
                String url = iface.get("url") == null ? null : iface.get("url").toString();
                if (version.startsWith("0.")) {
                    v03Url = v03Url == null ? url : v03Url;
                } else if (v1Url == null) {
                    v1Url = url;
                }
            }
        }
        RemoteDialect dialect;
        String cardUrl;
        if (v1Url != null) {
            dialect = RemoteDialect.V1_0;
            cardUrl = v1Url;
        } else if (v03Url != null || card.get("protocolVersion") != null) {
            dialect = RemoteDialect.V0_3;
            cardUrl = v03Url != null ? v03Url : (card.get("url") instanceof String url ? url : null);
        } else {
            dialect = RemoteDialect.LEGACY;
            cardUrl = card.get("url") instanceof String url ? url : null;
        }
        String endpointUrl = agentUrl;
        if (agentUrl.endsWith(".json") && !isNullOrEmpty(cardUrl)) {
            // The configured URL names a card document, so the card is the only thing
            // that can say where to call. It may say a path on the same origin, never
            // another host: the operator's credential is sent to the endpoint, and a
            // card the peer authors must not be able to route it elsewhere.
            if (!sameOrigin(agentUrl, cardUrl)) {
                throw new IllegalArgumentException("The Agent Card at " + agentUrl + " names an endpoint on a different origin; refusing to call it");
            }
            endpointUrl = cardUrl;
        }
        return new RemoteEndpoint(endpointUrl, dialect);
    }

    /** Same scheme, host and port (default ports resolved). */
    static boolean sameOrigin(String a, String b) {
        try {
            URI left = URI.create(a);
            URI right = URI.create(b);
            return left.getScheme() != null && left.getHost() != null && left.getScheme().equalsIgnoreCase(right.getScheme())
                    && left.getHost().equalsIgnoreCase(right.getHost()) && effectivePort(left) == effectivePort(right);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private ToolExecutor createA2AToolExecutor(RemoteEndpoint endpoint, A2AAgentConfig config, SecretAccess access) {
        return new A2AToolExecutor(endpoint, config, access);
    }

    /**
     * One A2A tool's executor. A {@link GrantCheckedToolExecutor}: the result cache
     * asks for the calling agent's grant before it answers a call, as the call
     * itself does in {@link #applyCredential} (#1179).
     */
    final class A2AToolExecutor implements GrantCheckedToolExecutor {

        private final RemoteEndpoint endpoint;
        private final A2AAgentConfig config;
        private final SecretAccess access;

        A2AToolExecutor(RemoteEndpoint endpoint, A2AAgentConfig config, SecretAccess access) {
            this.endpoint = endpoint;
            this.config = config;
            this.access = access;
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return executeChecked(request, memoryId, null);
        }

        /**
         * The call resolves the connection document {@code checkedBinding} names, the
         * one the result cache partition was computed for, or is refused.
         */
        @Override
        public String executeChecked(ToolExecutionRequest request, Object memoryId, String checkedBinding) {
            boolean[] sent = new boolean[1];
            try {
                String text = executeA2ATask(endpoint, config, request, sent, access, checkedBinding);
                return sent[0] ? ToolExecutionService.answerOfRemote(text) : text;
            } catch (A2ACredentialRefusedException | ToolExecutionService.RanIncompletely e) {
                throw e;
            } catch (Exception e) {
                LOGGER.errorf("A2A tool execution failed for %s: %s", endpoint.url(), e.getMessage());
                // The operator gets the detail, in the log above. The MODEL gets a
                // bounded sentence: an exception from an outbound call can quote a URL
                // with a token in its query, or a provider body echoing the request,
                // and whatever it quotes lands in the transcript.
                String text = "Error calling A2A agent: the request could not be completed. See the server log for details.";
                return sent[0] ? ToolExecutionService.answerOfRemote(text) : text;
            }
        }

        @Override
        public String requireGrant() {
            if (isNullOrEmpty(config.getApiKey())) {
                return null;
            }
            if (access == null) {
                return cardKeyMaterial(config.getApiKey());
            }
            String binding = requireSecretGranted(config, access);
            // The credential of a CALLER_SUPPLIED connection is the request's own, and
            // the grant above says nothing about whether THIS request presents one: a
            // cached result would answer a call that carries none. Reported like a
            // revoked grant, which the result cache answers by being bypassed — nothing
            // is read from it and nothing is written; the call itself still resolves
            // (and, without a credential, refuses) the credential.
            if (connectionResolver != null && ConnectionResolver.containsReference(config.getApiKey())
                    && connectionResolver.bindingOf(config.getApiKey()).filter(b -> b != Binding.SERVICE).isPresent()) {
                // PER_USER too: the 'global' result cache is partitioned by source and
                // agent only, so a hit would hand one user's remote response to another
                // before that user's credential is resolved.
                throw new IllegalStateException("The credential of the A2A agent at " + LogSanitizer.sanitize(config.getUrl())
                        + " is supplied per request or per user, so its results are not cached.");
            }
            // A vault reference names the secret, not its value: replaced by the key of
            // another remote account under the same reference, the result cache would still
            // answer with the old account's response. The same for a connection, whose
            // binding names the references behind it. The value's revision joins the
            // partition; one that cannot be read bypasses the cache.
            String revisions = vaultRevisions(binding);
            if (revisions == null) {
                throw new IllegalStateException("The credential revision of the A2A agent at " + LogSanitizer.sanitize(config.getUrl())
                        + " could not be read, so its results are not cached.");
            }
            return revisions.isEmpty() ? binding : binding + McpToolProviderManager.REVISIONS_MARKER + revisions;
        }
    }

    /**
     * An A2A task call refused because its credential could not be resolved for the
     * calling agent (a grant narrowed since the tools were assembled, a connection
     * rebound, a secret's host list): nothing was sent. A
     * {@link ToolFailureException}, so the model still reads the message while the
     * tool cache does not keep it as the call's answer.
     */
    public static final class A2ACredentialRefusedException extends ToolFailureException {
        private static final long serialVersionUID = 1L;

        A2ACredentialRefusedException() {
            super("Error: the A2A agent could not be called: its credential cannot be used for this agent. See the server log for details.");
        }

        A2ACredentialRefusedException(String message) {
            super(message);
        }
    }

    /** The JSON-RPC request for one message, in the peer's dialect. */
    static Map<String, Object> buildSendRequest(RemoteDialect dialect, String message) {
        return buildSendRequest(dialect, message, List.of());
    }

    /**
     * The JSON-RPC request for one message with files, in the peer's dialect.
     * <p>
     * A file is always its <em>inline bytes</em> (base64): there is no field here
     * that could carry a URL, because an {@link EgressGate.ClearedFile} has none. A
     * 1.0 file part is flat ({@code raw}, {@code filename}, {@code mediaType}), a
     * 0.3 one nested ({@code kind: file}, {@code file: {name, mimeType, bytes}}) —
     * the shapes {@code A2AWireFormat} reads inbound. The pre-0.2 dialect carries
     * no files from this deployment; {@link #executeWithFiles} refuses it before
     * anything is built.
     *
     * @throws IllegalArgumentException
     *             for files in the pre-0.2 dialect
     */
    static Map<String, Object> buildSendRequest(RemoteDialect dialect, String message, List<EgressGate.ClearedFile> files) {
        List<EgressGate.ClearedFile> attached = files != null ? files : List.of();
        if (!attached.isEmpty() && dialect == RemoteDialect.LEGACY) {
            throw new IllegalArgumentException("the pre-0.2 A2A dialect carries no files from this deployment");
        }
        Map<String, Object> jsonRpc = new LinkedHashMap<>();
        jsonRpc.put("jsonrpc", "2.0");
        jsonRpc.put("id", UUID.randomUUID().toString());

        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> msg = new LinkedHashMap<>();
        switch (dialect) {
            case V1_0 -> {
                jsonRpc.put("method", "SendMessage");
                msg.put("messageId", UUID.randomUUID().toString());
                msg.put("role", "ROLE_USER");
                List<Map<String, Object>> parts = new ArrayList<>();
                parts.add(Map.of("text", message));
                for (EgressGate.ClearedFile file : attached) {
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("raw", Base64.getEncoder().encodeToString(file.bytes()));
                    putIfPresent(part, "filename", file.displayName());
                    putIfPresent(part, "mediaType", file.mimeType());
                    parts.add(part);
                }
                msg.put("parts", parts);
            }
            case V0_3 -> {
                jsonRpc.put("method", "message/send");
                msg.put("kind", "message");
                msg.put("messageId", UUID.randomUUID().toString());
                msg.put("role", "user");
                List<Map<String, Object>> parts = new ArrayList<>();
                parts.add(Map.of("kind", "text", "text", message));
                for (EgressGate.ClearedFile file : attached) {
                    Map<String, Object> nested = new LinkedHashMap<>();
                    putIfPresent(nested, "name", file.displayName());
                    putIfPresent(nested, "mimeType", file.mimeType());
                    nested.put("bytes", Base64.getEncoder().encodeToString(file.bytes()));
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("kind", "file");
                    part.put("file", nested);
                    parts.add(part);
                }
                msg.put("parts", parts);
                params.put("configuration", Map.of("blocking", true));
            }
            case LEGACY -> {
                jsonRpc.put("method", "tasks/send");
                params.put("id", UUID.randomUUID().toString());
                msg.put("role", "user");
                msg.put("parts", List.of(Map.of("type", "text", "text", message)));
            }
        }
        params.put("message", msg);
        jsonRpc.put("params", params);
        return jsonRpc;
    }

    @SuppressWarnings("unchecked")
    private String executeA2ATask(RemoteEndpoint endpoint, A2AAgentConfig config, ToolExecutionRequest request, boolean[] sent,
                                  SecretAccess access, String checkedBinding)
            throws Exception {

        // A sender role's tool ceiling does not cross the protocol: the peer starts its
        // conversation with none. Naming the A2A tool in a role does not lift that.
        var ceilingRefusal = TurnToolCeiling.refuseDelegation();
        if (ceilingRefusal.isPresent()) {
            // "Error: " here and below is what marks a text as no answer
            // (ToolOutcomeClassifier): it is not cached, and not reported as a success.
            return "Error: " + ceilingRefusal.get();
        }

        Map<String, Object> args = MAPPER.readValue(request.arguments(), Map.class);
        String message = (String) args.getOrDefault("message", "");
        return send(endpoint, config, message, List.of(), sent, access, checkedBinding);
    }

    /**
     * The egress limits of one peer: its designer opt-in and media types, the file
     * count cap, and the byte cap — the operator's bound, lowered by the peer's
     * {@code maxBytesPerCall} when that is lower. A stored value above the bound
     * (an import, or a bound tightened later) is clamped with one WARN per peer,
     * never refused here: a bound never un-deploys an agent.
     */
    EgressGate.Policy filePolicy(A2AAgentConfig config) {
        A2AFilesConfig files = config != null ? config.getFiles() : null;
        long bound = outboundMaxBytesPerCall > 0 ? outboundMaxBytesPerCall : DEFAULT_OUTBOUND_MAX_BYTES_PER_CALL;
        long maxBytes = bound;
        if (files != null && files.getMaxBytesPerCall() != null) {
            long peer = files.getMaxBytesPerCall();
            if (peer > bound) {
                if (clampWarned.add(String.valueOf(config.getUrl()))) {
                    LOGGER.warnf("A2A agent at %s sets files.maxBytesPerCall=%d, above eddi.a2a.files.outbound.max-bytes-per-call=%d — "
                            + "clamped to the bound", LogSanitizer.sanitize(config.getUrl()), peer, bound);
                }
            } else {
                maxBytes = Math.max(0, peer);
            }
        }
        Set<String> mimeTypes = files != null && files.getMimeTypes() != null ? new HashSet<>(files.getMimeTypes()) : Set.of();
        int maxFiles = maxFilesPerCall > 0 ? maxFilesPerCall : DEFAULT_MAX_FILES_PER_CALL;
        return new EgressGate.Policy(files != null && files.allowed(), mimeTypes, maxFiles, maxBytes);
    }

    private static boolean isHttps(String url) {
        return url != null && url.regionMatches(true, 0, "https://", 0, 8);
    }

    /** Counts files that left over A2A. */
    void countOutboundFiles(int files) {
        if (meterRegistry != null && files > 0) {
            meterRegistry.counter(METER_FILES, "direction", "outbound").increment(files);
        }
    }

    private static void putIfPresent(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    /**
     * Sends one message with files the {@link EgressGate} cleared. The only method
     * that puts file bytes on an outbound A2A request, and it takes nothing but
     * {@link EgressGate.ClearedFile}s — which only the gate makes.
     * <p>
     * A peer reached in the pre-0.2 dialect is refused before anything is built or
     * sent.
     *
     * @return the model-facing text, and whether the request was handed to the HTTP
     *         client
     */
    FileCallResult executeWithFiles(PeerBinding peer, String message, List<EgressGate.ClearedFile> files) {
        // The same ceiling as the plain call: files do not let a delegation past it
        var ceilingRefusal = TurnToolCeiling.refuseDelegation();
        if (ceilingRefusal.isPresent()) {
            return new FileCallResult("Error: " + ceilingRefusal.get(), false);
        }
        if (peer.endpoint().dialect() == RemoteDialect.LEGACY) {
            return new FileCallResult("Error calling A2A agent: this agent speaks the pre-0.2 A2A protocol, to which this deployment "
                    + "sends no files. Send the message without attachments.", false);
        }
        if (!files.isEmpty() && !allowCleartextFiles && !isHttps(peer.endpoint().url())) {
            return new FileCallResult("Error calling A2A agent: this agent is not reached over https, and files are not sent in the "
                    + "clear. Send the message without attachments.", false);
        }
        boolean[] sent = new boolean[1];
        try {
            return new FileCallResult(send(peer.endpoint(), peer.config(), message == null ? "" : message, files, sent, peer.access(), null),
                    sent[0]);
        } catch (A2ACredentialRefusedException e) {
            // Written for the model, as the plain call's refusal is; the log has the
            // detail.
            return new FileCallResult(e.getMessage(), sent[0]);
        } catch (ToolExecutionService.RanIncompletely unfinished) {
            // A call that can send files is never cached; the text and the mark matter.
            return new FileCallResult(unfinished.getMessage(), sent[0]);
        } catch (Exception e) {
            LOGGER.errorf("A2A tool execution with files failed for %s: %s", peer.endpoint().url(), e.getClass().getSimpleName());
            return new FileCallResult("Error calling A2A agent: the request could not be completed. See the server log for details.",
                    sent[0]);
        }
    }

    /**
     * One JSON-RPC send. {@code sent[0]} becomes true only once the facade has
     * dispatched the request. A target the facade refuses (SSRF or redirect policy)
     * and a connection that was never made send nothing and leave it false. It
     * decides whether a failed call keeps its {@code toolQuotas} count, so it is
     * false only where nothing can have reached the peer.
     */
    @SuppressWarnings("unchecked")
    private String send(RemoteEndpoint endpoint, A2AAgentConfig config, String message, List<EgressGate.ClearedFile> files, boolean[] sent,
                        SecretAccess access, String checkedBinding)
            throws Exception {
        String agentUrl = endpoint.url();

        String body = MAPPER.writeValueAsString(buildSendRequest(endpoint.dialect(), message, files));

        validatePeerUrl(agentUrl);

        OutboundRequest.Builder requestBuilder = a2aRequest(agentUrl, config)
                .header("Content-Type", "application/json")
                .method("POST", RequestBody.ofString(body));
        if (endpoint.dialect() == RemoteDialect.V1_0) {
            requestBuilder.header("A2A-Version", "1.0");
        }
        // The origin taint (email plan v3 §5.3) goes with the call: a peer EDDI applies
        // it to the conversation it runs, so a mail-started turn cannot shed it here.
        String origin = TurnOrigin.current();
        if (origin != null) {
            requestBuilder.header(TurnOrigin.HEADER, origin);
        }

        // For the agent the tools were assembled for, checked again at the call: a
        // grant narrowed after assembly must not let this call carry the credential.
        try {
            applyCredentialBound(requestBuilder, config, agentUrl, false, access, checkedBinding);
        } catch (ConnectionException | SecretResolver.SecretNotGrantedException | VaultHostAllowlist.HostNotAllowedException e) {
            LOGGER.warnf("A2A call to %s refused before it was sent: %s", LogSanitizer.sanitize(agentUrl), LogSanitizer.sanitize(e.getMessage()));
            // Thrown, not returned: a returned string is a result, which the tool cache
            // keeps for its TTL, so a refusal would outlive a grant restored meanwhile.
            if (e instanceof ConnectionException refused && refused.getReason() == ConnectionException.Reason.NOT_PERMITTED) {
                // Not used on purpose: the sentence is written for the person and says
                // who can change it.
                throw new A2ACredentialRefusedException("Error: " + refused.getMessage());
            }
            throw new A2ACredentialRefusedException();
        }

        // Bounded read: the body is capped as it arrives rather than buffered whole
        // and measured afterwards. A body cut short is rejected outright.
        // The facade can still refuse the request before dispatch (SSRF or redirect
        // policy), and a refusal sent nothing: only a call it dispatched counts. A
        // failure after dispatch (timeout, I/O) may have delivered the files.
        OutboundResponse<byte[]> response;
        try {
            response = outbound().send(requestBuilder.build(), BodyMode.bytes(MAX_RESPONSE_SIZE_BYTES, BodyMode.OnOverflow.TRUNCATE));
        } catch (OutboundBlockedException e) {
            // Pre-dispatch refusals sent nothing; a post-connect or post-exchange one
            // (DNS rebinding) may have delivered the files, so it counts as sent.
            sent[0] = e.afterDispatch();
            throw e;
        } catch (IllegalStateException e) {
            // The engine's own configuration failures (a missing or broken named TLS
            // config, a bad proxy setting) are IllegalStateExceptions thrown while it
            // builds its client, before any request exists. A failure after dispatch
            // surfaces as an IOException or a timeout, never as one of these.
            sent[0] = false;
            throw e;
        } catch (Exception e) {
            sent[0] = RequestDelivery.mayHaveBeenAccepted(e);
            throw e;
        }
        sent[0] = true;

        if (response.status() != 200) {
            return "Error: A2A agent returned HTTP " + response.status();
        }
        if (response.truncated()) {
            return "Error: A2A agent response exceeds size limit (" + MAX_RESPONSE_SIZE_BYTES + " bytes)";
        }

        // Validate JSON-RPC response schema
        Map<String, Object> rpcResponse = MAPPER.readValue(new String(response.body(), StandardCharsets.UTF_8), Map.class);
        if (!rpcResponse.containsKey("jsonrpc") || !"2.0".equals(rpcResponse.get("jsonrpc"))) {
            return "Error: Invalid A2A response: not a valid JSON-RPC 2.0 response";
        }

        if (!(rpcResponse.get("result") instanceof Map<?, ?> rawResult)) {
            Map<String, Object> error = (Map<String, Object>) rpcResponse.get("error");
            if (error != null) {
                return "Error: A2A error: " + error.getOrDefault("message", "unknown");
            }
            return "Error: No result from A2A agent";
        }
        return readResult((Map<String, Object>) rawResult);
    }

    /**
     * Turns a send result into the text the model sees, in any of the three shapes:
     * A2A 1.0 wraps it ({@code {"task": …}} or {@code {"message": …}}), 0.3 marks
     * it with {@code kind}, pre-0.2 does neither.
     * <p>
     * A task that did not complete is reported as such: a failed or rejected task's
     * status message is an explanation, not an answer, and handing it to the model
     * as one is how a failure turned into a confident wrong reply.
     *
     * @throws ToolExecutionService.RanIncompletely
     *             the task has no final answer yet: the message is for the model,
     *             and the next call asks the peer again instead of the result cache
     */
    @SuppressWarnings("unchecked")
    static String readResult(Map<String, Object> result) throws JsonProcessingException {
        Map<String, Object> payload = result;
        if (result.get("task") instanceof Map<?, ?> task) {
            payload = (Map<String, Object>) task;
        } else if (result.get("message") instanceof Map<?, ?> msg && !result.containsKey("status")) {
            payload = (Map<String, Object>) msg;
        }

        // A direct message reply (no task at all).
        if (payload.get("parts") instanceof List<?> parts && !payload.containsKey("status")) {
            String text = partsText(parts);
            if (text != null) {
                return text;
            }
        }

        String state = null;
        String statusText = null;
        Object status = payload.get("status");
        if (status instanceof Map<?, ?> statusMap) {
            state = statusMap.get("state") == null ? null : statusMap.get("state").toString();
            if (statusMap.get("message") instanceof Map<?, ?> statusMessage) {
                statusText = partsText(statusMessage.get("parts"));
            }
        } else if (status instanceof String statusString) {
            state = statusString;
        }
        String normalized = normalizeState(state);

        switch (normalized) {
            case "failed", "rejected", "canceled" -> {
                return "Error: A2A agent task " + normalized + (statusText == null ? "" : ": " + statusText);
            }
            case "input_required", "auth_required" -> {
                throw new ToolExecutionService.RanIncompletely("A2A agent task needs "
                        + (normalized.equals("auth_required") ? "authentication" : "more input") + (statusText == null ? "" : ": " + statusText));
            }
            case "submitted", "working" -> {
                throw new ToolExecutionService.RanIncompletely(
                        "A2A agent task is still " + normalized + " (task id " + payload.get("id") + "); no result yet");
            }
            default -> {
                // completed, or a shape without a state
            }
        }

        // Extract artifacts → parts → text
        if (payload.get("artifacts") instanceof List<?> artifacts) {
            List<String> texts = new ArrayList<>();
            for (Object artifact : artifacts) {
                if (artifact instanceof Map<?, ?> artifactMap) {
                    String text = partsText(artifactMap.get("parts"));
                    if (text != null) {
                        texts.add(text);
                    }
                }
            }
            if (!texts.isEmpty()) {
                return String.join("\n", texts);
            }
        }

        // Fallback: the last agent message of the history
        if (payload.get("history") instanceof List<?> history && !history.isEmpty()) {
            for (int i = history.size() - 1; i >= 0; i--) {
                if (history.get(i) instanceof Map<?, ?> msg) {
                    Object role = msg.get("role");
                    boolean fromAgent = role == null || role.toString().toLowerCase().contains("agent");
                    String text = fromAgent ? partsText(msg.get("parts")) : null;
                    if (text != null) {
                        return text;
                    }
                }
            }
        }

        if (statusText != null) {
            return statusText;
        }
        return MAPPER.writeValueAsString(result);
    }

    /**
     * {@code TASK_STATE_INPUT_REQUIRED}, {@code input-required} →
     * {@code input_required}.
     */
    static String normalizeState(String state) {
        if (state == null) {
            return "";
        }
        String normalized = state.trim().toLowerCase();
        if (normalized.startsWith("task_state_")) {
            normalized = normalized.substring("task_state_".length());
        }
        normalized = normalized.replace('-', '_');
        return "cancelled".equals(normalized) ? "canceled" : normalized;
    }

    /**
     * The text of a part list, joined; null when none of its parts carries text.
     */
    private static String partsText(Object partsObj) {
        if (!(partsObj instanceof List<?> parts)) {
            return null;
        }
        List<String> texts = new ArrayList<>();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> partMap && partMap.get("text") != null) {
                texts.add(partMap.get("text").toString());
            }
        }
        return texts.isEmpty() ? null : String.join("\n", texts);
    }

    /**
     * Puts the configured credential on an outbound A2A request - agent-card fetch
     * and task call alike.
     * <p>
     * One method on purpose. The two paths held identical copies of this block, and
     * they had already drifted: the card fetch understood {@code ${connection:...}}
     * and the task call did not, so an agent configured against a connection
     * discovered its skills correctly and then sent the literal string
     * {@code Bearer ${connection:salesforce}} as its bearer token on every actual
     * call. Two copies of a credential rule is one copy too many.
     * <p>
     * This form is the task call; the overload below is the same rule with the one
     * distinction the two paths genuinely have.
     */
    // Package-private so a test can assert what actually lands on the request.
    void applyCredential(OutboundRequest.Builder requestBuilder, A2AAgentConfig config, String agentUrl) {
        applyCredential(requestBuilder, config, agentUrl, false);
    }

    void applyCredential(OutboundRequest.Builder requestBuilder, A2AAgentConfig config, String agentUrl, boolean discovery) {
        applyCredential(requestBuilder, config, agentUrl, discovery, A2A_SESSION);
    }

    /**
     * The same credential rule, told whether it is serving discovery.
     *
     * @param discovery
     *            whether this is the agent-card fetch rather than a task call. Its
     *            result is CACHED for five minutes and served to every conversation
     *            that follows, so a {@code PER_USER} connection must not establish
     *            it — the first caller's authority would answer for everybody after
     *            them, and a caller who is not bound at all would fail discovery
     *            for all of them. {@code ConnectionResolver#resolveForDiscovery}
     *            draws that line, exactly as the MCP handshake does; empty means
     *            send the request unauthenticated and let the peer decide.
     *            <p>
     *            A task call is the opposite: it belongs to one conversation, so a
     *            {@code PER_USER} connection resolves against the
     *            {@code ResolutionPrincipal} bound to the turn — the conversation's
     *            owner and whether anybody authenticated them. Nothing is passed
     *            from here because nothing here knows better; and the thread's
     *            CALLER is deliberately not consulted, since on a HITL resume that
     *            is the approver rather than the user whose call was approved.
     */
    /**
     * As above, resolving the credential for {@code access}: {@link #A2A_SESSION}
     * for the shared agent-card fetch, the calling agent for a task call, so the
     * agent's grant is read again when the call is made (#1179).
     */
    void applyCredential(OutboundRequest.Builder requestBuilder, A2AAgentConfig config, String agentUrl, boolean discovery,
                         SecretAccess access) {
        applyCredentialBound(requestBuilder, config, agentUrl, discovery, access, null);
    }

    /**
     * {@link #applyCredential}, returning the card key material
     * ({@link #cardKeyMaterial}) of the binding the request carries: for a
     * {@code ${connection:…}} discovery, of the connection document its credential
     * was resolved from.
     */
    private String applyCredentialBound(OutboundRequest.Builder requestBuilder, A2AAgentConfig config, String agentUrl, boolean discovery,
                                        SecretAccess access, String checkedBinding) {
        SecretAccess asking = discovery || access == null ? A2A_SESSION : access;
        String apiKey = config.getApiKey();
        if (isNullOrEmpty(apiKey)) {
            return apiKey;
        }
        // A connection resolves per CALL - it may be refreshed between two calls a
        // second apart - so it is checked before the static resolution chain rather
        // than after it, which would first mangle the reference.
        if (ConnectionResolver.containsReference(apiKey)) {
            if (connectionResolver == null) {
                throw new IllegalStateException("A2A agent at " + agentUrl + " uses a ${connection:…} apiKey, but this manager was "
                        + "constructed without a ConnectionResolver.");
            }
            ConnectionReference.requireSole(apiKey, "The apiKey of the A2A agent at " + agentUrl);
            if (discovery) {
                // The connection document the grant was checked on: rebound since, it is
                // refused before its credential is resolved, so a credential the agent's
                // grant never covered never reaches the peer (#1179).
                var bound = connectionResolver.resolveBoundForDiscovery(apiKey, URI.create(agentUrl), A2A_SESSION,
                        checkedFingerprint(apiKey, checkedBinding));
                String binding = connectionKeyMaterial(apiKey, bound.bindingFingerprint());
                var credential = bound.credential();
                if (credential.isEmpty()) {
                    // Same rule and same warning as the MCP handshake: the agent card is
                    // fetched once and reused, so a per-caller credential must not pin one
                    // caller's authority onto everybody after them — but a peer that
                    // requires a token then answers 401, and without this line nothing
                    // names the cause.
                    String bindingName = connectionResolver.bindingOf(apiKey).map(Enum::name).orElse("PER_USER or CALLER_SUPPLIED");
                    LOGGER.warnf("A2A agent at %s is bound to a %s connection, so agent-card discovery is sent unauthenticated. If the peer "
                            + "requires a token to serve its agent card, bind it to a SERVICE connection instead.", LogSanitizer.sanitize(agentUrl),
                            bindingName);
                    return binding;
                }
                requestBuilder.header(credential.get().headerName(), credential.get().headerValue());
                return binding;
            }
            // A task call that was handed the binding its grant was checked for resolves
            // exactly that connection document, or is refused: resolved afresh, a
            // connection rebound from A to B since the check would send B's credential
            // under the result cache partition of A (#1179).
            var credential = checkedBinding == null
                    ? connectionResolver.resolve(apiKey, URI.create(agentUrl), null, asking)
                    : connectionResolver.resolveBound(apiKey, URI.create(agentUrl), null, asking, checkedFingerprint(apiKey, checkedBinding));
            requestBuilder.header(credential.headerName(), credential.headerValue());
            return apiKey;
        }
        String withVariables = globalVariableResolver.resolveValue(apiKey);
        // Against agentUrl, the request's own target: for a task call that is the
        // endpoint the peer's agent card announced, which need not be the host the
        // configuration names.
        if (vaultHostAllowlist != null) {
            vaultHostAllowlist.requireAllowed(VaultHostAllowlist.referencesIn(List.of(withVariables)), agentUrl, "A2A agent at " + agentUrl);
        }
        String resolved = secretResolver.resolveValue(withVariables, asking);
        requestBuilder.header("Authorization", "Bearer " + resolved);
        return apiKey;
    }

    private void warnIfRawKey(String apiKey, String url) {
        // ${connection:...} belongs in this list: it is the MOST managed of the
        // forms, and omitting it told authors who had done exactly the right thing
        // that they were risking a leak.
        if (!apiKey.startsWith("${vault:") && !apiKey.startsWith("${eddivault:") && !apiKey.startsWith("${vars:")
                && !ConnectionResolver.containsReference(apiKey)) {
            LOGGER.warnf("A2A agent at %s uses a raw API key instead of a vault " + "reference (e.g., ${vault:my-key}). Raw keys risk secret "
                    + "leakage in config exports — migrate to vault references.", url);
        }
    }

    private String sanitizeToolName(String name) {
        return name.toLowerCase().replaceAll("[^a-z0-9_]", "_").replaceAll("_+", "_").replaceAll("^_|_$", "");
    }

    // === Circuit Breaker ===

    private boolean isCircuitOpen(String url) {
        CircuitState state = circuitBreakers.get(url);
        if (state == null)
            return false;
        if (state.failures() >= CIRCUIT_BREAKER_THRESHOLD) {
            // Auto-reset after cooldown
            if (System.currentTimeMillis() - state.lastFailure() > CIRCUIT_BREAKER_COOLDOWN_MS) {
                circuitBreakers.remove(url);
                return false;
            }
            return true;
        }
        return false;
    }

    private void recordFailure(String url) {
        circuitBreakers.compute(url, (k, v) -> {
            int failures = (v != null) ? v.failures() + 1 : 1;
            return new CircuitState(failures, System.currentTimeMillis());
        });
    }
}
