/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Tells a {@code ${vault:…}} reference that is a request's credential from one
 * that is part of its data, by where it stands. What a host does with the two
 * differs: it checks a credential and forgets it, and it works on data, so it
 * may store it, forward it or return it in another spelling.
 * <p>
 * A reference is a credential only where that is unmistakable:
 * <ul>
 * <li><b>a header</b> whose value is the reference alone or one scheme word and
 * the reference ({@code Bearer ${vault:k}}), for {@code Cookie} the value of
 * one {@code name=value} pair, and whose name is not one that carries content
 * ({@link #isDataHeaderName}). An allow-list of names is not possible: every
 * API invents its own;</li>
 * <li><b>a query parameter</b> with a credential name whose value is the
 * reference alone. Here the name decides, because the server and not the author
 * of the call says what {@code text} or {@code q} means.</li>
 * </ul>
 * Everything else is data: the body, the URL before its query, a reference
 * inside longer text, any other parameter.
 * <p>
 * Works on the value as it is sent, templates rendered and variables expanded.
 */
public final class CredentialPlacement {

    /** The name of the URL up to its query, in a message. */
    public static final String PATH_FIELD = "the request path";

    /** The name of the request body, in a message. */
    public static final String BODY_FIELD = "the request body";

    /**
     * One reference that is sent as data.
     *
     * @param field
     *            where, as a message names it
     */
    public record DataUse(String field, SecretReference secret) {
    }

    /**
     * One word before the reference, as in {@code Bearer}, {@code ApiKey} or
     * {@code DeepL-Auth-Key}. Bounded, so it is no place for text.
     */
    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9._~+-]{0,31}[ \\t]+");

    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}");

    /**
     * Headers whose value a server shows, stores or sends back, never checks as a
     * credential. Lower case, without a leading {@code x-}. Extend it when an API
     * turns up that takes content in a header; a name belongs here only if no API
     * uses it for a key.
     */
    private static final Set<String> DATA_HEADERS = Set.of(
            // who is calling and from where: written to logs and dashboards
            "user-agent", "referer", "http-referer", "origin", "from",
            // message fields that notification and mail APIs take as headers
            "title", "subject", "message", "description", "tags", "filename", "to", "cc", "bcc", "reply-to",
            // returned with the answer so that the caller can match it
            "request-id", "correlation-id", "idempotency-key", "traceparent", "tracestate", "baggage",
            // selects response fields by name, and errors quote it
            "goog-fieldmask");

    /** As {@link #DATA_HEADERS}, for families of names. */
    private static final List<String> DATA_HEADER_PREFIXES = List.of("accept-", "content-");

    /** Object stores keep {@code x-amz-meta-*} and the like with the object. */
    private static final String METADATA_INFIX = "-meta-";

    /**
     * Credential parameters the shared name rule does not list. {@code appid} is
     * where OpenWeatherMap takes its key, the example in {@code docs/httpcalls.md};
     * elsewhere it is a public id, so the rule that hides literals leaves it out.
     */
    private static final Set<String> CREDENTIAL_QUERY_NAMES = Set.of("appid");

    private CredentialPlacement() {
    }

    /** Whether a header of this name carries content whatever its value. */
    public static boolean isDataHeaderName(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        String plain = lower.startsWith("x-") ? lower.substring(2) : lower;
        return "accept".equals(plain) || DATA_HEADERS.contains(plain) || lower.contains(METADATA_INFIX)
                || DATA_HEADER_PREFIXES.stream().anyMatch(plain::startsWith);
    }

    /** Whether a query parameter of this name is where a credential goes. */
    public static boolean isCredentialQueryName(String name) {
        return ConfigSecretRedactor.isCredentialQueryName(name) || CREDENTIAL_QUERY_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Every reference in a body. */
    public static List<DataUse> inBody(String body) {
        return all(body, BODY_FIELD);
    }

    /**
     * The references in a URL that are data: all of those before the first
     * {@code ?}, the host included, and after it those {@link #inQueryParam}
     * reports for their parameter.
     */
    public static List<DataUse> inUrl(String url) {
        if (url == null) {
            return List.of();
        }
        int query = url.indexOf('?');
        if (query < 0) {
            return all(url, PATH_FIELD);
        }
        List<DataUse> uses = new ArrayList<>(all(url.substring(0, query), PATH_FIELD));
        for (String pair : url.substring(query + 1).split("&")) {
            uses.addAll(inQueryPair(pair));
        }
        return uses;
    }

    /** One {@code name=value} as it stands in a URL. */
    public static List<DataUse> inQueryPair(String pair) {
        int equals = pair.indexOf('=');
        int reference = pair.indexOf("${");
        if (equals < 0 || reference >= 0 && reference < equals) {
            return all(pair, PATH_FIELD + "'s query");
        }
        return inQueryParam(decoded(pair.substring(0, equals)), pair.substring(equals + 1));
    }

    /** The references in a query parameter that are data: all or none. */
    public static List<DataUse> inQueryParam(String name, String value) {
        return isCredentialQueryName(name) && SecretReference.scanner().matchesWhole(value)
                ? List.of()
                : all(value, "query parameter '" + name + "'");
    }

    /** The references in a header that are data: all or none. */
    public static List<DataUse> inHeader(String name, String value) {
        List<DataUse> uses = all(value, "header '" + name + "'");
        if (uses.isEmpty() || isDataHeaderName(name)) {
            return uses;
        }
        boolean credential = "cookie".equals(name.strip().toLowerCase(Locale.ROOT)) ? isCookie(value) : isSchemeAndReference(value);
        return credential ? List.of() : uses;
    }

    private static boolean isSchemeAndReference(String value) {
        String text = value.strip();
        int reference = text.indexOf("${");
        return SecretReference.scanner().matchesWhole(text.substring(reference))
                && (reference == 0 || SCHEME.matcher(text.substring(0, reference)).matches());
    }

    /** Every pair that holds a reference is {@code name=<the reference alone>}. */
    private static boolean isCookie(String value) {
        for (String pair : value.split(";")) {
            if (!SecretReference.scanner().containsReference(pair)) {
                continue;
            }
            int equals = pair.indexOf('=');
            if (equals < 0 || !COOKIE_NAME.matcher(pair.substring(0, equals).strip()).matches()
                    || !SecretReference.scanner().matchesWhole(pair.substring(equals + 1).strip())) {
                return false;
            }
        }
        return true;
    }

    private static List<DataUse> all(String value, String field) {
        List<DataUse> uses = new ArrayList<>();
        for (ReferenceScanner.Match match : SecretReference.scanner().findAll(value)) {
            uses.add(new DataUse(field, SecretReference.of(match)));
        }
        return uses;
    }

    private static String decoded(String name) {
        try {
            return URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
            return name;
        }
    }
}
