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

    /** What may follow such a word while the name still means the credential. */
    private static final List<String> CREDENTIAL_ENDINGS = List.of("value", "key", "hash", "digest", "id", "code", "pin", "hint", "header",
            "bearer", "jwt", "data", "content", "body", "text", "string", "str", "raw", "plain", "encoded", "encrypted", "base64", "b64",
            "confirm", "confirmation", "confirmed", "repeat", "again", "verify", "old", "new", "current", "previous", "next", "primary",
            "secondary", "backup", "default", "prod", "production", "staging", "dev", "test", "live", "sandbox");

    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^A-Za-z0-9]++");

    /** {@code max_tokens}, {@code totalTokens}: a number there is a count. */
    private static final Pattern TOKEN_COUNT = Pattern.compile(
            "(?:max|min|total|num|number|count|prompt|completion|input|output|cache|reasoning|thinking|context|used|remaining).*tokens");

    private JsonArgumentRedactor() {
    }

    /**
     * The arguments of a tool call as a reader may see them, or {@code null} when
     * {@code json} is not exactly one JSON object — or holds a recognisable secret
     * as a key, which cannot be masked without changing the keys. Returned as it is
     * when there is nothing to mask.
     */
    public static String redactArguments(String json) {
        return redactDocument(json, false);
    }

    /**
     * A request body as a reader may see it: value by value when it is a JSON
     * object or array, as plain text otherwise.
     */
    public static String redactBody(String body) {
        String redacted = redactDocument(body, true);
        return redacted != null ? redacted : SecretRedactionFilter.redact(body);
    }

    private static String redactDocument(String json, boolean arrayAllowed) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode document = STRICT.readTree(json);
            if (document == null || !(document.isObject() || arrayAllowed && document.isArray())) {
                return null;
            }
            boolean[] changed = {false};
            JsonNode redacted = redactNode(null, document, false, changed);
            if (redacted == null) {
                return null;
            }
            return changed[0] ? STRICT.writeValueAsString(redacted) : json;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** The redacted copy of {@code node}; null when one of its keys is a secret. */
    private static JsonNode redactNode(String key, JsonNode node, boolean credential, boolean[] changed) {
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
                JsonNode child = redactNode(name, field.getValue(), credential || holdsCredential(name, field.getValue()), changed);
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
                JsonNode child = redactNode(key, item, credential, changed);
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
        String value = node.asText();
        String redacted = SecretRedactionFilter.redact(credential ? SecretRedactionFilter.maskCredentialValue(value) : value);
        // Asked about the masked value too: what is left of it can still be masked
        // because of the name, and a second pass must change nothing.
        if (isMaskedNextTo(key, redacted)) {
            redacted = SecretRedactionFilter.REDACTED;
        }
        if (redacted.equals(value)) {
            return node;
        }
        changed[0] = true;
        return TextNode.valueOf(redacted);
    }

    /**
     * Whether {@code value} is a credential because of its name: a credential word
     * ends the name, or only words follow that still mean the credential itself.
     * {@code tokenAddress} and {@code passwordless} are about something else,
     * although {@link SecretRedactionFilter#isCredentialFieldName} takes them too.
     */
    private static boolean holdsCredential(String name, JsonNode value) {
        String plain = withoutSeparators(name);
        return namesCredential(plain) && !(value.isNumber() && TOKEN_COUNT.matcher(plain).matches());
    }

    private static boolean namesCredential(String plain) {
        int end = plain.length();
        while (end > 0) {
            if (wordBefore(plain, end, CREDENTIAL_WORDS) >= 0) {
                return true;
            }
            int ending = wordBefore(plain, end, CREDENTIAL_ENDINGS);
            end = ending < 0 && Character.isDigit(plain.charAt(end - 1)) ? end - 1 : ending;
        }
        return false;
    }

    /** Where the word, or its plural, that ends at {@code end} starts; or -1. */
    private static int wordBefore(String plain, int end, List<String> words) {
        for (String word : words) {
            if (plain.startsWith(word, end - word.length())) {
                return end - word.length();
            }
            if (plain.charAt(end - 1) == 's' && plain.startsWith(word, end - 1 - word.length())) {
                return end - 1 - word.length();
            }
        }
        return -1;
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
