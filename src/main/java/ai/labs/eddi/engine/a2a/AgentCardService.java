/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.a2a;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.branding.BrandRequest;
import ai.labs.eddi.configs.branding.BrandingService;
import ai.labs.eddi.configs.branding.model.ResolvedBrand;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.a2a.A2AModels.AgentAuthentication;
import ai.labs.eddi.engine.a2a.A2AModels.AgentCapabilities;
import ai.labs.eddi.engine.a2a.A2AModels.AgentCard;
import ai.labs.eddi.engine.a2a.A2AModels.AgentInterface;
import ai.labs.eddi.engine.a2a.A2AModels.AgentProvider;
import ai.labs.eddi.engine.a2a.A2AModels.AgentSkill;
import ai.labs.eddi.engine.a2a.A2AModels.InboundFileMode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Generates A2A Agent Cards from deployed EDDI agent configurations.
 *
 * @author ginccc
 */
@ApplicationScoped
public class AgentCardService {

    private static final Logger LOGGER = Logger.getLogger(AgentCardService.class);

    /** How many agent descriptors a single card lookup will scan. */
    private static final int MAX_AGENT_DESCRIPTORS = 100;

    /**
     * How long the roster scans behind {@link #getDefaultAgentCard()} and
     * {@link #listA2AAgents()} are reused.
     * <p>
     * {@code /.well-known/agent.json} is anonymous by design, and on a deployment
     * with no A2A-enabled agent — the default — the stop-at-first-match shortcut
     * never stops: every request scanned all {@value #MAX_AGENT_DESCRIPTORS}
     * candidates, two store reads apiece, so one unauthenticated GET cost about two
     * hundred database queries and a loop of them was a free amplifier against the
     * database. Caching the result, empty included, makes that one scan per window
     * no matter how many requests arrive, and concurrent requests during a scan
     * wait for it rather than starting their own. An agent switching
     * {@code a2aEnabled} shows up in discovery within the window; the per-agent
     * card and the task endpoint read the agent directly and are never stale.
     * <p>
     * Shared by every caller, so nothing that depends on the caller goes in: the
     * full roster is filtered per request, and the default card is chosen for an
     * anonymous caller whoever asks.
     */
    static final Duration ROSTER_CACHE_TTL = Duration.ofSeconds(30);

    /** A card with the id of its agent, which the access decision needs. */
    private record RosterEntry(String agentId, AgentCard card) {
    }

    private final Cache<Boolean, List<RosterEntry>> rosterCache = Caffeine.newBuilder()
            .maximumSize(2)
            .expireAfterWrite(ROSTER_CACHE_TTL)
            .build();

    private final IAgentStore agentStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final String baseUrl;
    private final boolean authEnabled;
    private final String oidcAuthServerUrl;
    private final String publicTokenEndpoint;
    private final String keycloakPublicUrl;
    private final String applicationVersion;

    /**
     * The deployment's product name, read per card: the provider, the fallback name
     * and description and the default skill name it instead of EDDI
     * (white-labeling). The brand is cached for 30 seconds in
     * {@link BrandingService}, the roster for {@link #ROSTER_CACHE_TTL}, so a
     * rebrand reaches discovery within about a minute.
     */
    private final Supplier<String> productName;

    /**
     * Input modes every EDDI agent accepts: text parts, and data parts read as
     * JSON.
     */
    static final List<String> INPUT_MODES = List.of("text/plain", "application/json");
    static final List<String> OUTPUT_MODES = List.of("text/plain");

    /**
     * The file media types advertised next to {@link #INPUT_MODES} when inbound
     * file parts are switched on ({@code eddi.a2a.files.inbound} not {@code off}):
     * the types the attachment forwarder hands a model natively.
     */
    static final List<String> FILE_INPUT_MODES = List.of("application/pdf", "image/png", "image/jpeg", "image/gif", "image/webp");

    /** The input modes every card advertises. */
    private final List<String> inputModes;

    /** The name under which the card declares its Bearer scheme. */
    static final String BEARER_SCHEME = "bearer";
    static final String OIDC_SCHEME = "oidc";

    @Inject
    public AgentCardService(IAgentStore agentStore, IDocumentDescriptorStore documentDescriptorStore,
            @ConfigProperty(name = "eddi.a2a.base-url", defaultValue = "http://localhost:7070") String baseUrl,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled,
            @ConfigProperty(name = "quarkus.oidc.auth-server-url") Optional<String> oidcAuthServerUrl,
            @ConfigProperty(name = "eddi.a2a.public-token-endpoint") Optional<String> publicTokenEndpoint,
            @ConfigProperty(name = "eddi.keycloak.public.url") Optional<String> keycloakPublicUrl,
            @ConfigProperty(name = "quarkus.application.version", defaultValue = "unknown") String applicationVersion,
            BrandingService branding,
            @ConfigProperty(name = "eddi.a2a.files.inbound", defaultValue = "off") String inboundFiles) {
        this(agentStore, documentDescriptorStore, baseUrl, authEnabled, oidcAuthServerUrl, publicTokenEndpoint, keycloakPublicUrl,
                applicationVersion, () -> branding.current(BrandRequest.NONE).productName(), InboundFileMode.fromProperty(inboundFiles));
    }

    /** With the product name supplied directly — the constructor tests use. */
    AgentCardService(IAgentStore agentStore, IDocumentDescriptorStore documentDescriptorStore, String baseUrl, boolean authEnabled,
            Optional<String> oidcAuthServerUrl, Optional<String> publicTokenEndpoint, Optional<String> keycloakPublicUrl,
            String applicationVersion, Supplier<String> productName) {
        this(agentStore, documentDescriptorStore, baseUrl, authEnabled, oidcAuthServerUrl, publicTokenEndpoint, keycloakPublicUrl,
                applicationVersion, productName, InboundFileMode.OFF);
    }

    /** With the inbound file mode supplied directly. */
    AgentCardService(IAgentStore agentStore, IDocumentDescriptorStore documentDescriptorStore, String baseUrl, boolean authEnabled,
            Optional<String> oidcAuthServerUrl, Optional<String> publicTokenEndpoint, Optional<String> keycloakPublicUrl,
            String applicationVersion, Supplier<String> productName, InboundFileMode inboundFiles) {
        this.inputModes = inboundFiles == InboundFileMode.OFF
                ? INPUT_MODES
                : Stream.concat(INPUT_MODES.stream(), FILE_INPUT_MODES.stream()).toList();
        this.productName = productName;
        this.applicationVersion = isNullOrEmpty(applicationVersion) ? "unknown" : applicationVersion;
        this.agentStore = agentStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.baseUrl = baseUrl;
        this.authEnabled = authEnabled;
        this.oidcAuthServerUrl = oidcAuthServerUrl.orElse(null);
        this.publicTokenEndpoint = publicTokenEndpoint.filter(url -> !url.isBlank()).orElse(null);
        this.keycloakPublicUrl = keycloakPublicUrl.filter(url -> !url.isBlank()).orElse(null);
    }

    /** Without an application version — for tests. */
    AgentCardService(IAgentStore agentStore, IDocumentDescriptorStore documentDescriptorStore, String baseUrl, boolean authEnabled,
            Optional<String> oidcAuthServerUrl, Optional<String> publicTokenEndpoint, Optional<String> keycloakPublicUrl) {
        this(agentStore, documentDescriptorStore, baseUrl, authEnabled, oidcAuthServerUrl, publicTokenEndpoint, keycloakPublicUrl,
                "unknown", () -> ResolvedBrand.DEFAULT_PRODUCT_NAME);
    }

    /**
     * The product name to put on a card. Never fails a card: a brand that cannot be
     * read (a store outage) falls back to the EDDI name rather than dropping the
     * card.
     */
    private String product() {
        try {
            String name = productName.get();
            return isNullOrEmpty(name) ? ResolvedBrand.DEFAULT_PRODUCT_NAME : name;
        } catch (RuntimeException e) {
            LOGGER.debugf("Brand unavailable for an A2A card: %s", e.getMessage());
            return ResolvedBrand.DEFAULT_PRODUCT_NAME;
        }
    }

    /**
     * The issuer URL to advertise in an Agent Card, which is not necessarily the
     * one EDDI itself uses.
     * <p>
     * {@code quarkus.oidc.auth-server-url} is how <em>this process</em> reaches the
     * IdP: the Helm chart points it at the in-cluster Keycloak Service and the auth
     * compose profile at {@code http://keycloak:8080}. Publishing that to an
     * external peer — which the card now does anonymously — advertises a host the
     * peer cannot resolve, so discovery dead-ends and the token endpoint has to be
     * communicated out of band.
     * <p>
     * Resolution order:
     * <ol>
     * <li>{@code eddi.keycloak.public.url} grafted onto the issuer's path. Both
     * shipped authenticated deployments already set it (Helm <em>requires</em> it;
     * the SPA cannot start a login without it), so they are correct with no new
     * configuration.</li>
     * <li>{@code quarkus.oidc.auth-server-url} unchanged — which is right whenever
     * EDDI and its peers reach the IdP by the same name, the externally hosted IdP
     * case. Nothing moves for a deployment that does not opt in.</li>
     * </ol>
     * Only used to <em>derive</em> a Keycloak-shaped token endpoint; an operator
     * who needs a different one sets {@code eddi.a2a.public-token-endpoint} and
     * this is not consulted. See {@link #advertisedTokenEndpoint()}.
     *
     * @return the issuer URL, or null when OIDC is not configured at all
     */
    String publicIssuerUrl() {
        if (keycloakPublicUrl != null && oidcAuthServerUrl != null) {
            try {
                var issuer = URI.create(oidcAuthServerUrl);
                var publicOrigin = URI.create(stripTrailingSlash(keycloakPublicUrl));
                // Only the origin is taken from the public URL; the realm path stays
                // whatever EDDI is actually configured against, so the two cannot drift.
                var grafted = new URI(publicOrigin.getScheme(), publicOrigin.getAuthority(),
                        issuer.getPath(), null, null);
                return stripTrailingSlash(grafted.toString());
            } catch (Exception e) {
                // A malformed URL must not cost the peer its card — the card is still
                // correct and useful without an authentication block it cannot trust.
                LOGGER.warnf("Could not derive a public issuer URL from '%s' and '%s': %s",
                        sanitize(keycloakPublicUrl), sanitize(oidcAuthServerUrl), e.getMessage());
            }
        }
        return oidcAuthServerUrl == null ? null : stripTrailingSlash(oidcAuthServerUrl);
    }

    /**
     * The token endpoint an Agent Card advertises.
     * <p>
     * {@code eddi.a2a.public-token-endpoint} is taken verbatim when set — the
     * endpoint, not the issuer, because the path is the part that is
     * provider-specific. Otherwise the endpoint is derived from
     * {@link #publicIssuerUrl()} plus Keycloak's
     * {@code /protocol/openid-connect/token}, <b>which assumes Keycloak</b>: it is
     * what every shipped authenticated deployment runs, and it keeps those correct
     * with no configuration at all. An operator on any other IdP sets the property.
     * <p>
     * OIDC discovery ({@code <issuer>/.well-known/openid-configuration}) would
     * remove the assumption rather than document it, and is the right follow-up. It
     * is not done here because it turns card rendering into an outbound HTTP call —
     * needing {@code OutboundHttp}, a cache and a failure policy — on a path that
     * is now anonymous.
     *
     * @return the token endpoint, or null when OIDC is not configured at all
     */
    String advertisedTokenEndpoint() {
        if (publicTokenEndpoint != null) {
            return publicTokenEndpoint;
        }
        String issuer = publicIssuerUrl();
        return issuer == null ? null : issuer + "/protocol/openid-connect/token";
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * Generate an AgentCard for a specific agent.
     *
     * @param agentId
     *            the agent's ID
     *
     * @return the AgentCard, or null if the agent doesn't exist or isn't
     *         A2A-enabled
     */
    public AgentCard getAgentCard(String agentId) {
        try {
            var resourceId = agentStore.getCurrentResourceId(agentId);
            if (resourceId == null) {
                return null;
            }
            AgentConfiguration config = agentStore.read(agentId, resourceId.getVersion());
            if (config == null || !config.isA2aEnabled()) {
                return null;
            }

            return buildAgentCard(agentId, config, resourceId.getVersion());
        } catch (Exception e) {
            // Sanitized: the id is the path parameter of an anonymous endpoint, and a raw
            // CR/LF in it forged log lines.
            LOGGER.warnf("Failed to build Agent Card for agentId=%s: %s", sanitize(agentId), e.getMessage());
            return null;
        }
    }

    /**
     * The Agent Card served at {@code /.well-known/agent.json} — that of the first
     * A2A-enabled agent an anonymous caller may use.
     * <p>
     * Stops at the first match rather than reusing {@link #listA2AAgents()} and
     * taking element zero. That shortcut built a card for every A2A-enabled agent —
     * {@code getCurrentResourceId} + {@code read} + {@code readDescriptor} apiece —
     * and threw all but one away. It was merely wasteful while the endpoint
     * required a token; it is an amplification vector now that the endpoint is
     * anonymous, since one unauthenticated GET would fan out across up to
     * {@value #MAX_AGENT_DESCRIPTORS} candidates.
     *
     * @param anonymousMayUse
     *            whether an anonymous caller may use the agent with this id. Must
     *            not depend on who is asking: the choice is cached for every caller
     * @return the default AgentCard, or null when there is no such agent
     */
    public AgentCard getDefaultAgentCard(Predicate<String> anonymousMayUse) {
        RosterEntry chosen = defaultEntry(anonymousMayUse);
        if (chosen != null && !anonymousMayUse.test(chosen.agentId())) {
            // No longer published since the scan: choose again rather than serve it for
            // the rest of the window.
            rosterCache.invalidate(Boolean.TRUE);
            chosen = defaultEntry(anonymousMayUse);
        }
        return chosen == null ? null : chosen.card();
    }

    private RosterEntry defaultEntry(Predicate<String> anonymousMayUse) {
        List<RosterEntry> entries = rosterCache.get(Boolean.TRUE, stopAtFirst -> List.copyOf(collectA2AAgents(true, anonymousMayUse)));
        return entries.isEmpty() ? null : entries.getFirst();
    }

    /**
     * List the Agent Cards of the A2A-enabled agents this caller may use. The cards
     * come from the shared cache; {@code mayUse} is asked on every call.
     *
     * @param mayUse
     *            whether the caller may use the agent with this id
     * @return list of AgentCards (may be empty)
     */
    public List<AgentCard> listA2AAgents(Predicate<String> mayUse) {
        return rosterCache.get(Boolean.FALSE, stopAtFirst -> List.copyOf(collectA2AAgents(false, agentId -> true))).stream()
                .filter(entry -> mayUse.test(entry.agentId())).map(RosterEntry::card).toList();
    }

    /** Drops the cached roster scans — for tests, and after a bulk change. */
    void invalidateRoster() {
        rosterCache.invalidateAll();
    }

    /**
     * @param stopAtFirst
     *            return as soon as one A2A-enabled agent has been found, instead of
     *            building a card for every candidate
     * @param admitted
     *            agents to consider, decided by id before a card is built. Cached
     *            with the result, so it must not depend on the caller
     */
    private List<RosterEntry> collectA2AAgents(boolean stopAtFirst, Predicate<String> admitted) {
        List<RosterEntry> cards = new ArrayList<>();
        try {
            // Unrestricted deliberately: the result is cached and served to every caller,
            // so a caller's scope must not shape it. Who may see a card is decided by the
            // predicates the public methods take.
            List<DocumentDescriptor> descriptors = documentDescriptorStore.readDescriptors("ai.labs.agent", "", 0,
                    MAX_AGENT_DESCRIPTORS, false);
            if (descriptors == null) {
                return cards;
            }

            for (DocumentDescriptor descriptor : descriptors) {
                URI resourceUri = descriptor.getResource();
                if (resourceUri == null) {
                    continue;
                }
                String path = resourceUri.getPath();
                if (isNullOrEmpty(path)) {
                    continue;
                }
                // URI format: eddi://ai.labs.agent/agentstore/agents/{agentId}?version=N
                String[] segments = path.split("/");
                if (segments.length < 2) {
                    continue;
                }
                String agentId = segments[segments.length - 1];

                AgentCard card = admitted.test(agentId) ? getAgentCard(agentId) : null;
                if (card != null) {
                    cards.add(new RosterEntry(agentId, card));
                    if (stopAtFirst) {
                        return cards;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Failed to list A2A agents: %s", e.getMessage());
        }
        return cards;
    }

    /**
     * The agent's human name, as its descriptor records it.
     * <p>
     * A2A Agent Cards are how other systems discover what an agent <em>is</em>, and
     * every card announced "EDDI Agent 6a1f…" — the raw id, for every agent. The
     * name an operator gave the agent lives on its {@link DocumentDescriptor}, not
     * on {@link AgentConfiguration}, which is why it was never reached for. Falls
     * back to the old form when the descriptor is missing or unnamed, so a card is
     * still served rather than dropped.
     */
    private String agentDisplayName(String agentId, Integer version, String product) {
        try {
            DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(agentId, version);
            if (descriptor != null && !isNullOrEmpty(descriptor.getName())) {
                return descriptor.getName();
            }
        } catch (Exception e) {
            LOGGER.debugf("No descriptor name for A2A agent %s: %s", sanitize(agentId), e.getMessage());
        }
        return product + " Agent " + agentId;
    }

    /**
     * Builds the card. One document serves both protocol versions: the 1.0 fields
     * ({@code supportedInterfaces}, {@code securitySchemes} in the 1.0 shape,
     * {@code securityRequirements}) and the 0.3 connection fields ({@code url},
     * {@code protocolVersion}, {@code preferredTransport}), which a 1.0 client
     * ignores. Both interfaces name the same URL: the JSON-RPC endpoint tells the
     * dialects apart by method name.
     */
    AgentCard buildAgentCard(String agentId, AgentConfiguration config, Integer version) {
        String product = product();
        String name = agentDisplayName(agentId, version, product);

        String description = !isNullOrEmpty(config.getDescription()) ? config.getDescription() : product + " conversational AI agent";

        String agentUrl = baseUrl + "/a2a/agents/" + agentId;

        // Build skills. A2A 1.0 requires every skill to carry tags.
        List<AgentSkill> skills = new ArrayList<>();
        if (config.getA2aSkills() != null && !config.getA2aSkills().isEmpty()) {
            for (String skillName : config.getA2aSkills()) {
                String skillId = skillName.toLowerCase().replace(' ', '-');
                skills.add(new AgentSkill(skillId, skillName, "Skill: " + skillName, List.of(skillId), null));
            }
        } else {
            // Default skill
            skills.add(new AgentSkill("chat", "Conversational AI", "General conversational AI agent powered by " + product, List.of("chat", "ai"),
                    null));
        }

        var capabilities = new AgentCapabilities(true, false, false);
        var interfaces = List.of(new AgentInterface(agentUrl, A2AModels.TRANSPORT_JSONRPC, A2AModels.PROTOCOL_VERSION),
                new AgentInterface(agentUrl, A2AModels.TRANSPORT_JSONRPC, A2AModels.LEGACY_PROTOCOL_VERSION));

        // Security is declared only when the JSON-RPC endpoint actually asks for it.
        AgentAuthentication authentication = null;
        Map<String, Object> securitySchemes = null;
        List<Map<String, Object>> securityRequirements = null;
        if (authEnabled) {
            String tokenEndpoint = advertisedTokenEndpoint();
            authentication = new AgentAuthentication(List.of("Bearer"), tokenEndpoint);
            securitySchemes = new LinkedHashMap<>();
            Map<String, Object> bearer = new LinkedHashMap<>();
            bearer.put("scheme", "Bearer");
            bearer.put("bearerFormat", "JWT");
            bearer.put("description", tokenEndpoint == null
                    ? "An OIDC access token for this " + product + " deployment"
                    : "An OIDC access token for this " + product + " deployment, issued by " + tokenEndpoint);
            securitySchemes.put(BEARER_SCHEME, Map.of("httpAuthSecurityScheme", bearer));
            String issuer = publicTokenEndpoint == null ? publicIssuerUrl() : null;
            if (issuer != null) {
                securitySchemes.put(OIDC_SCHEME,
                        Map.of("openIdConnectSecurityScheme", Map.of("openIdConnectUrl", issuer + "/.well-known/openid-configuration")));
            }
            securityRequirements = List.of(Map.of("schemes", Map.of(BEARER_SCHEME, Map.of("list", List.of()))));
        }

        return new AgentCard(name, description, agentUrl, A2AModels.LEGACY_CARD_PROTOCOL_VERSION, A2AModels.TRANSPORT_JSONRPC, interfaces,
                new AgentProvider(product, baseUrl), applicationVersion, capabilities, securitySchemes, securityRequirements, inputModes,
                OUTPUT_MODES, skills, authentication);
    }
}
