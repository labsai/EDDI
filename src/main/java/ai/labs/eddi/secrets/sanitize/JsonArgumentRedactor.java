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
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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

    /**
     * What a preview shows in place of a secret the engine itself put in from the
     * vault or a connection. Written as a reference, because that is what the
     * configuration holds: a bare {@link SecretRedactionFilter#REDACTED} says that
     * the secret was written into the request.
     */
    public static final String FROM_VAULT = "${vault:" + SecretRedactionFilter.REDACTED + "}";

    private static final String SCHEME = "(?i:bearer|basic|token|digest|apikey)(?:[ +]|%20)";

    /** A value that is one secret, or an authentication scheme and one secret. */
    private static final Pattern SCHEME_AND_SECRET = Pattern.compile("(" + SCHEME + ")?(.*)", Pattern.DOTALL);

    /** Short names of a credential, which are one only as the whole name. */
    private static final Set<String> SHORT_CREDENTIAL = Set.of("pwd", "pass", "pin", "otp", "cvv", "cvc");

    private static final String NAME_CHARS = "\\p{L}\\p{N}_.$%+\\-\\[\\]";

    /** A name and what separates it from its value, in a form or in plain text. */
    private static final Pattern NAME = Pattern.compile("(?<![" + NAME_CHARS + "])([" + NAME_CHARS + "]{1,200}+)([ ]?[:=][ ]?)");

    private static final Pattern SCHEME_WORD = Pattern.compile(SCHEME);

    /**
     * Where something starts that the text rules mask as one: they walk it pair by
     * pair, or read past a {@code &}. Nothing is taken out of it, because that
     * would end their walk and show what comes after. The value of a bearer or
     * basic scheme is among it, as its start can read like a name.
     */
    private static final Pattern ONE_FOR_THE_TEXT_RULES = Pattern.compile("(?i)(?<!(?<!\\\\)[a-z0-9_])(?:"
            + "(?<cookie>cookie(?:\\\\*+[\"'])?+\\s*+[:=]\\s*+)|(?<digest>digest\\s++[^\\s=,\"']{1,100}+\\s*+=)|(?<scheme>(?:bearer|basic)\\s++))"
            + "|(?<key>subscription-key[\"']?+\\s*+:\\s*+[\"']?+)|(?<uri>(?:mongodb|postgres|mysql|redis|amqp)[a-z+]{0,5}+://)");

    /** The groups of {@link #ONE_FOR_THE_TEXT_RULES}. */
    private static final List<String> SPAN_KINDS = List.of("cookie", "digest", "scheme", "key", "uri");

    private static final Pattern COOKIE_NAME = Pattern.compile("(?i)(?:set-)?+cookie");

    private static final String VALUE_CHAR = "(?:\\$\\{vault:<REDACTED>\\}|<REDACTED>|[^&\\s\"'<>;,])";

    /**
     * The value of a form field that another field follows. What stands between two
     * {@code &} and is no field is the rest of a value that holds one itself.
     */
    private static final Pattern VALUE_BEFORE_FIELD = Pattern.compile("(" + VALUE_CHAR + "*+)((?:&(?:<REDACTED>|[^&=\\s\"'<>;,])*+"
            + "(?:==?(?=&))?(?=&)(?<!&[" + NAME_CHARS + "&&[^\\d]]{0,60}=))*+)(?=&+[" + NAME_CHARS + "*/@]++ ?[:=])");

    /**
     * The value of the last field of a form, up to a space or the end. Not one that
     * ends in a colon: that is a name of its own, and its value comes next.
     */
    private static final Pattern VALUE_OF_LAST_FIELD = Pattern
            .compile("(" + VALUE_CHAR + "*+)((?:&(?:<REDACTED>|[^&=\\s\"'<>;,])*+)*+)(?=\\s|\\z)(?<!:)");

    /** Around the number of a credential that is taken out of a text. */
    private static final char OUT = 0xE001;
    private static final char OUT_END = 0xE002;
    /**
     * Makes what stands for it long enough for the rules that spare a short value.
     */
    private static final int OUT_OFFSET = 10_000_000;
    private static final Pattern TAKEN_OUT = Pattern.compile(OUT + "(\\d++)" + OUT_END);

    /**
     * The start of {@code scheme://user:password@host}, up to inside the password.
     */
    private static final Pattern INSIDE_URL_PASSWORD = Pattern.compile("://[^\\s/@:]*+:[^\\s@]*+$");

    private static final Pattern DIGITS = Pattern.compile("\\d{1,9}");

    /**
     * Who reads the redacted document.
     *
     * @param credentialName
     *            whether a value is a credential because of its name
     * @param secrets
     *            the plaintexts the engine put into the document
     * @param forms
     *            whether the fields of a form stay visible after a credential
     */
    private record Reader(BiPredicate<String, JsonNode> credentialName, Set<String> secrets, boolean forms) {

        static final Reader RECORD = new Reader(JsonArgumentRedactor::mayHoldCredential, Set.of(), false);

        static Reader approver(Set<String> secrets) {
            return new Reader(JsonArgumentRedactor::holdsCredential, secrets, true);
        }
    }

    private JsonArgumentRedactor() {
    }

    /**
     * The arguments of a tool call as a reader may see them, or {@code null} when
     * {@code json} is not exactly one JSON object — or holds a recognisable secret
     * as a key, which cannot be masked without changing the keys. Returned as it is
     * when there is nothing to mask.
     */
    public static String redactArguments(String json) {
        return redactDocument(json, false, Reader.approver(Set.of()));
    }

    /** {@link #redactArguments} for a copy that is stored. */
    public static String redactArgumentsForRecord(String json) {
        return redactDocument(json, false, Reader.RECORD);
    }

    /**
     * A request body as a reader may see it: value by value when it is a JSON
     * object or array, as text otherwise. In text, the fields of a form stay
     * visible after a credential.
     */
    public static String redactBody(String body) {
        return redactBody(body, Set.of());
    }

    /**
     * {@link #redactBody(String)} for a body the engine put secrets into: a value
     * that is one of them reads {@link #FROM_VAULT}. Only whole values are
     * recognised here; the caller still has to remove the plaintexts from the
     * result.
     */
    public static String redactBody(String body, Set<String> secrets) {
        Reader reader = Reader.approver(secrets);
        String redacted = redactDocument(body, true, reader);
        return redacted != null || body == null ? redacted : redactText(null, body, reader);
    }

    /**
     * Text of any kind for a reader who decides: prose with a form or a JSON
     * document in it. The text rules, except that the fields of a form stay visible
     * after a credential.
     *
     * @param secretMark
     *            what the caller already put in place of a reference to a secret;
     *            kept where it is the whole value of a form credential
     */
    public static String redactForApprover(String text, String secretMark) {
        return text == null ? null : redactText(null, text, Reader.approver(Set.of(secretMark))).replace(FROM_VAULT, secretMark);
    }

    /** {@link #redactBody} for a copy that is stored. */
    public static String redactBodyForRecord(String body) {
        return orAsText(body, redactDocument(body, true, Reader.RECORD));
    }

    /**
     * The text rules, for a reader who decides. They read a credential up to the
     * next space, so {@code api_key=…&amount=5000} lost the amount and a reviewer
     * approved a request whose other fields were hidden. So a credential in a form
     * is taken out first and masked at any length, because the rules, which spare a
     * short value, would now see where it ends. The rest is left to them: a quoted
     * credential and one in prose.
     */
    private static String redactText(String key, String text, Reader reader) {
        if (key != null && COOKIE_NAME.matcher(key).matches()) {
            return isMaskedNextTo(key, text) ? SecretRedactionFilter.REDACTED : SecretRedactionFilter.redact(text);
        }
        text = text.replace(OUT, (char) 0xFFFD).replace(OUT_END, (char) 0xFFFD);
        // the mark of an earlier pass reads like the secret it stands for
        List<String> secrets = Stream.concat(Stream.of(FROM_VAULT), reader.secrets().stream()).filter(s -> s != null && !s.isEmpty())
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
        List<String> out = new ArrayList<>();
        var rest = new StringBuilder(text.length());
        var name = NAME.matcher(text);
        List<Span> whole = spansForTheTextRules(text);
        int next = 0;
        int done = 0;
        int from = 0;
        while (name.find(from)) {
            while (next < whole.size() && whole.get(next).end() <= name.start()) {
                next++;
            }
            if (next < whole.size() && whole.get(next).start() < name.end()) {
                from = whole.get(next).end();
                continue;
            }
            from = name.end();
            String masked = null;
            int end = -1;
            boolean credential = isFormCredential(UriRedactor.decodeQueryComponent(name.group(1)), name.group(2), text, from);
            if (credential) {
                int start = from;
                var scheme = SCHEME_WORD.matcher(text).region(from, text.length());
                int value = scheme.lookingAt() ? scheme.end() : from;
                end = endOfVaultSecret(text, value, secrets);
                if (end >= 0) {
                    masked = text.substring(start, value) + FROM_VAULT;
                } else {
                    var field = VALUE_BEFORE_FIELD.matcher(text).region(value, text.length()).useTransparentBounds(true);
                    boolean found = field.lookingAt();
                    if (!found && name.start() > 0 && text.charAt(name.start() - 1) == '&' && name.group(2).equals("=")) {
                        field = VALUE_OF_LAST_FIELD.matcher(text).region(value, text.length());
                        found = field.lookingAt();
                    }
                    if (found && !(field.group().indexOf('@') >= 0 && isInsideUrlPassword(text, name.start()))) {
                        end = field.end();
                        masked = maskFormCredential(text.substring(start, value), field.group(1), secrets)
                                + field.group(2).replaceAll("&[^&]++", "&" + SecretRedactionFilter.REDACTED);
                    }
                }
            }
            if (masked != null && !holdsWalked(whole, next, end)) {
                rest.append(text, done, name.start()).append(OUT).append(OUT_OFFSET + out.size()).append(OUT_END);
                out.add(SecretRedactionFilter.redact(name.group(1)) + name.group(2) + masked);
                done = end;
                from = end;
            } else if (credential) {
                // left to the text rules, with all they read as its value: taking
                // something out of it would change where they stop
                while (from < text.length() && "\"'<>;,".indexOf(text.charAt(from)) < 0 && !Character.isWhitespace(text.charAt(from))) {
                    from++;
                }
            }
        }
        String redacted = SecretRedactionFilter.redact(rest.append(text, done, text.length()).toString());
        if (isMaskedNextTo(key, redacted)) {
            return SecretRedactionFilter.REDACTED;
        }
        return out.isEmpty()
                ? redacted
                : TAKEN_OUT.matcher(redacted).replaceAll(match -> Matcher.quoteReplacement(out.get(Integer.parseInt(match.group(1)) - OUT_OFFSET)));
    }

    /**
     * A part of a text that is left to the text rules.
     *
     * @param walked
     *            whether it may not even be part of a value that is taken out
     */
    private record Span(int start, int end, boolean walked) {
    }

    /**
     * In order, and none overlaps the one before it: one that starts inside another
     * can end later, so both become one.
     */
    private static List<Span> spansForTheTextRules(String text) {
        List<Span> spans = new ArrayList<>();
        var found = ONE_FOR_THE_TEXT_RULES.matcher(text);
        // where the last one of a kind ended, so that a run of them is read once
        int[] ends = new int[SPAN_KINDS.size()];
        int from = 0;
        while (from < text.length() && found.find(from)) {
            int kind = 0;
            while (found.start(SPAN_KINDS.get(kind)) < 0) {
                kind++;
            }
            if (found.end() > ends[kind]) {
                ends[kind] = endOfSpan(text, found.end(), SPAN_KINDS.get(kind));
            }
            var span = new Span(found.start(), ends[kind], !SPAN_KINDS.get(kind).equals("scheme"));
            Span last = spans.isEmpty() ? null : spans.getLast();
            if (last != null && span.start() < last.end()) {
                spans.set(spans.size() - 1, new Span(last.start(), Math.max(last.end(), span.end()), last.walked() || span.walked()));
            } else {
                spans.add(span);
            }
            from = found.start() + 1;
        }
        return spans;
    }

    private static int endOfSpan(String text, int from, String kind) {
        String stop = switch (kind) {
            case "cookie", "digest" -> null;
            case "uri" -> "\"'";
            case "key" -> ",;\"'\\{}[]";
            default -> ",;\"'\\{}[]&";
        };
        if (stop == null) {
            return kind.equals("cookie") ? endOfLine(text, from) : endOfDigest(text, from);
        }
        int end = from;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && stop.indexOf(text.charAt(end)) < 0) {
            end++;
        }
        return end;
    }

    /**
     * Whether something that is walked starts before {@code end}, from the span at
     * {@code next} on.
     */
    private static boolean holdsWalked(List<Span> spans, int next, int end) {
        for (int i = next; i < spans.size() && spans.get(i).start() < end; i++) {
            if (spans.get(i).walked()) {
                return true;
            }
        }
        return false;
    }

    private static int endOfLine(String text, int from) {
        int end = from;
        while (end < text.length() && text.charAt(end) != '\r' && text.charAt(end) != '\n') {
            end++;
        }
        return end;
    }

    /** A digest header goes on in the next line after, or before, a comma. */
    private static int endOfDigest(String text, int from) {
        int end = endOfLine(text, from);
        while (end < text.length()) {
            int before = end - 1;
            while (before > from && Character.isWhitespace(text.charAt(before))) {
                before--;
            }
            int after = end;
            while (after < text.length() && Character.isWhitespace(text.charAt(after))) {
                after++;
            }
            if (after >= text.length() || text.charAt(before) != ',' && text.charAt(after) != ',' && text.charAt(before) != '=') {
                return end;
            }
            end = endOfLine(text, after);
        }
        return end;
    }

    /**
     * The end of the vault secret that is the whole value at {@code start}, or -1.
     */
    private static int endOfVaultSecret(String text, int start, List<String> secrets) {
        for (String secret : secrets) {
            int end = start + secret.length();
            if (text.startsWith(secret, start) && (end == text.length() || "& \t\r\n\"'<>;,".indexOf(text.charAt(end)) >= 0)) {
                return end;
            }
        }
        return -1;
    }

    private static boolean isInsideUrlPassword(String text, int at) {
        return at > 2000 || INSIDE_URL_PASSWORD.matcher(text.substring(0, at)).find();
    }

    /**
     * More names than in JSON, where such a value is shown today: in a form it was
     * hidden whenever a credential stood before it. The same rule as for a query
     * string. Before a colon only the names the text rules know, and never
     * {@code Cookie:}, whose value holds {@code name=value} pairs.
     */
    private static boolean isFormCredential(String name, String separator, String text, int at) {
        int end = at;
        while (end < text.length() && end - at < 10 && Character.isDigit(text.charAt(end))) {
            end++;
        }
        String digits = text.substring(at, end);
        boolean number = DIGITS.matcher(digits).matches() && (end == text.length() || text.charAt(end) == '&');
        if (holdsCredential(name, number ? IntNode.valueOf(Integer.parseInt(digits)) : TextNode.valueOf(""))) {
            return true;
        }
        String plain = withoutSeparators(name);
        return separator.indexOf('=') >= 0 && CREDENTIAL_WORDS.stream().noneMatch(plain::contains)
                && (SHORT_CREDENTIAL.contains(plain) || OTHER_CREDENTIAL.matcher(plain).find() || UriRedactor.isSensitiveHeaderName(name));
    }

    /** Masked at any length: the text rules never saw where the value ends. */
    private static String maskFormCredential(String scheme, String value, List<String> secrets) {
        if (value.isEmpty() || value.equals(FROM_VAULT)) {
            return scheme + value;
        }
        if (secrets.contains(UriRedactor.decodeQueryComponent(value))) {
            return scheme + FROM_VAULT;
        }
        return scheme + (value.length() < 8 ? SecretRedactionFilter.REDACTED : SecretRedactionFilter.maskCredentialValue(value));
    }

    /** {@code value} as {@link #FROM_VAULT}, or null when it is not one secret. */
    private static String fromVault(String value, Reader reader) {
        if (reader.secrets().isEmpty()) {
            return null;
        }
        if (reader.secrets().contains(value)) {
            return FROM_VAULT;
        }
        var parts = SCHEME_AND_SECRET.matcher(value);
        return parts.matches() && parts.group(1) != null && reader.secrets().contains(parts.group(2)) ? parts.group(1) + FROM_VAULT : null;
    }

    private static boolean isFromVault(String value) {
        var parts = SCHEME_AND_SECRET.matcher(value);
        return parts.matches() && parts.group(2).equals(FROM_VAULT);
    }

    private static String orAsText(String body, String redacted) {
        return redacted != null ? redacted : SecretRedactionFilter.redact(body);
    }

    private static String redactDocument(String json, boolean arrayAllowed, Reader reader) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode document = STRICT.readTree(json);
            if (document == null || !(document.isObject() || arrayAllowed && document.isArray())) {
                return null;
            }
            boolean[] changed = {false};
            JsonNode redacted = redactNode(null, document, false, reader, changed);
            if (redacted == null) {
                return null;
            }
            return changed[0] ? STRICT.writeValueAsString(redacted) : json;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** The redacted copy of {@code node}; null when one of its keys is a secret. */
    private static JsonNode redactNode(String key, JsonNode node, boolean credential, Reader reader,
                                       boolean[] changed) {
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
                JsonNode child = redactNode(name, field.getValue(), credential || reader.credentialName().test(name, field.getValue()), reader,
                        changed);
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
                JsonNode child = redactNode(key, item, credential, reader, changed);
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
        String redacted = redactValue(key, value, credential, reader);
        if (redacted.equals(value)) {
            return node;
        }
        changed[0] = true;
        return TextNode.valueOf(redacted);
    }

    private static String redactValue(String key, String value, boolean credential, Reader reader) {
        String fromVault = fromVault(value, reader);
        if (fromVault != null) {
            return fromVault;
        }
        if (credential && reader.forms() && isFromVault(value)) {
            return value;
        }
        if (!credential && reader.forms()) {
            return redactText(key, value, reader);
        }
        String redacted = SecretRedactionFilter.redact(credential ? SecretRedactionFilter.maskCredentialValue(value) : value);
        // Asked about the masked value too: what is left of it can still be masked
        // because of the name, and a second pass must change nothing.
        return isMaskedNextTo(key, redacted) ? SecretRedactionFilter.REDACTED : redacted;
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
