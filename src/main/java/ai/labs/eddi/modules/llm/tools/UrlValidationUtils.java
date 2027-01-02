/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * URL validation utilities to prevent SSRF (Server-Side Request Forgery)
 * attacks. Validates that URLs use allowed schemes and do not target
 * private/internal networks.
 * <p>
 * Covers: RFC 1918 (IPv4 private), RFC 4193 (IPv6 ULA), RFC 6598 (CGNAT),
 * IPv4-mapped IPv6, link-local, loopback, multicast, unspecified, and cloud
 * metadata endpoints.
 */
public final class UrlValidationUtils {

    private UrlValidationUtils() {
        // Utility class
    }

    /**
     * Functional interface for hostname resolution. Allows mocking in tests to
     * simulate DNS rebinding scenarios.
     */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    /** Default resolver delegating to the JDK. */
    private static final HostResolver DEFAULT_RESOLVER = InetAddress::getAllByName;

    /**
     * Validates that the given URL is safe for server-side fetching. Checks: 1. URL
     * is syntactically valid 2. Scheme is http or https only 3. Hostname does not
     * resolve to a private/loopback/link-local address
     *
     * @param url
     *            the URL to validate
     * @throws IllegalArgumentException
     *             if the URL is invalid or targets a private address
     */
    public static void validateUrl(String url) {
        validateUrl(url, DEFAULT_RESOLVER);
    }

    /**
     * Validates URL safety using a custom host resolver. Returns the resolved
     * addresses for callers that wish to implement socket-level IP pinning.
     * <p>
     * <b>Note:</b> no HTTP client EDDI uses can be handed these addresses — the JDK
     * {@code HttpClient} and the Vert.x client both resolve the host again to
     * connect. The two lookups normally agree because both read the JVM's positive
     * DNS cache; a rebinding name aims for the instant that cache entry expires
     * between them. What closes the gap is per path: the Vert.x httpcalls client
     * checks the address it actually connected to before sending
     * ({@code HttpClientModule.refusingConnectedPeers}); {@code OutboundHttp}
     * repeats the check once the response headers are in and discards the response
     * of a target that has turned private; MCP transports check the URL again on
     * every request. See {@code docs/security.md} "DNS rebinding".
     *
     * @param url
     *            the URL to validate
     * @param resolver
     *            the host resolver to use (injectable for testing)
     * @return the resolved InetAddresses (for optional pinning by callers)
     * @throws IllegalArgumentException
     *             if the URL is invalid or targets a private address
     */
    public static InetAddress[] validateUrl(String url, HostResolver resolver) {
        URI uri = validateUrlSyntax(url);
        String host = uri.getHost();

        // 3. Block known internal hostnames
        String lowerHost = host.toLowerCase();
        if (isBlockedHostname(lowerHost)) {
            throw new IllegalArgumentException("Access to internal/local addresses is not allowed: " + host);
        }

        // 4. Resolve hostname and check if it's a private IP
        try {
            InetAddress[] addresses = resolver.resolveAll(host);
            for (InetAddress addr : addresses) {
                if (isPrivateAddress(addr)) {
                    throw new UnreachableTargetException("URL resolves to a private/internal address which is not allowed: " + host);
                }
            }
            return addresses;
        } catch (UnknownHostException e) {
            throw new UnreachableTargetException("Cannot resolve hostname: " + host);
        }
    }

    /**
     * The syntactic half of {@link #validateUrl(String)} on its own: non-blank,
     * parseable, an {@code http} or {@code https} scheme, and a host — and no
     * address check whatsoever.
     * <p>
     * For a target that a rule <em>stricter</em> than the SSRF check has already
     * approved: an operator-maintained allowlist of exact origins may legitimately
     * name a host on a private network (an on-premises identity provider), which
     * the address check would refuse. Nothing user- or config-controlled may use
     * this without such a rule in front of it.
     *
     * @return the parsed URI
     * @throws IllegalArgumentException
     *             if the URL is blank, malformed, not http(s), or has no host
     */
    public static URI validateUrlSyntax(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("URL must not be null or empty");
        }

        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid URL syntax: " + e.getMessage());
        }

        // 1. Scheme check
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Only http and https URLs are allowed. Got: " + (scheme != null ? scheme : "<no scheme>"));
        }

        // 2. Host check
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL must have a valid hostname");
        }
        return uri;
    }

    /**
     * An endpoint that is handed to a client which parses it by its own rules:
     * http(s), a host, and optionally a port and a path — no user info, query or
     * fragment.
     * <p>
     * The address checks read a URL with {@link URI}. Other parsers end the host
     * elsewhere: for {@code http://8.8.8.8#x.example.com} {@code URI} reads
     * {@code 8.8.8.8}, while Apache HttpClient's {@code HttpHost.create} and
     * Reactor Netty (the Azure SDK) look up the whole
     * {@code 8.8.8.8#x.example.com}. Without those parts every parser sees one
     * host; give a client the returned URI's parts, or its text, never the original
     * string.
     *
     * @throws IllegalArgumentException
     *             otherwise; the message does not quote the URL, which may carry a
     *             credential
     */
    public static URI requirePlainEndpoint(String url) {
        URI uri = validateUrlSyntax(url == null ? null : url.strip());
        if (uri.getRawAuthority().indexOf('@') >= 0 || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("The URL must hold only a scheme, host, port and path: no user name or password, query or fragment");
        }
        return uri;
    }

    /**
     * Checks whether the hostname is a known internal/local hostname that should be
     * blocked.
     */
    public static boolean isBlockedHostname(String host) {
        return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1") || host.endsWith(".local")
                || host.endsWith(".internal") || host.equals("metadata.google.internal") || host.equals("169.254.169.254"); // Cloud metadata endpoint
    }

    /**
     * Hostnames and literal addresses of cloud instance-metadata services: AWS,
     * Azure, GCP and OpenStack share 169.254.169.254; AWS also serves IPv6
     * fd00:ec2::254, and EKS Pod Identity credentials on fd00:ec2::23; GCP serves
     * IPv6-only instances on fd20:ce::254; Alibaba uses 100.100.100.200; Azure's
     * WireServer sits on 168.63.129.16; Oracle Cloud (OCI) serves 192.0.0.192; GCP
     * names its own; Oracle also serves fd00:c1::a9fe:a9fe and Scaleway
     * fd00:42::42. All of fd00:ec2::/32 is refused, see
     * {@link #isMetadataIPv6(byte[])}.
     */
    private static final Set<String> METADATA_HOSTS = Set.of("169.254.169.254", "fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254",
            "fd00:c1::a9fe:a9fe", "fd00:42::42", "100.100.100.200", "168.63.129.16", "192.0.0.192", "metadata.google.internal", "metadata.goog");

    /**
     * The IPv6 metadata addresses outside AWS's prefix, compared as bytes so that
     * every spelling of one matches: fd20:ce::254 (Compute Engine, IPv6-only
     * instances; Google's "View and query VM metadata" page), fd00:c1::a9fe:a9fe
     * (Oracle) and fd00:42::42 (Scaleway), the last two as cloud-init uses them.
     * Exact addresses: this refusal also runs with SSRF protection off, where the
     * rest of the unique-local range stays reachable.
     */
    private static final List<byte[]> IPV6_METADATA = List.of(
            new byte[]{(byte) 0xfd, 0x20, 0x00, (byte) 0xce, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54},
            new byte[]{(byte) 0xfd, 0x00, 0x00, (byte) 0xc1, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xa9, (byte) 0xfe, (byte) 0xa9, (byte) 0xfe},
            new byte[]{(byte) 0xfd, 0x00, 0x00, 0x42, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x00, 0x42});

    /**
     * AWS's instance services — metadata on ::254, EKS Pod Identity credentials on
     * ::23, DNS, time — share fd00:ec2::/32. It is refused whole, so that a service
     * AWS adds there does not have to be listed first.
     */
    private static boolean isMetadataIPv6(byte[] bytes) {
        if ((bytes[0] & 0xFF) == 0xfd && bytes[1] == 0x00 && bytes[2] == 0x0e && (bytes[3] & 0xFF) == 0xc2) {
            return true;
        }
        for (byte[] metadata : IPV6_METADATA) {
            if (Arrays.equals(bytes, metadata)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuse a URL that targets a cloud instance-metadata service — always,
     * independent of {@code eddi.security.ssrf-protection.enabled}.
     * <p>
     * That setting is opt-in because configured httpcalls, MCP servers and A2A
     * peers legitimately reach private and loopback hosts. The metadata service is
     * not one of those: it hands out the instance's cloud credentials, nobody
     * configures it as an API, and one templated URL on a cloud VM is enough to
     * reach it. So it is blocked on every outbound path, protection on or off. The
     * whole link-local range (169.254.0.0/16, fe80::/10) goes with it: nothing
     * addressed there is a real API, and it is where the metadata service lives.
     * <p>
     * <b>Fails closed on a host it cannot read.</b> An unparseable URL, or an
     * {@code http(s)} URL whose {@link URI#getHost()} is null or blank, is refused.
     * {@code java.net.URI} reads a registry-style authority — an underscore
     * ({@code x_y.attacker.com}), a percent-encoded host, an IP literal with a
     * trailing dot ({@code 169.254.169.254.}) — as having no host, while the Vert.x
     * httpcalls client parses the same string with {@code java.net.URL}, gets a
     * host, resolves it and connects. Returning quietly on a null host let any such
     * name with an A record of {@code 169.254.169.254} through the one check that
     * path applies (security review 2026-10-17, H2). For the same reason the host
     * {@code java.net.URL} reads is checked too when it differs.
     * <p>
     * Deliberately lenient about everything else: a URL with another scheme is left
     * to the caller's own checks, and an unresolvable host to the request itself.
     * This checks one URL; with protection off redirects are still followed, so the
     * httpcalls client applies it to every redirect hop as well
     * ({@code HttpClientModule.refusingMetadataHops}).
     *
     * @throws IllegalArgumentException
     *             when the host is, or resolves to, a metadata/link-local address,
     *             or cannot be read from the URL
     */
    public static void rejectCloudMetadataTarget(String url) {
        rejectCloudMetadataTarget(url, DEFAULT_RESOLVER);
    }

    /**
     * {@link #rejectCloudMetadataTarget(String)} with an injectable resolver.
     */
    public static void rejectCloudMetadataTarget(String url, HostResolver resolver) {
        if (url == null || url.isBlank()) {
            return;
        }
        String trimmed = url.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw unreadableHostRefusal();
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            return;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw unreadableHostRefusal();
        }
        rejectMetadataHost(host, resolver);
        String clientHost = javaNetUrlHost(trimmed);
        if (clientHost != null && !clientHost.isBlank() && !clientHost.equalsIgnoreCase(host)) {
            rejectMetadataHost(clientHost, resolver);
        }
    }

    /**
     * The host {@code java.net.URL} — the parser Vert.x's {@code ClientUri} uses —
     * reads from {@code url}, or {@code null} when it cannot parse it.
     */
    @SuppressWarnings("deprecation") // the deprecated constructor IS the parser the client uses
    private static String javaNetUrlHost(String url) {
        try {
            return new URL(url).getHost();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    /**
     * The URL itself is left out of the message: it is routinely templated, and a
     * templated URL can carry a credential.
     */
    private static IllegalArgumentException unreadableHostRefusal() {
        return new IllegalArgumentException("URL refused: its host cannot be read as a standard host name or IP address (an underscore, a "
                + "percent-encoded character or a trailing dot after an IP literal), so it cannot be checked against the cloud "
                + "instance-metadata block. Use a standard host name.");
    }

    private static void rejectMetadataHost(String host, HostResolver resolver) {
        String bareHost = host;
        if (bareHost.startsWith("[") && bareHost.endsWith("]")) {
            bareHost = bareHost.substring(1, bareHost.length() - 1);
        }
        int zone = bareHost.indexOf('%');
        if (zone > 0 && bareHost.indexOf(':') >= 0) {
            // A zone says nothing about the address, and an unknown one stops the parse.
            bareHost = bareHost.substring(0, zone);
        }
        // For the name list only. The lookup below takes the name as written, as the
        // client does: without its trailing dot a name can match a DNS search domain
        // and resolve to another address.
        String listed = bareHost.toLowerCase(Locale.ROOT);
        if (listed.endsWith(".")) {
            listed = listed.substring(0, listed.length() - 1);
        }
        if (METADATA_HOSTS.contains(listed)) {
            throw metadataRefusal(host);
        }
        try {
            // An IP literal is checked as written, without the resolver: parsing a
            // literal needs no DNS, and a resolver that cannot answer must not let
            // 169.254.170.2 (the ECS credentials endpoint) through.
            InetAddress[] addresses = isIpLiteral(bareHost) ? new InetAddress[]{InetAddress.getByName(bareHost)} : resolver.resolveAll(bareHost);
            for (InetAddress address : addresses) {
                if (isMetadataAddress(address)) {
                    throw metadataRefusal(host);
                }
            }
        } catch (UnknownHostException e) {
            // Unresolvable: the request itself fails, nothing to protect against here.
        }
    }

    /**
     * Link-local (which contains 169.254.169.254), an IPv6 metadata address
     * ({@link #isMetadataIPv6(byte[])}), or one of the literal cloud-metadata IPv4
     * addresses — including every IPv6 embedding of an IPv4 address
     * ({@link #embeddedIPv4Addresses(byte[])}), so a
     * NAT64/6to4/Teredo/IPv4-compatible wrapper of a metadata address is caught the
     * same as its bare IPv4 or {@code ::ffff:} mapped form.
     */
    public static boolean isMetadataAddress(InetAddress address) {
        if (address.isLinkLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isMetadataIPv4(bytes);
        }
        if (isMetadataIPv6(bytes)) {
            return true;
        }
        for (byte[] embedded : embeddedIPv4Addresses(bytes)) {
            if (isMetadataIPv4(embedded)) {
                return true;
            }
        }
        // The private-address policy blocks 64:ff9b:1::/48 whole, but this refusal
        // also runs where SSRF protection is off, so it must not. Decode every RFC
        // 6052 layout a translator inside the /48 may use instead.
        if (isNat64LocalUse(bytes)) {
            for (byte[] embedded : nat64LocalUseCandidates(bytes)) {
                if (isMetadataIPv4(embedded)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The IPv4 address a {@code 64:ff9b:1::/48} address carries under each RFC 6052
     * prefix length a network can use inside the /48 — /48, /56, /64 and /96. Bits
     * 64-71 (byte 8) are the reserved {@code u} octet and never carry IPv4 bits.
     */
    static List<byte[]> nat64LocalUseCandidates(byte[] bytes) {
        return List.of(
                new byte[]{bytes[6], bytes[7], bytes[9], bytes[10]},
                new byte[]{bytes[7], bytes[9], bytes[10], bytes[11]},
                new byte[]{bytes[9], bytes[10], bytes[11], bytes[12]},
                Arrays.copyOfRange(bytes, 12, 16));
    }

    /**
     * A literal cloud-metadata IPv4 address: link-local 169.254.0.0/16 (which
     * contains the shared 169.254.169.254), Alibaba 100.100.100.200, Azure
     * WireServer 168.63.129.16, or OCI 192.0.0.192.
     */
    private static boolean isMetadataIPv4(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        int b2 = bytes[2] & 0xFF;
        int b3 = bytes[3] & 0xFF;
        boolean linkLocal = b0 == 169 && b1 == 254;
        boolean alibaba = b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200;
        boolean azure = b0 == 168 && b1 == 63 && b2 == 129 && b3 == 16;
        boolean oci = b0 == 192 && b1 == 0 && b2 == 0 && b3 == 192;
        return linkLocal || alibaba || azure || oci;
    }

    /** A dotted-quad IPv4 or (colon-bearing) IPv6 literal — never a hostname. */
    private static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || IPV4_LITERAL.matcher(host).matches();
    }

    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}");

    private static IllegalArgumentException metadataRefusal(String host) {
        return new IllegalArgumentException("Access to the cloud instance-metadata service is never allowed, whatever "
                + "eddi.security.ssrf-protection.enabled says: " + host);
    }

    /**
     * Checks whether an InetAddress is a private, loopback, link-local, multicast,
     * unspecified, or otherwise unsafe address for outbound requests.
     * <p>
     * Covers:
     * <ul>
     * <li>Loopback (127.0.0.0/8, ::1)</li>
     * <li>RFC 1918 private (10/8, 172.16/12, 192.168/16)</li>
     * <li>RFC 4193 IPv6 ULA (fc00::/7)</li>
     * <li>RFC 6598 CGNAT (100.64.0.0/10)</li>
     * <li>Link-local (169.254/16, fe80::/10)</li>
     * <li>Embedded IPv4 in IPv6 (mapped ::ffff:, compatible ::/96, NAT64
     * 64:ff9b::/96, 6to4 2002::/16, Teredo 2001::/32) — extracts and re-checks the
     * IPv4</li>
     * <li>NAT64 local-use prefix 64:ff9b:1::/48 — blocked whole</li>
     * <li>IPv4 multicast (224.0.0.0/4)</li>
     * <li>Limited broadcast 255.255.255.255, IETF 192.0.0.0/24, benchmarking
     * 198.18.0.0/15 (the rest of 240.0.0.0/4 is left reachable)</li>
     * <li>Unspecified (0.0.0.0/8)</li>
     * <li>Cloud metadata (169.254.169.254, Azure 168.63.129.16, OCI 192.0.0.192,
     * Alibaba 100.100.100.200)</li>
     * </ul>
     * <p>
     * Public because it is the single definition of "unsafe outbound address" for
     * the whole codebase: {@code SourceUrlValidator}, which guards the remote agent
     * sync endpoints, delegates here rather than keeping the second, weaker copy it
     * used to have (that one missed RFC 4193 ULA and RFC 6598 CGNAT, because the
     * JDK predicates alone do not cover them).
     */
    public static boolean isPrivateAddress(InetAddress address) {
        // JDK covers: loopback, site-local (RFC 1918 for IPv4, fec0::/10 for IPv6),
        // link-local, any-local (0.0.0.0, ::)
        if (address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }

        byte[] bytes = address.getAddress();

        if (bytes.length == 4) {
            return isPrivateIPv4(bytes);
        }

        if (bytes.length == 16) {
            return isPrivateIPv6(bytes);
        }

        // Unknown address length — block by default for safety
        return true;
    }

    /**
     * Additional IPv4 checks beyond what JDK covers.
     */
    private static boolean isPrivateIPv4(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;

        // CGNAT (100.64.0.0/10) — RFC 6598
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }

        // Multicast (224.0.0.0/4)
        if ((b0 & 0xF0) == 224) {
            return true;
        }

        // Limited broadcast 255.255.255.255 — never a legitimate outbound API target.
        // The rest of 240.0.0.0/4 (reserved-for-future-use) is deliberately left
        // reachable: the shipped validator contract treats it as allowed
        // (UrlValidationUtilsDeepBranchTest pins 240.0.0.1), and blocking the whole
        // block over-blocked hosts the deployment may legitimately reach.
        if (b0 == 255 && b1 == 255 && (bytes[2] & 0xFF) == 255 && (bytes[3] & 0xFF) == 255) {
            return true;
        }

        // IETF protocol assignments (192.0.0.0/24) — RFC 6890; contains the OCI
        // metadata address 192.0.0.192.
        if (b0 == 192 && b1 == 0 && (bytes[2] & 0xFF) == 0) {
            return true;
        }

        // Benchmarking (198.18.0.0/15) — RFC 2544.
        if (b0 == 198 && (b1 & 0xFE) == 18) {
            return true;
        }

        // Unspecified / "this network" (0.0.0.0/8)
        if (b0 == 0) {
            return true;
        }

        // Cloud metadata literals (169.254.169.254, Azure WireServer, OCI, Alibaba)
        if (isCloudMetadataAddress(bytes) || isMetadataIPv4(bytes)) {
            return true;
        }

        return false;
    }

    /**
     * IPv6 private address checks covering ULA plus every way an IPv4 address can
     * be embedded in an IPv6 one.
     * <p>
     * An IPv6 literal that carries an IPv4 address is only as safe as that IPv4
     * address, so each embedding is unpacked and re-checked against the full IPv4
     * rules. Left unchecked, {@code ::ffff:169.254.169.254} was blocked but its
     * NAT64 ({@code 64:ff9b::a9fe:a9fe}), 6to4 ({@code 2002:a9fe:a9fe::}), Teredo
     * ({@code 2001:0:...}) and IPv4-compatible ({@code ::169.254.169.254}) siblings
     * all reached the same host. The embeddings covered:
     * <ul>
     * <li>IPv4-mapped {@code ::ffff:0:0/96}</li>
     * <li>IPv4-compatible {@code ::/96} (deprecated, but still routed by some
     * stacks)</li>
     * <li>NAT64 well-known {@code 64:ff9b::/96} (RFC 6052) — the trailing 32 bits.
     * The local-use {@code 64:ff9b:1::/48} (RFC 8215) is blocked whole, since the
     * prefix length a network uses inside it decides where the IPv4 address
     * sits</li>
     * <li>6to4 {@code 2002::/16} (RFC 3056) — the IPv4 in bytes 2-5</li>
     * <li>Teredo {@code 2001::/32} (RFC 4380) — the server IPv4 in bytes 4-7 and
     * the client IPv4 (last 32 bits, bit-inverted)</li>
     * </ul>
     */
    private static boolean isPrivateIPv6(byte[] bytes) {
        // IPv6 ULA (fc00::/7) — RFC 4193
        if ((bytes[0] & 0xFE) == 0xFC) {
            return true;
        }

        // NAT64 local-use prefix (64:ff9b:1::/48) — RFC 8215. Blocked whole: a
        // network may use any RFC 6052 prefix length inside it, so the IPv4 address
        // need not sit in the trailing 32 bits that embeddedIPv4Addresses reads.
        // 64:ff9b:1:7f00:0:100:808:808 is 127.0.0.1 behind a /48 translator and
        // would pass as 8.8.8.8.
        if (isNat64LocalUse(bytes)) {
            return true;
        }

        for (byte[] embedded : embeddedIPv4Addresses(bytes)) {
            if (isEmbeddedIPv4Unsafe(embedded)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Every IPv4 address embedded in the given 16-byte IPv6 address, across the
     * mapped/compatible/NAT64/6to4/Teredo forms. Empty when the address embeds
     * none. See {@link #isPrivateIPv6(byte[])} for the per-form rationale.
     */
    static List<byte[]> embeddedIPv4Addresses(byte[] bytes) {
        if (bytes.length != 16) {
            return List.of();
        }
        List<byte[]> result = new ArrayList<>(2);

        // IPv4-mapped (::ffff:x.x.x.x) and IPv4-compatible (::x.x.x.x): bytes 0-9
        // zero. Mapped has bytes 10-11 = 0xFF; compatible has them zero too.
        boolean firstTenZero = allZero(bytes, 0, 10);
        if (firstTenZero) {
            boolean mapped = (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
            boolean compatible = bytes[10] == 0 && bytes[11] == 0;
            if (mapped || compatible) {
                result.add(Arrays.copyOfRange(bytes, 12, 16));
            }
        }

        // NAT64 64:ff9b::/96 (well-known) and 64:ff9b:1::/48 (local-use): both carry
        // the IPv4 in the trailing 32 bits for the common /96 embedding.
        boolean nat64WellKnown = (bytes[0] & 0xFF) == 0x00 && (bytes[1] & 0xFF) == 0x64 && (bytes[2] & 0xFF) == 0xff
                && (bytes[3] & 0xFF) == 0x9b && allZero(bytes, 4, 12);
        boolean nat64LocalUse = (bytes[0] & 0xFF) == 0x00 && (bytes[1] & 0xFF) == 0x64 && (bytes[2] & 0xFF) == 0xff
                && (bytes[3] & 0xFF) == 0x9b && (bytes[4] & 0xFF) == 0x00 && (bytes[5] & 0xFF) == 0x01;
        if (nat64WellKnown || nat64LocalUse) {
            result.add(Arrays.copyOfRange(bytes, 12, 16));
        }

        // 6to4 2002::/16: IPv4 in bytes 2-5.
        if ((bytes[0] & 0xFF) == 0x20 && (bytes[1] & 0xFF) == 0x02) {
            result.add(Arrays.copyOfRange(bytes, 2, 6));
        }

        // Teredo 2001::/32: server IPv4 in bytes 4-7, client IPv4 (last 32 bits,
        // bit-inverted) in bytes 12-15.
        if ((bytes[0] & 0xFF) == 0x20 && (bytes[1] & 0xFF) == 0x01 && bytes[2] == 0 && bytes[3] == 0) {
            result.add(Arrays.copyOfRange(bytes, 4, 8));
            byte[] client = new byte[4];
            for (int i = 0; i < 4; i++) {
                client[i] = (byte) (~bytes[12 + i] & 0xFF);
            }
            result.add(client);
        }

        return result;
    }

    /** {@code 64:ff9b:1::/48}. */
    private static boolean isNat64LocalUse(byte[] bytes) {
        return (bytes[0] & 0xFF) == 0x00 && (bytes[1] & 0xFF) == 0x64 && (bytes[2] & 0xFF) == 0xff && (bytes[3] & 0xFF) == 0x9b
                && (bytes[4] & 0xFF) == 0x00 && (bytes[5] & 0xFF) == 0x01;
    }

    private static boolean allZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Re-checks an IPv4 address embedded in an IPv6 one against the full IPv4 rule
     * set (JDK predicates plus {@link #isPrivateIPv4(byte[])}).
     */
    private static boolean isEmbeddedIPv4Unsafe(byte[] ipv4) {
        try {
            InetAddress embedded = InetAddress.getByAddress(ipv4);
            return embedded.isLoopbackAddress() || embedded.isSiteLocalAddress() || embedded.isLinkLocalAddress() || embedded.isAnyLocalAddress()
                    || embedded.isMulticastAddress() || isPrivateIPv4(ipv4);
        } catch (Exception e) {
            // Should never happen with a 4-byte array, but block if it does.
            return true;
        }
    }

    /**
     * Checks for cloud metadata service addresses (169.254.169.254).
     */
    private static boolean isCloudMetadataAddress(byte[] bytes) {
        if (bytes.length == 4) {
            return (bytes[0] & 0xFF) == 169 && (bytes[1] & 0xFF) == 254 && (bytes[2] & 0xFF) == 169 && (bytes[3] & 0xFF) == 254;
        }
        return false;
    }

    /**
     * Checks if the URL is a valid http(s) URL without performing DNS resolution.
     * Use this for quick validation when DNS resolution is not desired.
     *
     * @param url
     *            the URL to check
     * @return true if the URL has a valid http/https scheme and hostname
     */
    public static boolean isValidHttpUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            return scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) && host != null && !host.isBlank();
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
