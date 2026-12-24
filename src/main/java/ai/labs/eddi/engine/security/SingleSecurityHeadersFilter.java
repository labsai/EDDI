/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.org.OrgNeutral;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.core.MultiMap;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Sends {@code X-Content-Type-Options} and {@code Content-Security-Policy} once
 * where an endpoint sets them itself and the deployment-wide headers of
 * {@code application.properties} add a second copy: a download from the
 * document library and an uploaded brand SVG went out with two of each.
 * <p>
 * Several {@code Content-Security-Policy} headers are not wrong in themselves
 * (a browser enforces all of them), so the policy is never loosened here: they
 * are only merged when one of them forbids every source
 * ({@code default-src 'none'}), as the endpoints that serve uploaded content
 * do, and allows nothing the others refuse. That policy stays, with the
 * directives {@code default-src} does not cover taken over from the others. Any
 * other combination, and any directive this class does not know, leaves the
 * headers as they are.
 */
@ApplicationScoped
@OrgNeutral("removes duplicate security headers; reads no stored data")
public class SingleSecurityHeadersFilter {

    static final String CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    static final String NOSNIFF = "nosniff";
    static final String CSP = "Content-Security-Policy";

    /**
     * Above every filter that adds a header. The router runs its handlers for the
     * end of the headers in the reverse order of their registration, so the one
     * registered first sees what all the others added.
     */
    static final int PRIORITY = 17_500;

    private static final String NONE = "'none'";
    private static final String DEFAULT_SRC = "default-src";

    /**
     * Directives that apply whatever {@code default-src} says: fewer values are
     * stricter.
     */
    private static final Set<String> NOT_COVERED_BY_DEFAULT_SRC = Set.of("frame-ancestors", "form-action", "base-uri", "sandbox");

    /** Such directives of which one value is not simply stricter than another. */
    private static final Set<String> ON_OR_OFF = Set.of("upgrade-insecure-requests", "block-all-mixed-content", "require-trusted-types-for",
            "trusted-types");

    /**
     * Every directive that says where something is loaded from, with the ones a
     * browser reads instead when it is absent. {@code default-src} comes last.
     */
    private static final Map<String, List<String>> SOURCE_DIRECTIVES = Map.ofEntries(
            Map.entry(DEFAULT_SRC, List.of()),
            Map.entry("child-src", List.of()),
            Map.entry("connect-src", List.of()),
            Map.entry("fenced-frame-src", List.of("frame-src", "child-src")),
            Map.entry("font-src", List.of()),
            Map.entry("frame-src", List.of("child-src")),
            Map.entry("img-src", List.of()),
            Map.entry("manifest-src", List.of()),
            Map.entry("media-src", List.of()),
            Map.entry("object-src", List.of()),
            Map.entry("prefetch-src", List.of()),
            Map.entry("script-src", List.of()),
            Map.entry("script-src-attr", List.of("script-src")),
            Map.entry("script-src-elem", List.of("script-src")),
            Map.entry("style-src", List.of()),
            Map.entry("style-src-attr", List.of("style-src")),
            Map.entry("style-src-elem", List.of("style-src")),
            Map.entry("worker-src", List.of("child-src", "script-src")));

    void register(@Observes Filters filters) {
        filters.register(SingleSecurityHeadersFilter::handle, PRIORITY);
    }

    static void handle(RoutingContext context) {
        context.addHeadersEndHandler(_ -> collapse(context.response().headers()));
        context.next();
    }

    static void collapse(MultiMap headers) {
        List<String> options = headers.getAll(CONTENT_TYPE_OPTIONS);
        if (options.size() > 1 && options.stream().allMatch(value -> NOSNIFF.equalsIgnoreCase(value.strip()))) {
            headers.set(CONTENT_TYPE_OPTIONS, NOSNIFF);
        }
        List<String> policies = headers.getAll(CSP);
        if (policies.size() > 1) {
            String single = singlePolicy(policies);
            if (single != null) {
                headers.set(CSP, single);
            }
        }
    }

    /**
     * One policy that refuses everything any of {@code policies} refuses, or
     * {@code null} when that cannot be said of a single one: none forbids every
     * source, the one that does allows something another refuses, or a directive
     * would be lost.
     */
    static String singlePolicy(List<String> policies) {
        String strict = policies.stream().filter(policy -> NONE.equals(directives(policy).get(DEFAULT_SRC))).findFirst().orElse(null);
        if (strict == null || policies.stream().anyMatch(policy -> !isUnderstood(policy))) {
            return null;
        }
        Map<String, String> kept = directives(strict);
        StringBuilder merged = new StringBuilder(strict.strip());
        for (String policy : policies) {
            Map<String, String> other = directives(policy);
            for (String name : SOURCE_DIRECTIVES.keySet()) {
                String refusedByOther = effective(other, name);
                if (refusedByOther != null && !allowsNoMore(effective(kept, name), refusedByOther)) {
                    return null;
                }
            }
            for (var directive : other.entrySet()) {
                String name = directive.getKey();
                String value = directive.getValue();
                if (SOURCE_DIRECTIVES.containsKey(name)) {
                    continue;
                }
                String own = kept.putIfAbsent(name, value);
                if (own == null) {
                    if (merged.charAt(merged.length() - 1) != ';') {
                        merged.append(';');
                    }
                    merged.append(' ').append(name);
                    if (!value.isEmpty()) {
                        merged.append(' ').append(value);
                    }
                } else if (ON_OR_OFF.contains(name) ? !own.equals(value) : !allowsNoMore(own, value)) {
                    return null;
                }
            }
        }
        return merged.toString();
    }

    /** One policy (a comma starts another), of directives known here only. */
    private static boolean isUnderstood(String policy) {
        return policy.indexOf(',') < 0 && directives(policy).keySet().stream()
                .allMatch(name -> SOURCE_DIRECTIVES.containsKey(name) || NOT_COVERED_BY_DEFAULT_SRC.contains(name) || ON_OR_OFF.contains(name));
    }

    /** What a policy says about a source directive; {@code null}: nothing. */
    private static String effective(Map<String, String> policy, String name) {
        String own = policy.get(name);
        if (own != null) {
            return own;
        }
        for (String fallback : SOURCE_DIRECTIVES.get(name)) {
            if (policy.containsKey(fallback)) {
                return policy.get(fallback);
            }
        }
        return policy.get(DEFAULT_SRC);
    }

    /**
     * Whether {@code value} allows nothing beyond {@code limit}: every value of the
     * first is, as written, one of the second. A nonce, a hash or
     * {@code 'strict-dynamic'} switches other values off, so a limit with one of
     * them only covers itself.
     */
    private static boolean allowsNoMore(String value, String limit) {
        Set<String> allowed = values(value);
        Set<String> limits = values(limit);
        if (allowed.isEmpty() || allowed.equals(limits)) {
            return true;
        }
        return limits.containsAll(allowed)
                && limits.stream().noneMatch(SingleSecurityHeadersFilter::switchesOthersOff);
    }

    /** CSP reads these keywords in any case. */
    private static boolean switchesOthersOff(String value) {
        String keyword = value.toLowerCase(Locale.ROOT);
        return keyword.startsWith("'nonce-") || keyword.startsWith("'sha") || keyword.equals("'strict-dynamic'");
    }

    private static Set<String> values(String value) {
        return Arrays.stream(value.split("\\s+")).filter(v -> !v.isEmpty() && !NONE.equals(v)).collect(Collectors.toSet());
    }

    /** The directives of {@code policy} by name; the first of a name counts. */
    private static Map<String, String> directives(String policy) {
        Map<String, String> directives = new LinkedHashMap<>();
        for (String part : policy.split(";")) {
            String[] nameAndValue = part.strip().split("\\s+", 2);
            if (!nameAndValue[0].isEmpty()) {
                directives.putIfAbsent(nameAndValue[0].toLowerCase(Locale.ROOT), nameAndValue.length > 1 ? nameAndValue[1].strip() : "");
            }
        }
        return directives;
    }
}
