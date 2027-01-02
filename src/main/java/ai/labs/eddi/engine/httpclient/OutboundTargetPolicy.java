/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.httpclient;

import ai.labs.eddi.engine.security.SelfUrlResolver;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The one answer to "may this deployment open a connection to that address?"
 * for every outbound target that comes from <em>configuration</em> rather than
 * from the model: LLM provider base URLs, embedding endpoints, vector-store
 * hosts, OpenAPI spec locations and the setup wizard's {@code llmBaseUrl}.
 * <p>
 * It applies {@code eddi.security.ssrf-protection.enabled} much as
 * {@code ApiCallExecutor} applies it to httpcalls, with one difference: the
 * self-URL exception below is this class's alone. An httpcall to EDDI's own
 * address is refused with protection on unless that host is on
 * {@value #ALLOWED_HOSTS_KEY}.
 * <ul>
 * <li>The cloud instance-metadata service is refused <b>always</b>
 * ({@link UrlValidationUtils#rejectCloudMetadataTarget}) — it hands out the
 * instance's cloud credentials and nobody configures it as an API.</li>
 * <li>With the flag <b>on</b>, the target is run through the full
 * {@link UrlValidationUtils#validateUrl} policy — http(s) only, and no
 * loopback, private, link-local or otherwise internal address — with two escape
 * hatches. A host on {@value #ALLOWED_HOSTS_KEY}, the same operator allow-list
 * httpcalls honour, skips the private-address check (never the metadata check).
 * And a URL on this deployment's own origin ({@link SelfUrlResolver}, i.e.
 * {@code eddi.self.base-url} or the derived loopback address) is allowed,
 * because it is set by the operator and an agent that talks to EDDI's own
 * {@code /v1} API is a supported arrangement.</li>
 * <li>With the flag <b>off</b> (the shipped default), private and loopback
 * targets stay reachable: a local Ollama, an in-cluster pgvector, an internal
 * OpenAPI spec.</li>
 * </ul>
 * Before this class existed the flag governed httpcalls, MCP and A2A targets
 * only, and every other configured endpoint — a model {@code baseUrl}, a
 * pgvector {@code host}, a spec URL — was checked against the metadata service
 * alone, protection on or off. An editor who could save an LLM config could
 * therefore point it at any internal host whatever the operator had switched
 * on.
 * <p>
 * Beans that are also constructed directly in tests field-inject this and fall
 * back to {@link #permissive()} when the field is null — see
 * {@link #orPermissive(OutboundTargetPolicy)}.
 *
 * @since 6.6.0
 */
@ApplicationScoped
public class OutboundTargetPolicy {

    /** The switch, shared with the httpcalls, MCP and A2A paths. */
    public static final String CONFIG_KEY = "eddi.security.ssrf-protection.enabled";

    /**
     * Operator allow-list of internal hosts, shared with httpcalls
     * ({@code ApiCallExecutor} parses it the same way) and with MCP servers and A2A
     * peers (which match through {@link #isAllowListed(String)}): comma-separated
     * {@code host} or {@code host:port}, case-insensitive, no wildcards; a bare
     * host matches any port.
     */
    public static final String ALLOWED_HOSTS_KEY = "eddi.security.ssrf-protection.allowed-hosts";

    private static final OutboundTargetPolicy PERMISSIVE = new OutboundTargetPolicy(false, null, InetAddress::getAllByName);

    private final boolean ssrfProtectionEnabled;
    private final SelfUrlResolver selfUrlResolver;
    private final UrlValidationUtils.HostResolver hostResolver;
    private final Set<String> allowedHosts;

    @Inject
    public OutboundTargetPolicy(@ConfigProperty(name = CONFIG_KEY, defaultValue = "false") boolean ssrfProtectionEnabled,
            @ConfigProperty(name = ALLOWED_HOSTS_KEY) Optional<String> allowedHosts, SelfUrlResolver selfUrlResolver) {
        this(ssrfProtectionEnabled, selfUrlResolver, InetAddress::getAllByName, parseAllowedHosts(allowedHosts.orElse("")));
    }

    /**
     * For tests: an injectable resolver so a private or public answer can be
     * simulated without DNS, and a {@code null} self resolver for "no self origin".
     */
    public OutboundTargetPolicy(boolean ssrfProtectionEnabled, SelfUrlResolver selfUrlResolver, UrlValidationUtils.HostResolver hostResolver) {
        this(ssrfProtectionEnabled, selfUrlResolver, hostResolver, Set.of());
    }

    /**
     * As above, with an allow-list as {@value #ALLOWED_HOSTS_KEY} would hold it.
     */
    public OutboundTargetPolicy(boolean ssrfProtectionEnabled, SelfUrlResolver selfUrlResolver, UrlValidationUtils.HostResolver hostResolver,
            Set<String> allowedHosts) {
        this.ssrfProtectionEnabled = ssrfProtectionEnabled;
        this.selfUrlResolver = selfUrlResolver;
        this.hostResolver = hostResolver;
        this.allowedHosts = Set.copyOf(allowedHosts);
    }

    /**
     * The policy with protection <b>off</b>: metadata check only. What a bean
     * constructed outside CDI (tests) gets, and the behaviour of every covered path
     * before this class existed.
     */
    public static OutboundTargetPolicy permissive() {
        return PERMISSIVE;
    }

    /** {@code policy}, or {@link #permissive()} when it was never injected. */
    public static OutboundTargetPolicy orPermissive(OutboundTargetPolicy policy) {
        return policy != null ? policy : PERMISSIVE;
    }

    /** Whether {@value #CONFIG_KEY} is on. */
    public boolean isEnabled() {
        return ssrfProtectionEnabled;
    }

    /**
     * Refuses {@code url} when it targets the metadata service (always), or, with
     * protection on, when it is not an http(s) URL on a public address — unless its
     * host is allow-listed or it is on this deployment's own origin.
     *
     * @throws IllegalArgumentException
     *             naming the reason; the message says which rule refused it
     */
    public void validateUrl(String url) {
        UrlValidationUtils.rejectCloudMetadataTarget(url, hostResolver);
        if (!ssrfProtectionEnabled || isSelf(url) || isAllowListed(url)) {
            return;
        }
        UrlValidationUtils.validateUrl(url, hostResolver);
    }

    /**
     * {@link #validateUrl(String)} held to the protected rule whatever the switch
     * says: refuses {@code url} unless it is an http(s) URL on a public address,
     * allow-listed, or on this deployment's own origin.
     * <p>
     * For a URL that neither the editor nor the operator chose — a {@code $ref}
     * inside a downloaded OpenAPI document names whatever host its publisher wrote.
     * swagger-parser's resolver refused private and local addresses for those
     * whatever the deployment's flag; the stricter rule keeps that for the
     * documents EDDI now fetches itself.
     *
     * @throws IllegalArgumentException
     *             naming the reason
     */
    public void validatePublisherChosenUrl(String url) {
        UrlValidationUtils.rejectCloudMetadataTarget(url, hostResolver);
        if (isSelf(url) || isAllowListed(url)) {
            return;
        }
        UrlValidationUtils.validateUrl(url, hostResolver);
    }

    /**
     * {@link #validateUrl(String)} for a bare {@code host} or {@code host:port} — a
     * pgvector, Qdrant or MongoDB address that is opened as a raw TCP connection
     * rather than fetched as a URL. Wrapped in an {@code http://} URL for the
     * metadata check; with protection on the host must resolve, and to no private
     * address, unless it (or its {@code host:port}) is allow-listed. There is no
     * self escape hatch here: EDDI's own listener is an HTTP endpoint, never a
     * database.
     *
     * @throws IllegalArgumentException
     *             when the host is unusable, is the metadata service, or (flag on)
     *             is or resolves to a private address
     */
    public void validateHost(String host) {
        String bare = bareHost(host);
        if (bare == null) {
            return;
        }
        requireOneHost(bare);
        UrlValidationUtils.rejectCloudMetadataTarget("http://" + bracketed(bare) + "/", hostResolver);
        if (!ssrfProtectionEnabled || isAllowListedHost(bare, portOf(host))) {
            return;
        }
        if (isPrivateHost(bare)) {
            throw new IllegalArgumentException("Host resolves to a private/internal address, which " + CONFIG_KEY + "=true refuses: " + bare);
        }
    }

    /**
     * {@link #validateHost(String)} for a client that takes its addresses from
     * here: the name is looked up once, every address of the answer is held to the
     * rule, and exactly those addresses are returned. A client that connects to
     * what this returns therefore cannot reach an address that was not judged,
     * whatever a second lookup of the same name would answer.
     *
     * @return the addresses of {@code host}, all of them permitted
     * @throws UnknownHostException
     *             when the name does not resolve
     * @throws IllegalArgumentException
     *             when the name, or any one of its addresses, is the metadata
     *             service or (flag on, not allow-listed) a private address
     */
    public List<InetAddress> resolveValidatedHost(String host) throws UnknownHostException {
        return resolveValidatedHost(host, List.of(portOf(host)));
    }

    /**
     * {@link #resolveValidatedHost(String)} for a client that dials several ports
     * of one host: still one lookup, and the one answer is held to the rule for
     * every port. A private address is permitted only when the host, or each of
     * these ports of it, is allow-listed.
     *
     * @param host
     *            the host; a port in it is ignored
     * @param ports
     *            the ports the client dials; empty when none is known, and then
     *            only an allowance for the whole host counts
     */
    public List<InetAddress> resolveValidatedHost(String host, Collection<Integer> ports) throws UnknownHostException {
        String bare = bareHost(host);
        if (bare == null) {
            throw new UnknownHostException("no host");
        }
        requireOneHost(bare);
        InetAddress[] resolved = hostResolver.resolveAll(bare);
        // The metadata rule, by name and for each address of this one answer.
        UrlValidationUtils.rejectCloudMetadataTarget("http://" + bracketed(bare) + "/", name -> resolved);
        boolean allowListed = ports.isEmpty() ? isAllowListedHost(bare, -1) : ports.stream().allMatch(port -> isAllowListedHost(bare, port));
        if (ssrfProtectionEnabled && !allowListed) {
            boolean refused = UrlValidationUtils.isBlockedHostname(bare.toLowerCase(Locale.ROOT));
            for (InetAddress address : resolved) {
                refused |= UrlValidationUtils.isPrivateAddress(address);
            }
            if (refused) {
                throw new IllegalArgumentException("Host resolves to a private/internal address, which " + CONFIG_KEY + "=true refuses: " + bare);
            }
        }
        return List.of(resolved);
    }

    /**
     * Whether {@code host} is, or resolves to, an address
     * {@link UrlValidationUtils#isPrivateAddress} refuses. An unresolvable host
     * answers {@code true}: with protection on, "cannot tell" is a refusal, as it
     * is for a URL.
     */
    public boolean isPrivateHost(String host) {
        String bare = bareHost(host);
        if (bare == null) {
            return true;
        }
        if (UrlValidationUtils.isBlockedHostname(bare.toLowerCase(Locale.ROOT))) {
            return true;
        }
        try {
            for (InetAddress address : hostResolver.resolveAll(bare)) {
                if (UrlValidationUtils.isPrivateAddress(address)) {
                    return true;
                }
            }
            return false;
        } catch (UnknownHostException e) {
            return true;
        }
    }

    /**
     * {@value #ALLOWED_HOSTS_KEY}, parsed as {@code ApiCallExecutor} parses it:
     * trimmed, lower-cased, empty entries dropped.
     */
    public static Set<String> parseAllowedHosts(String raw) {
        Set<String> hosts = new HashSet<>();
        if (raw == null) {
            return hosts;
        }
        for (String entry : raw.split(",")) {
            String trimmed = entry.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return hosts;
    }

    /**
     * Whether the URL's host, or {@code host:port} (a URL without a port uses its
     * scheme's default, so {@code host:443} matches {@code https://host}), is on
     * the allow-list. An unparseable URL, or one without a host, is not.
     * <p>
     * Public for the MCP and A2A clients ({@code McpToolProviderManager},
     * {@code A2AToolProviderManager}). They apply the httpcalls rule rather than
     * {@link #validateUrl(String)}: a listed target skips the private-address
     * check, never the scheme or the cloud-metadata check, and there is no self
     * exception. One match, so an entry means the same on every path.
     */
    public boolean isAllowListed(String url) {
        if (url == null || allowedHosts.isEmpty()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (uri.getHost() == null) {
            return false;
        }
        int port = uri.getPort() >= 0
                ? uri.getPort()
                : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
        return isAllowListedHost(bareHost(uri.getHost()), port);
    }

    private boolean isAllowListedHost(String bare, int port) {
        if (bare == null || allowedHosts.isEmpty()) {
            return false;
        }
        String host = bare.toLowerCase(Locale.ROOT);
        return allowedHosts.contains(host) || (port >= 0 && allowedHosts.contains(host + ":" + port));
    }

    /** The port in a {@code host:port} or {@code [v6]:port} value, else -1. */
    static int portOf(String host) {
        if (host == null) {
            return -1;
        }
        String trimmed = host.trim();
        int colon = trimmed.lastIndexOf(':');
        boolean hasPort = colon > 0 && (trimmed.startsWith("[") ? trimmed.charAt(colon - 1) == ']' : colon == trimmed.indexOf(':'));
        if (!hasPort) {
            return -1;
        }
        try {
            return Integer.parseInt(trimmed.substring(colon + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private boolean isSelf(String url) {
        if (selfUrlResolver == null) {
            return false;
        }
        try {
            return selfUrlResolver.isSelf(URI.create(url.trim()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * {@code host}, trimmed, without a {@code :port} suffix and without IPv6
     * brackets; {@code null} when blank. A bare IPv6 literal ({@code ::1}) is told
     * from {@code host:port} by the number of colons.
     */
    static String bareHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String trimmed = host.trim();
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            return close > 1 ? trimmed.substring(1, close) : null;
        }
        int firstColon = trimmed.indexOf(':');
        if (firstColon >= 0 && firstColon == trimmed.lastIndexOf(':')) {
            return trimmed.substring(0, firstColon);
        }
        return trimmed;
    }

    /**
     * The metadata check wraps the host in a URL. A host such as
     * {@code 8.8.8.8?x.example.com} would be judged there as {@code 8.8.8.8}, while
     * the client looks up the whole text.
     */
    private static void requireOneHost(String bare) {
        String read;
        try {
            read = new URI("http://" + bracketed(bare) + "/").getHost();
        } catch (URISyntaxException e) {
            read = null;
        }
        // An unreadable host (null) is refused by the metadata check, with its reason.
        if (read != null && !read.equalsIgnoreCase(bracketed(bare))) {
            throw new IllegalArgumentException("The host is not a plain host name or IP address");
        }
    }

    private static String bracketed(String bare) {
        return bare.indexOf(':') >= 0 ? "[" + bare + "]" : bare;
    }

    /** For tests and diagnostics: the self origin this policy exempts, if any. */
    Optional<String> selfOrigin() {
        return selfUrlResolver == null ? Optional.empty() : Optional.ofNullable(selfUrlResolver.origin());
    }
}
