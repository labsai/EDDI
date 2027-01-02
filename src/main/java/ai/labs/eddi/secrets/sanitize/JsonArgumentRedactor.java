/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

/**
 * Redacts a JSON document value by value, so that what a reader is shown has
 * the same keys, in the same order, and arrays of the same length as the
 * document itself.
 * <p>
 * {@link SecretRedactionFilter#redact} works on text: it has no notion of where
 * one JSON value ends and the next begins. That is right for a log line, but a
 * reviewer who decides about a tool call must see every argument the call has.
 * Here each string is redacted on its own, so whatever a value contains can
 * only ever change how that value is shown.
 * <p>
 * One exception: below a credential-named field a name can be the secret itself
 * ({@code {"authorization":{"<key>":"…"}}}). An object there is shown field by
 * field when every name in it is an {@linkplain #ORDINARY_NAMES ordinary one},
 * and as one masked value otherwise, so an unknown name is never shown and the
 * reader still sees that something is concealed.
 * <p>
 * There are two readers. An approver is shown a value whose name is clearly
 * about something else than the credential ({@code tokenAddress}), because the
 * decision can depend on it. What is written to a store ({@code …ForRecord}) is
 * masked under every name with a credential word: nobody decides about it, and
 * it stays.
 */
public final class JsonArgumentRedactor {

    /**
     * Strict on purpose: trailing text and a repeated key are read differently by
     * different parsers, so a document with either has no single set of keys that
     * could be shown.
     */
    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();

    /**
     * The names that may be shown below a credential-named field, lower-case and
     * without {@code _} and {@code -}. A closed list: whether an unknown name is a
     * word or a secret cannot be told from the name.
     */
    private static final Set<String> ORDINARY_NAMES = Set.of(
            // what kind of credential
            "type", "kind", "scheme", "method", "mode", "format", "granttype", "audience", "issuer", "subject", "realm", "scope", "scopes",
            "provider", "bearer", "basic", "oauth", "oauth2", "header", "headers", "prefix", "in",
            // whose
            "name", "username", "user", "userid", "login", "account", "email", "domain", "host", "url", "id", "keyid", "clientid",
            // the credential, whose value is masked
            "key", "value", "apikey", "token", "tokens", "accesstoken", "refreshtoken", "idtoken", "sessiontoken", "bearertoken", "secret",
            "secrets", "clientsecret", "password", "passwords", "passphrase", "credential", "credentials", "authorization", "certificate",
            "old", "new", "current", "previous", "oldpassword", "newpassword", "currentpassword", "confirm", "pin", "otp", "code", "hint",
            // its settings
            "enabled", "active", "on", "required", "length", "count", "limit", "min", "max", "ttl", "expires", "expiresin", "expiresat",
            "expiry", "issuedat", "createdat",
            // what a call about a token does
            "to", "from", "recipient", "amount", "currency", "note", "description", "reason");

    /** The words that make a name a credential's, without separators. */
    private static final List<String> CREDENTIAL_WORDS = List.of("apikey", "token", "secret", "password", "authorization");

    /**
     * What follows the first such word when the name is about something other than
     * the credential: a token's address, a secret's name. A closed list, so that a
     * name nobody thought of masks its value, and so does a second credential word.
     */
    private static final Pattern ABOUT_SOMETHING_ELSE = Pattern.compile("s?(?:address|contract|symbol|standard|network|chain|decimal|amount|"
            + "balance|supply|holder|owner|name|type|kind|count|limit|budget|usage|price|cost|length|policy|expiry|expiration|izer|less|ary|"
            + "aries)s?+(?:address|name|type|symbol|count|limit|amount|\\d)*+");

    /** Before a credential word, it names a credential of its own. */
    private static final Pattern OTHER_CREDENTIAL = Pattern
            .compile("passwd|passphrase|passcode|credential|privatekey|accesskey|signingkey|encryptionkey|bearer");

    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^A-Za-z0-9]++");

    /**
     * {@code max_tokens}, {@code totalTokens}: a number there is a count, unless
     * the name holds another credential word.
     */
    private static final Pattern TOKEN_COUNT = Pattern.compile(
            "(?:max|min|total|num|number|count|prompt|completion|input|output|cache|reasoning|thinking|context|used|remaining)"
                    + "(?:(?!apikey|token|secret|password|authorization).)*+tokens");

    private JsonArgumentRedactor() {
    }

    /**
     * The arguments of a tool call as a reader may see them, or {@code null} when
     * {@code json} is not exactly one JSON object — or holds a recognisable secret
     * as a key, which cannot be masked without changing the keys. Returned as it is
     * when there is nothing to mask.
     */
    public static String redactArguments(String json) {
        return redactDocument(json, false, JsonArgumentRedactor::holdsCredential);
    }

    /** {@link #redactArguments} for a copy that is stored. */
    public static String redactArgumentsForRecord(String json) {
        return redactDocument(json, false, JsonArgumentRedactor::mayHoldCredential);
    }

    /**
     * A request body as a reader may see it: value by value when it is a JSON
     * object or array, as plain text otherwise.
     */
    public static String redactBody(String body) {
        return orAsText(body, redactDocument(body, true, JsonArgumentRedactor::holdsCredential));
    }

    /** {@link #redactBody} for a copy that is stored. */
    public static String redactBodyForRecord(String body) {
        return orAsText(body, redactDocument(body, true, JsonArgumentRedactor::mayHoldCredential));
    }

    private static String orAsText(String body, String redacted) {
        return redacted != null ? redacted : SecretRedactionFilter.redact(body);
    }

    /**
     * @param credentialName
     *            whether a value is a credential because of its name
     */
    private static String redactDocument(String json, boolean arrayAllowed, BiPredicate<String, JsonNode> credentialName) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode document = STRICT.readTree(json);
            if (document == null || !(document.isObject() || arrayAllowed && document.isArray())) {
                return null;
            }
            boolean[] changed = {false};
            JsonNode redacted = redactNode(null, document, false, credentialName, changed, 0);
            if (redacted == null) {
                return null;
            }
            return changed[0] ? STRICT.writeValueAsString(redacted) : json;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** The redacted copy of {@code node}; null when one of its keys is a secret. */
    private static JsonNode redactNode(String key, JsonNode node, boolean credential, BiPredicate<String, JsonNode> credentialName,
                                       boolean[] changed, int depth) {
        if (node instanceof ObjectNode object) {
            if (credential && !namesAreOrdinary(object)) {
                changed[0] = true;
                return TextNode.valueOf(SecretRedactionFilter.REDACTED);
            }
            ObjectNode copy = STRICT.createObjectNode();
            for (var field : object.properties()) {
                String name = field.getKey();
                if (!name.equals(SecretRedactionFilter.redact(name))) {
                    return null;
                }
                JsonNode child = redactNode(name, field.getValue(), credential || credentialName.test(name, field.getValue()), credentialName,
                        changed, depth);
                if (child == null) {
                    return null;
                }
                copy.set(name, child);
            }
            return copy;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode copy = STRICT.createArrayNode();
            for (JsonNode item : array) {
                JsonNode child = redactNode(key, item, credential, credentialName, changed, depth);
                if (child == null) {
                    return null;
                }
                copy.add(child);
            }
            return copy;
        }
        if (!node.isTextual() && !(credential && node.isNumber())) {
            return node;
        }
        String value = credential ? node.asText() : redactEncoded(node.asText(), credentialName, depth);
        String redacted = SecretRedactionFilter.redact(credential ? SecretRedactionFilter.maskCredentialValue(value) : value);
        // Asked about the masked value too: what is left of it can still be masked
        // because of the name, and a second pass must change nothing.
        if (isMaskedNextTo(key, redacted)) {
            redacted = SecretRedactionFilter.REDACTED;
        }
        if (redacted.equals(node.asText())) {
            return node;
        }
        changed[0] = true;
        return TextNode.valueOf(redacted);
    }

    /** How many documents encoded inside one another are taken apart. */
    private static final int MAX_ENCODED_DEPTH = 3;

    private static final int MAX_ENCODED_LENGTH = 1_000_000;

    /**
     * A string that is itself one JSON document, redacted value by value and
     * encoded again. Read as text, a name or value spelled with escapes in it
     * ({@code "pass\\u0077ord"}) matches no rule, and any reader can decode it.
     */
    private static String redactEncoded(String text, BiPredicate<String, JsonNode> credentialName, int depth) {
        String trimmed = text.strip();
        if (depth >= MAX_ENCODED_DEPTH || text.length() > MAX_ENCODED_LENGTH || !trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return text;
        }
        try {
            boolean[] changed = {false};
            JsonNode redacted = redactNode(null, STRICT.readTree(trimmed), false, credentialName, changed, depth + 1);
            if (redacted == null) {
                return SecretRedactionFilter.REDACTED; // a secret is one of its keys
            }
            return changed[0] ? STRICT.writeValueAsString(redacted) : text;
        } catch (JsonProcessingException notOneDocument) {
            return text;
        }
    }

    /**
     * Whether {@code value} is a credential because of its name: the name holds a
     * credential word, and what follows the first one does not say that it is about
     * something else. {@code tokenAddress} and {@code passwordless} are, although
     * {@link SecretRedactionFilter#isCredentialFieldName} takes them too.
     */
    private static boolean holdsCredential(String name, JsonNode value) {
        String plain = withoutSeparators(name);
        int first = plain.length();
        int end = -1;
        for (String word : CREDENTIAL_WORDS) {
            int start = plain.indexOf(word);
            if (start >= 0 && start < first) {
                first = start;
                end = start + word.length();
            }
        }
        if (end < 0) {
            return false;
        }
        if (!name.chars().allMatch(c -> c < 0x80) || OTHER_CREDENTIAL.matcher(plain).find()) {
            return true; // not to be read for sure, or a credential whatever else it says
        }
        return !ABOUT_SOMETHING_ELSE.matcher(plain.substring(end)).matches()
                && !(value.isNumber() && TOKEN_COUNT.matcher(plain).matches());
    }

    /** Whether the name holds a credential word at all. */
    private static boolean mayHoldCredential(String name, JsonNode value) {
        return SecretRedactionFilter.isCredentialFieldName(name) || holdsCredential(name, value);
    }

    private static String withoutSeparators(String name) {
        return NOT_ALPHANUMERIC.matcher(name).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private static boolean namesAreOrdinary(ObjectNode object) {
        for (var field : object.properties()) {
            if (!ORDINARY_NAMES.contains(field.getKey().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the text rules mask {@code value} only because of the name in front
     * of it ({@code Cookie: a=b}). Those rules see a name and its value side by
     * side; this walk has to put them there.
     */
    private static boolean isMaskedNextTo(String key, String value) {
        if (key == null || value.isEmpty()) {
            return false;
        }
        String line = key + ": " + value;
        return !line.equals(SecretRedactionFilter.redact(line));
    }
}
