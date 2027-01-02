/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <li><b>a header</b> with a credential name ({@link #isCredentialHeaderName})
 * whose value is the reference alone or one scheme word and the reference
 * ({@code Bearer ${vault:k}}). {@code Authorization} and
 * {@code Proxy-Authorization}, which every server reads as a credential, may
 * hold a scheme with parameters ({@code Token token=${vault:k}}); a
 * {@code Cookie} the reference as the value of a {@code name=value} pair;</li>
 * <li><b>a query parameter</b> with a credential name whose value is the
 * reference alone.</li>
 * </ul>
 * The name decides because the server, not the author of the call, says what
 * {@code text}, {@code q} or {@code X-Title} means. The text around a reference
 * is kept short because of a server that echoes a value cut to a fixed length:
 * the whole secret is recognised in an answer and removed, a part of it is not,
 * and text in front of it moves the cut into the secret.
 * <p>
 * Everything else is data: the body, the URL before its query, a reference
 * inside longer text, any other header or parameter.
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

    /** The headers that take a scheme with parameters. */
    private static final Set<String> AUTHORIZATION_HEADERS = Set.of("authorization", "proxy-authorization");

    /** Most characters around the references of such a header, all together. */
    static final int MAX_AUTHORIZATION_TEXT = 64;

    private static final String BEFORE_PARAMETER_VALUE = " =:!,\"";
    private static final String AFTER_PARAMETER_VALUE = " ,;\"";

    /**
     * Credential headers the shared name rule does not know. The pass phrase is the
     * third part of the credential of several exchange APIs, {@code jwt} names a
     * token without the word, and the client id is half of a Cloudflare Access
     * service token.
     */
    private static final Pattern MORE_CREDENTIAL_HEADERS = Pattern.compile(".*passphrase|(?:.*-)?jwt(?:-.*)?|cf-access-client-id");

    /**
     * Headers whose name holds a credential word and whose value is content: the
     * families whose last part the author makes up (object metadata;
     * {@code Upstash-Forward-Token}, which the host sends on as {@code Token};
     * {@code Helicone-Property-Token}, which it shows in a table); a key that only
     * tells two requests or cache entries apart; the id, name or path of a session,
     * which LLM gateways show in their dashboards.
     */
    private static final Pattern CONTENT_HEADERS = Pattern
            .compile(
                    "(?:.*-)?(?:meta|forward|forwarded|property)(?:-.*)?|(?:.*-)?(?:idempotency|cache|surrogate|routing|partition)-?key|(?:.*-)?session-?(?:id|name|path)");

    /**
     * Credential parameters the shared name rule does not list. {@code appid} is
     * where OpenWeatherMap takes its key, the example in {@code docs/httpcalls.md};
     * elsewhere it is a public id, so the rule that hides literals leaves it out.
     */
    private static final Set<String> CREDENTIAL_QUERY_NAMES = Set.of("appid");

    private CredentialPlacement() {
    }

    /** Whether a header of this name is where a credential goes. */
    public static boolean isCredentialHeaderName(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        return !CONTENT_HEADERS.matcher(lower).matches()
                && (ConfigSecretRedactor.isRuntimeCredentialHeaderName(name) || MORE_CREDENTIAL_HEADERS.matcher(lower).matches());
    }

    /**
     * Whether a query parameter of this name is where a credential goes. Not
     * {@code metadata[token]} or {@code fields.api_key}: what stands inside such a
     * container is a name the author makes up.
     */
    public static boolean isCredentialQueryName(String name) {
        return name.indexOf('[') < 0 && name.indexOf('.') < 0
                && (ConfigSecretRedactor.isCredentialQueryName(name) || CREDENTIAL_QUERY_NAMES.contains(name.toLowerCase(Locale.ROOT)));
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

    /**
     * The references in a header that are data: all or none.
     *
     * @param authorsText
     *            whether the text around the references is the configuration's own,
     *            with nothing a template expression or section put there. Only then
     *            may an authorization header hold a scheme with parameters
     */
    public static List<DataUse> inHeader(String name, String value, boolean authorsText) {
        List<DataUse> uses = all(value, "header '" + name + "'");
        if (uses.isEmpty() || !isCredentialHeaderName(name) || hasControlCharacter(value)) {
            return uses;
        }
        String header = name.strip().toLowerCase(Locale.ROOT);
        boolean credential = "cookie".equals(header)
                ? isCookie(value)
                : isSchemeAndReference(value) || authorsText && AUTHORIZATION_HEADERS.contains(header) && isSchemeWithParameters(value);
        return credential ? List.of() : uses;
    }

    /**
     * The references in a model's {@code customHeaders} and
     * {@code customQueryParams} that are data. Both parameters hold a JSON object
     * as text, whose entries the client sends one by one, so each entry is judged
     * as the header or query parameter it becomes. A parameter that is one
     * reference and nothing else names a secret that holds the whole object, header
     * names included; that is for whoever stored it to decide.
     */
    public static List<DataUse> inModelParameters(Map<String, String> parameters) {
        List<DataUse> uses = new ArrayList<>();
        for (String parameter : MAP_PARAMETERS) {
            String json = parameters.get(parameter);
            if (!SecretReference.scanner().containsReference(json) || SecretReference.scanner().matchesWhole(json.strip())) {
                continue;
            }
            Map<String, String> entries = jsonEntries(json);
            if (entries == null) {
                uses.addAll(all(json, "parameter '" + parameter + "'"));
                continue;
            }
            entries.forEach((name, value) -> {
                uses.addAll(all(name, "a name in parameter '" + parameter + "'"));
                uses.addAll(CUSTOM_HEADERS.equals(parameter) ? inHeader(name, value, false) : inQueryParam(name, value));
            });
        }
        return uses;
    }

    /** The model parameter whose entries are sent as headers. */
    public static final String CUSTOM_HEADERS = "customHeaders";

    /** The model parameter whose entries are sent as query parameters. */
    public static final String CUSTOM_QUERY_PARAMS = "customQueryParams";

    private static final List<String> MAP_PARAMETERS = List.of(CUSTOM_HEADERS, CUSTOM_QUERY_PARAMS);

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * The entries of a JSON object as the model clients send them, or null when
     * {@code json} is none.
     */
    public static Map<String, String> jsonEntries(String json) {
        try {
            Map<String, Object> parsed = JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            if (parsed == null) {
                return null;
            }
            Map<String, String> entries = new LinkedHashMap<>();
            parsed.forEach((name, value) -> entries.put(name, String.valueOf(value)));
            return entries;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * Each reference is the whole value of a parameter, and little else stands in
     * the header: {@code PVEAPIToken=user@pam!id=${vault:k}},
     * {@code key="${vault:k}", secret="${vault:s}"}.
     */
    private static boolean isSchemeWithParameters(String value) {
        String text = value.strip();
        int around = text.length();
        for (ReferenceScanner.Match match : SecretReference.scanner().findAll(text)) {
            if (match.start() > 0 && BEFORE_PARAMETER_VALUE.indexOf(text.charAt(match.start() - 1)) < 0
                    || match.end() < text.length() && AFTER_PARAMETER_VALUE.indexOf(text.charAt(match.end())) < 0) {
                return false;
            }
            around -= match.end() - match.start();
        }
        // Another reference in the text (a caller id, a context value) is resolved
        // after
        // this and may be of any length.
        String rest = SecretReference.scanner().replaceAll(text, match -> "");
        return around <= MAX_AUTHORIZATION_TEXT && !rest.contains("${");
    }

    /**
     * A line break in a header value can start another header, whose name nobody
     * judged. Whether it does is up to the HTTP client, so it is not left to it.
     */
    private static boolean hasControlCharacter(String value) {
        return value.chars().anyMatch(c -> c < 0x20 && c != '\t' || c == 0x7F);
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
