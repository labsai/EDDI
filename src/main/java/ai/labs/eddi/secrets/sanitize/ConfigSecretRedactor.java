/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one read-redaction every configuration store applies before it hands a
 * document to a caller who is not an {@code eddi-admin}.
 * <p>
 * <h3>Why it exists</h3> Editors author configurations, but the credentials in
 * them are the administrator's: {@code /secretstore/secrets} is admin-only and
 * the Manager never shows a vault value. A store that returns a plaintext
 * literal verbatim undoes that — an editor who could not read the vault reads
 * the key straight out of an LLM, MCP, channel, RAG or httpcalls document
 * instead. The LLM store was the first to redact (L12 of the 2026-10-15
 * review); the 2026-10-17 review (M1) found the same literal readable in every
 * other kind of document, and in the LLM fields that fix did not reach. One
 * shared walk replaces the per-store patches, so a new credential field in any
 * of them is covered by the same rules rather than by whoever remembers to add
 * it.
 * <p>
 * <h3>What is redacted</h3>
 * <ul>
 * <li>a string under a <b>credential-named field</b> ({@code apiKey},
 * {@code botToken}, {@code signingSecret}, {@code password},
 * {@code clientSecret}, {@code connectionString}, … — see
 * {@link #isCredentialName}) is replaced whole by {@link #REDACTED};</li>
 * <li>inside a <b>header map</b> (a field whose name ends in {@code headers}),
 * a header named like a credential ({@code Authorization}, {@code X-Api-Key},
 * {@code Ocp-Apim-Subscription-Key}, {@code Cookie}) is replaced whole; any
 * other header value is shape-scanned;</li>
 * <li>inside a <b>query-parameter map</b>, a credential-named parameter is
 * replaced whole and any other is shape-scanned;</li>
 * <li>a <b>URL</b> (anything carrying {@code ://}, and every field called
 * {@code path}, {@code url} or {@code uri}) has its userinfo password and its
 * credential-named query values replaced, and the rest shape-scanned;</li>
 * <li>a field called <b>{@code body}</b> is shape-scanned by
 * {@link SecretRedactionFilter}, the same scan approval cards and logs
 * use.</li>
 * </ul>
 * In-string replacements use {@link #IN_STRING_REDACTED} so the surrounding URL
 * or body stays readable and a write that echoes it is still refused.
 * <p>
 * <h3>What is never redacted</h3> A reference — {@code ${vault:…}},
 * {@code ${vars:…}}, {@code ${connection:…}}, {@code ${caller:…}} — and a
 * template ({@code {properties.apiKey}}) are pointers, not secrets; an editor
 * needs to see which key a config uses. A value made only of references plus an
 * authorization-scheme word ({@code "Bearer ${vault:k}"}) passes too. Whatever
 * is left after the references are removed is judged on its own, so
 * {@code "sk-live-… ${vault:k}"} is still a literal.
 * <p>
 * <h3>Round trip</h3> A redacted document that an editor saves back carries the
 * marker in place of the literal, which then fails at the provider rather than
 * silently keeping the old value. The store does not merge the stored literal
 * back on write on purpose: the editor could move the marker next to a host of
 * their choosing and have the server fill in the secret for them — the H1
 * exfiltration with extra steps.
 * <p>
 * Stateless and static, like {@link UriRedactor}; the stored object is never
 * touched, because a store may hand out a cached instance.
 */
public final class ConfigSecretRedactor {

    /**
     * What a non-administrator reads in place of a whole plaintext credential. It
     * is not a key, so a document echoed back with it fails at the provider rather
     * than quietly keeping the literal.
     */
    public static final String REDACTED = "<redacted: a plaintext credential - an eddi-admin must move it into the vault and reference it as ${vault:...}>";

    /**
     * The marker written inside a URL, header or body value. Deliberately not
     * {@link SecretRedactionFilter#REDACTED}: that one appears in logs and approval
     * cards, and could legitimately be quoted in a prompt or output template. This
     * one shares {@link #MARKER_PREFIX} with {@link #REDACTED}, so a write that
     * carries either can be recognised and refused.
     */
    public static final String IN_STRING_REDACTED = "<redacted: credential>";

    /**
     * What both markers begin with. A document being written that contains it
     * anywhere was read through a redacted view and must not be stored — see
     * {@link #markerPaths}.
     */
    public static final String MARKER_PREFIX = "<redacted: ";

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    /**
     * A reference ({@code ${vault:…}}, {@code ${vars.x}}, …) or a Qute template
     * ({@code {properties.key}}). The template arm requires a letter or underscore
     * after the brace, so {@code hunter{2}} is not mistaken for one. Possessive
     * classes bounded by a literal brace: linear on any input.
     */
    private static final Pattern REFERENCE_OR_TEMPLATE = Pattern.compile("\\$\\{[^{}]*+}|\\{[A-Za-z_][^{}]*+}");

    /** Splits a reference remainder into words for the scaffolding test. */
    private static final Pattern NON_WORD = Pattern.compile("[^A-Za-z0-9-]++");

    /**
     * Words that may sit beside a reference in a credential field: {@code "Bearer
     * ${vault:k}"}, {@code "Basic ${vault:u}:${vault:p}"}.
     */
    private static final Set<String> SCHEME_WORDS = Set.of("bearer", "basic", "digest", "token", "bot", "apikey", "api-key", "key", "ssws",
            "oauth", "negotiate", "hmac");

    /**
     * Whole (normalized) names that hold a credential wherever they appear.
     * Package-visible, with the two lists below, for the parity test that holds
     * {@link SecretScrubber} (the export) to at least these rules.
     */
    static final Set<String> CREDENTIAL_NAMES = Set.of("apikey", "apikeys", "token", "secret", "secrets", "password", "passwd", "pwd",
            "passphrase", "credential", "credentials", "authorization", "connectionstring", "nonazureapikey", "secretaccesskey", "privatekey",
            "clientsecret", "signingsecret", "privatekeypem");

    /**
     * Name endings that mark a credential. {@code token} is matched SINGULAR only:
     * {@code maxTokens}, {@code thinkingBudgetTokens} and every other count of
     * tokens ends in {@code tokens}, while {@code botToken}, {@code accessToken}
     * and {@code authToken} end in {@code token}.
     */
    static final List<String> CREDENTIAL_SUFFIXES = List.of("apikey", "token", "secret", "password", "passwd", "passphrase",
            "privatekey", "secretkey", "credential", "credentials");

    /** A first word that turns a credential noun into a quantity of them. */
    private static final Set<String> QUANTITY_WORDS = Set.of("max", "min", "num", "number", "total", "budget", "count");

    /** Query-parameter names that carry a credential beyond the header rule. */
    static final Set<String> CREDENTIAL_QUERY_NAMES = Set.of("key", "sig", "signature", "subscriptionkey", "accesskey",
            "appkey", "licensekey", "clientkey", "signingkey");

    /**
     * Model-parameter maps whose literals are judged by the stricter save-time rule
     * ({@code ServiceJudgeValidation}): any name ending in {@code key} —
     * {@code accessKey}, {@code secretAccessKey}, {@code subscriptionKey} — is a
     * credential there, because model builders name their credentials that way.
     * Container patterns, {@code []} for any array index. Only these maps: in an
     * LLM task's parameters the same rule would hide {@code promptCacheKey}.
     */
    public static final Set<String> KEY_NAMED_CREDENTIAL_PATHS = Set.of("userMemoryConfig.dream.parameters",
            "lessonConfig.consolidation.parameters", "phases[].convergence.service.parameters");

    /** Field names whose string value is a URL or a path with a query. */
    private static final Set<String> URL_FIELD_NAMES = Set.of("path", "url", "uri");

    /**
     * {@code scheme://} near the start of a value. The scheme class admits
     * {@code :} ({@code jdbc:postgresql://}), so it cannot be possessive; it is
     * bounded instead, which caps the backtracking at forty steps.
     */
    private static final Pattern HAS_SCHEME = Pattern.compile("^\\s*+[A-Za-z][A-Za-z0-9+.:-]{0,40}://");

    /**
     * Sentinels that stand in for a reference while a value is scanned, so a scan
     * built for resolved requests (which redacts a {@code ${vault:…}}) never eats
     * the pointer. Private-use code points, so they collide with nothing a config
     * holds.
     */
    private static final char SENTINEL_OPEN = '';
    private static final char SENTINEL_CLOSE = '';
    private static final Pattern SENTINEL = Pattern.compile(SENTINEL_OPEN + "([0-9]{1,6}+)" + SENTINEL_CLOSE);

    private ConfigSecretRedactor() {
    }

    /**
     * A copy of {@code config} with every plaintext credential redacted, or
     * {@code config} itself when there is none.
     *
     * @param skippedPaths
     *            container paths, with {@code []} for any array index (for example
     *            {@code httpCalls[].parameters}), whose content is not
     *            configuration at all — the tool-parameter descriptions of an
     *            httpcall, keyed by names such as {@code token} — and is left alone
     */
    public static <T> T redact(T config, Class<T> type, Set<String> skippedPaths) {
        if (config == null) {
            return null;
        }
        JsonNode tree = MAPPER.valueToTree(config);
        List<String> found = new ArrayList<>();
        walk(tree, "", "", null, skippedPaths == null ? Set.of() : skippedPaths, found, true);
        if (found.isEmpty()) {
            return config;
        }
        try {
            return MAPPER.treeToValue(tree, type);
        } catch (JsonProcessingException e) {
            // A document that serialized a moment ago must deserialize; if it does
            // not, failing the read is the safe answer — never the unredacted copy.
            throw new IllegalStateException("Could not rebuild the redacted " + type.getSimpleName() + ": " + e.getOriginalMessage(), e);
        }
    }

    /** {@link #redact(Object, Class, Set)} with nothing skipped. */
    public static <T> T redact(T config, Class<T> type) {
        return redact(config, type, Set.of());
    }

    /**
     * {@link #redact(Object, Class, Set)} for a document held as a JSON string —
     * the content of an upgrade or sync preview. Returns {@code json} itself when
     * nothing in it is a credential, and keeps its indentation otherwise. Text that
     * is not a JSON document is shape-scanned by {@link SecretRedactionFilter}
     * instead; it is never returned as it came.
     */
    public static String redactJson(String json, Set<String> skippedPaths) {
        if (json == null || json.isBlank()) {
            return json;
        }
        JsonNode tree;
        try {
            tree = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            return SecretRedactionFilter.redact(json);
        }
        List<String> found = new ArrayList<>();
        walk(tree, "", "", null, skippedPaths == null ? Set.of() : skippedPaths, found, true);
        if (found.isEmpty()) {
            return json;
        }
        try {
            return json.indexOf('\n') >= 0
                    ? MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(tree)
                    : MAPPER.writeValueAsString(tree);
        } catch (JsonProcessingException e) {
            return tree.toString();
        }
    }

    /**
     * Where {@code config} holds a plaintext credential, as paths such as
     * {@code tasks[0].parameters.apiKey} — for a write-time warning. Never the
     * value.
     */
    public static List<String> plaintextSecretPaths(Object config, Set<String> skippedPaths) {
        List<String> found = new ArrayList<>();
        if (config == null) {
            return found;
        }
        walk(MAPPER.valueToTree(config), "", "", null, skippedPaths == null ? Set.of() : skippedPaths, found, false);
        return found;
    }

    private static void walk(JsonNode node, String path, String pattern, String containerName, Set<String> skipped, List<String> found,
                             boolean rewrite) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                String name = field.getKey();
                String childPath = path.isEmpty() ? name : path + "." + name;
                String childPattern = pattern.isEmpty() ? name : pattern + "." + name;
                if (skipped.contains(childPattern)) {
                    continue;
                }
                JsonNode value = field.getValue();
                if (value.isTextual()) {
                    String replacement = KEY_NAMED_CREDENTIAL_PATHS.contains(pattern) && isKeyNamedLiteral(name, value.asText())
                            ? REDACTED
                            : judge(name, containerName, value.asText());
                    if (replacement != null) {
                        found.add(childPath);
                        if (rewrite) {
                            field.setValue(new TextNode(replacement));
                        }
                    }
                } else {
                    walk(value, childPath, childPattern, name, skipped, found, rewrite);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode element = array.get(i);
                String childPath = path + "[" + i + "]";
                if (element.isTextual()) {
                    // An element has no name of its own; it is judged by the array's —
                    // "apiKeys": ["sk-…"] is a list of credentials.
                    String replacement = judge(containerName, null, element.asText());
                    if (replacement != null) {
                        found.add(childPath);
                        if (rewrite) {
                            array.set(i, new TextNode(replacement));
                        }
                    }
                } else {
                    walk(element, childPath, pattern + "[]", containerName, skipped, found, rewrite);
                }
            }
        }
    }

    /** Whether a read hides (part of) the value of a field of this name. */
    public static boolean isHidden(String name, String value) {
        return judge(name, null, value) != null;
    }

    /**
     * What one string becomes, or {@code null} to leave it as it is.
     *
     * @param name
     *            the field (or map key) the value sits under
     * @param containerName
     *            the name of the enclosing object, which says whether this is a
     *            header or a query-parameter map
     */
    static String judge(String name, String containerName, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String container = containerName == null ? "" : normalize(containerName);
        if (container.endsWith("headers")) {
            if (isCredentialHeaderName(name)) {
                return isLiteral(value) ? REDACTED : null;
            }
            return changedOrNull(value, scanText(value));
        }
        if (container.endsWith("queryparams")) {
            if (isCredentialQueryName(name)) {
                return isLiteral(value) ? REDACTED : null;
            }
            return changedOrNull(value, scanText(value));
        }
        if (isCredentialName(name)) {
            return isLiteral(value) ? REDACTED : null;
        }
        String normalizedName = name == null ? "" : normalize(name);
        if (normalizedName.endsWith("headers") || normalizedName.endsWith("queryparams")) {
            // A header or query map stored as a JSON string, e.g. an LLM task's
            // customHeaders / customQueryParams. Under a name that is neither a
            // credential name nor a map container, its Authorization entry was
            // returned to every reader as written.
            return judgeEmbeddedMap(name, value);
        }
        if (HAS_SCHEME.matcher(value).find() || URL_FIELD_NAMES.contains(normalizedName) || normalizedName.endsWith("url")) {
            return changedOrNull(value, redactUrl(value));
        }
        if ("body".equals(normalizedName)) {
            String scanned = scanText(value);
            String structured = maskCredentialFieldsOfJsonBody(scanned);
            return changedOrNull(value, structured != null ? structured : scanned);
        }
        return null;
    }

    /**
     * A request body that is one JSON document, with every literal under a
     * credential-named field masked whole — or {@code null} when the body is not
     * JSON or has no such field.
     * <p>
     * The shape scan above keeps values shorter than eight characters legible,
     * which suits prose and log lines: there a short value after "token" is mostly
     * not one. In a body the field name is structure, not prose, so
     * {@code {"password": "hunter2"}} is a password however short, and the scan
     * returned it to every editor as written.
     */
    private static String maskCredentialFieldsOfJsonBody(String body) {
        JsonNode tree = jsonBody(body);
        if (tree == null || !maskCredentialFields(tree, null)) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(tree);
        } catch (JsonProcessingException e) {
            // Cannot happen for a tree just parsed; never hand the original back.
            return REDACTED;
        }
    }

    /** The body as one JSON object or array, or {@code null} when it is not. */
    private static JsonNode jsonBody(String body) {
        return jsonBody(body, MAPPER.readerFor(JsonNode.class));
    }

    private static JsonNode jsonBody(String body, ObjectReader reader) {
        String trimmed = body.strip();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return null;
        }
        try {
            // One document only: a re-serialized prefix would drop whatever follows it.
            return reader.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(trimmed);
        } catch (JsonProcessingException notOneDocument) {
            return null;
        }
    }

    /**
     * Masks, in place, every literal string under a credential-named field (or in a
     * credential-named array) at any depth. A value the shape scan already marked
     * is left as it is.
     */
    private static boolean maskCredentialFields(JsonNode node, String name) {
        boolean changed = false;
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                JsonNode value = field.getValue();
                // A number or boolean too: {"password": 1234} is sent as the password,
                // and the shape scan, which reads only quoted values, never sees it.
                if (isScalar(value)) {
                    if (isMaskableCredential(field.getKey(), value.asText())) {
                        field.setValue(new TextNode(REDACTED));
                        changed = true;
                    }
                } else if (maskCredentialFields(value, field.getKey())) {
                    changed = true;
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode element = array.get(i);
                if (isScalar(element)) {
                    if (isMaskableCredential(name, element.asText())) {
                        array.set(i, new TextNode(REDACTED));
                        changed = true;
                    }
                } else if (maskCredentialFields(element, name)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** A string, number or boolean — anything but a container or null. */
    private static boolean isScalar(JsonNode node) {
        return node.isValueNode() && !node.isNull();
    }

    /** A value the shape scan already marked is left as it is. */
    static boolean isMaskableCredential(String name, String value) {
        return !value.isBlank() && !value.contains(MARKER_PREFIX) && !SecretRedactionFilter.REDACTED.equals(value) && isCredentialName(name)
                && isLiteral(value);
    }

    /**
     * A header or query-parameter map serialized into one string value: each entry
     * judged as if it sat in a real {@code headers} / {@code queryParams} object. A
     * value that is not a JSON object is shape-scanned as free text instead.
     */
    private static String judgeEmbeddedMap(String name, String value) {
        JsonNode parsed = null;
        if (value.stripLeading().startsWith("{")) {
            try {
                parsed = MAPPER.readTree(value);
            } catch (JsonProcessingException notJson) {
                // Fall through to the free-text scan.
            }
        }
        if (!(parsed instanceof ObjectNode embedded)) {
            return changedOrNull(value, scanText(value));
        }
        boolean changed = false;
        for (Iterator<Map.Entry<String, JsonNode>> fields = embedded.fields(); fields.hasNext();) {
            Map.Entry<String, JsonNode> entry = fields.next();
            // A number or boolean too, judged as the text the request builder sends it
            // as: {"X-Api-Key": 12345678} is a credential however it is spelled.
            if (!entry.getValue().isValueNode() || entry.getValue().isNull()) {
                continue;
            }
            String replacement = judge(entry.getKey(), name, entry.getValue().asText());
            if (replacement != null) {
                entry.setValue(new TextNode(replacement));
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(embedded);
        } catch (JsonProcessingException e) {
            // Cannot happen for a tree just parsed; never hand the original back.
            return REDACTED;
        }
    }

    private static String changedOrNull(String original, String redacted) {
        return redacted.equals(original) ? null : redacted;
    }

    /**
     * Whether a value in a credential field is a literal rather than references,
     * templates and scheme words.
     * <p>
     * Scheme words are scaffolding only <em>beside</em> a reference: a value with
     * no reference at all is the credential itself, whatever it spells
     * ({@code "token"} included). And only ASCII words, whitespace and the
     * separators a scheme uses ({@code Basic ${vault:u}:${vault:p}}) count as
     * scaffolding: a password made of symbols or non-ASCII letters splits into no
     * word, and used to be left in clear for that reason alone.
     */
    public static boolean isLiteral(String value) {
        Matcher references = REFERENCE_OR_TEMPLATE.matcher(value);
        if (!references.find()) {
            return true;
        }
        String remainder = references.replaceAll(" ");
        for (String word : NON_WORD.split(remainder)) {
            if (!word.isEmpty() && !SCHEME_WORDS.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        for (int i = 0; i < remainder.length(); i++) {
            char c = remainder.charAt(i);
            boolean scaffolding = Character.isWhitespace(c) || (c < 128 && (Character.isLetterOrDigit(c) || c == '-')) || c == ':'
                    || c == ',' || c == ';' || c == '=';
            if (!scaffolding) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a field or map key names a credential. Separators and case are
     * ignored, a plural {@code tokens} is a count rather than a credential, and a
     * name whose first word is a quantity ({@code maxToken}) is a number.
     */
    static boolean isCredentialName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String normalized = normalize(name);
        if (CREDENTIAL_NAMES.contains(normalized)) {
            return true;
        }
        for (String suffix : CREDENTIAL_SUFFIXES) {
            if (normalized.endsWith(suffix) && !startsWithQuantity(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a header's name says it carries a credential: the shared header rule,
     * plus any name ending in {@code key} ({@code X-Api-Key},
     * {@code Ocp-Apim-Subscription-Key}, Azure OpenAI's {@code api-key}) and
     * {@code Cookie}.
     */
    static boolean isCredentialHeaderName(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        return UriRedactor.isSensitiveHeaderName(name) || normalized.endsWith("key") || "cookie".equals(normalized);
    }

    /**
     * Header names that end in "key" without carrying a credential: their values
     * are kept visible on the runtime path, where an approver may need to see them.
     */
    private static final Set<String> BENIGN_KEY_HEADER_NAMES = Set.of("idempotencykey");

    /**
     * {@link #isCredentialHeaderName} for the runtime request record — what is
     * stored in conversation memory and shown to an approver — less the
     * {@link #BENIGN_KEY_HEADER_NAMES}.
     * <p>
     * The runtime path used only {@link UriRedactor#isSensitiveHeaderName}, which
     * has no "ends in key" rule, so a literal {@code Ocp-Apim-Subscription-Key},
     * {@code X-Functions-Key} or {@code DD-APPLICATION-KEY} value was stored in
     * memory in plaintext and returned by the detailed conversation view (m08-2),
     * while config reads and exports already redacted it.
     */
    public static boolean isRuntimeCredentialHeaderName(String name) {
        return isCredentialHeaderName(name) && !BENIGN_KEY_HEADER_NAMES.contains(normalize(name));
    }

    /**
     * Whether a value in a {@linkplain #KEY_NAMED_CREDENTIAL_PATHS key-named
     * credential map} is a literal credential: its name ends in {@code key} and it
     * is not only references and scheme words.
     */
    static boolean isKeyNamedLiteral(String name, String value) {
        return name != null && value != null && !value.isBlank() && !value.contains(MARKER_PREFIX) && normalize(name).endsWith("key")
                && isLiteral(value);
    }

    /** Whether a query parameter's name says it carries a credential. */
    static boolean isCredentialQueryName(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        return UriRedactor.isSensitiveHeaderName(name) || CREDENTIAL_QUERY_NAMES.contains(normalized) || normalized.endsWith("apikey");
    }

    private static boolean startsWithQuantity(String name) {
        List<String> words = UriRedactor.splitWords(name);
        return !words.isEmpty() && QUANTITY_WORDS.contains(words.get(0));
    }

    private static String normalize(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString();
    }

    /**
     * {@link SecretRedactionFilter#redact} over free text, with every reference and
     * template held aside so the scan cannot take a pointer for a value.
     */
    static String scanText(String value) {
        Masked masked = mask(value);
        return masked.unmask(filter(masked.text()));
    }

    /**
     * A URL or a path with a query: the userinfo password and every
     * credential-named query value are replaced, and the rest is shape-scanned.
     * References and templates are kept wherever they sit.
     */
    static String redactUrl(String value) {
        Masked masked = mask(value);
        String text = masked.text();
        String fragment = "";
        int hash = text.indexOf('#');
        if (hash >= 0) {
            fragment = filter(text.substring(hash));
            text = text.substring(0, hash);
        }
        String query = null;
        int question = text.indexOf('?');
        if (question >= 0) {
            query = text.substring(question + 1);
            text = text.substring(0, question);
        }
        StringBuilder out = new StringBuilder(value.length());
        out.append(redactBeforeQuery(text));
        if (query != null) {
            out.append('?');
            String[] pairs = query.split("&", -1);
            for (int i = 0; i < pairs.length; i++) {
                if (i > 0) {
                    out.append('&');
                }
                out.append(redactQueryPair(pairs[i]));
            }
        }
        out.append(fragment);
        return masked.unmask(out.toString());
    }

    private static String redactBeforeQuery(String text) {
        int scheme = text.indexOf("://");
        if (scheme < 0) {
            return filter(text);
        }
        int authorityStart = scheme + 3;
        int pathStart = text.indexOf('/', authorityStart);
        String authority = pathStart < 0 ? text.substring(authorityStart) : text.substring(authorityStart, pathStart);
        String path = pathStart < 0 ? "" : text.substring(pathStart);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            String userInfo = authority.substring(0, at);
            int colon = userInfo.indexOf(':');
            if (colon >= 0) {
                String password = userInfo.substring(colon + 1);
                // In user:password@host the second half is a credential by definition
                // (RFC 3986 §3.2.1); only a pure reference survives.
                if (!password.isEmpty() && !isOnlySentinels(password)) {
                    userInfo = userInfo.substring(0, colon + 1) + IN_STRING_REDACTED;
                }
            }
            authority = userInfo + authority.substring(at);
        }
        return text.substring(0, authorityStart) + authority + filter(path);
    }

    private static String redactQueryPair(String pair) {
        int eq = pair.indexOf('=');
        if (eq < 0) {
            return filter(pair);
        }
        String name = pair.substring(0, eq);
        String rawValue = pair.substring(eq + 1);
        if (rawValue.isEmpty() || isOnlySentinels(rawValue)) {
            return pair;
        }
        // Judged decoded: a server decodes the name before reading it, so
        // %61pi_key is api_key and must not slip past the name rule.
        if (isCredentialQueryName(name) || isCredentialQueryName(UriRedactor.decodeQueryComponent(name))) {
            return name + "=" + IN_STRING_REDACTED;
        }
        String decoded = rawValue;
        try {
            decoded = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
            // Scan the raw form rather than skip the check.
        }
        return SecretRedactionFilter.redact(decoded).equals(decoded) ? pair : name + "=" + IN_STRING_REDACTED;
    }

    /**
     * {@link SecretRedactionFilter#redact}, with whatever it replaced restated in
     * {@link #IN_STRING_REDACTED}.
     */
    private static String filter(String text) {
        String redacted = SecretRedactionFilter.redact(text);
        return redacted.equals(text) ? text : redacted.replace(SecretRedactionFilter.REDACTED, IN_STRING_REDACTED);
    }

    /**
     * The literals of one configured httpcall that a configuration read hides — the
     * by-value half of redacting what is recorded about the executed request.
     *
     * @param values
     *            the literals distinctive enough to be searched for inside other
     *            text ({@link #isSearched}): removed from the request record, the
     *            approval preview, the log line and a response that echoes them,
     *            like a vault plaintext
     * @param queryNames
     *            the (decoded) names of the query parameters whose configured value
     *            is hidden; their value is hidden by position, whatever its length
     * @param credentials
     *            where a literal sits that may be a credential, however short
     *            ({@link #isCredentialLiteral})
     */
    public record RequestLiterals(Set<String> values, Set<String> queryNames, Set<String> credentials) {

        /** Whether the request carries a literal that must stay with its host. */
        public boolean holdsCredential() {
            return !credentials.isEmpty();
        }
    }

    /** A shorter literal is hidden by its position only. */
    private static final int MIN_SEARCHED_LITERAL = 4;

    /** From this length on a literal need not mix letters with something else. */
    private static final int MIN_DISTINCTIVE_LITERAL = 8;

    /** {@code customer}, {@code Vienna}, {@code customerId}; not {@code AbCdEf}. */
    private static final String WORD = "(?:[A-Z]{2,12}+(?![a-z])|[A-Za-z]?[a-z]{2,}+(?:[A-Z][a-z]{2,}+)*+(?:Id)?+)";

    /** A value such as {@code customer_id}: words, not key material. */
    private static final Pattern PLAIN_WORDS = Pattern.compile(WORD + "(?:[ ._-]" + WORD + ")*+");

    private static final int MAX_PLAIN_WORDS = 24;

    private static final Pattern DIGITS = Pattern.compile("[0-9]++");

    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^A-Za-z0-9]++");

    /**
     * One token and a space in front of a reference or template: an authorization
     * scheme, whichever it is ({@code DeepL-Auth-Key ${vault:k}},
     * {@code GenieKey …}), unless it is key material ({@link #hasKeyLikeRun}).
     */
    private static final Pattern LEADING_SCHEME = Pattern.compile("^\\s*+([^\\s{}$]{1,24}+)\\s++(?=\\$?\\{)");

    /** Separates the literal parts of a value such as a {@code Digest} header. */
    private static final Pattern PART_SEPARATOR = Pattern.compile("[\\s\"',;]++");

    private static final Pattern NAME_BEFORE_VALUE = Pattern.compile("^[A-Za-z_][A-Za-z0-9_-]*+=");

    /**
     * What is written into a credential field of a server that wants none. Sent to
     * another host it gives nothing away.
     */
    private static final Set<String> PLACEHOLDERS = Set.of("none", "null", "dummy", "empty", "unused", "not-needed", "not_needed", "no-key",
            "no-key-required", "sk-no-key-required", "ollama", "lm-studio", "n/a", "na", "x", "xxx", "-");

    /**
     * Every literal of a configured request that {@link #judge} hides from a reader
     * of the configuration, judged by the same methods. The runtime exemption of
     * {@link #isRuntimeCredentialHeaderName} applies: an {@code Idempotency-Key} is
     * shown to an approver on purpose.
     *
     * @param url
     *            the configured target, before templating
     */
    public static RequestLiterals requestLiterals(String url, Map<String, String> headers, Map<String, String> queryParams, String body) {
        RequestLiterals found = new RequestLiterals(new HashSet<>(), new HashSet<>(), new HashSet<>());
        if (url != null) {
            collectUrlLiterals(url, found);
        }
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (value == null || value.isBlank()) {
                    return;
                }
                if (isRuntimeCredentialHeaderName(name)) {
                    addLiteral(name, value, found);
                } else if (!isCredentialHeaderName(name)) {
                    addReplacedParts(value, scanText(value), found);
                }
            });
        }
        if (queryParams != null) {
            queryParams.forEach((name, value) -> {
                if (value == null || value.isBlank()) {
                    return;
                }
                if (!isCredentialQueryName(name)) {
                    addReplacedParts(value, scanText(value), found);
                } else if (isLiteral(value)) {
                    found.queryNames().add(name);
                    addLiteral(name, value, found);
                }
            });
        }
        if (body != null && !body.isBlank()) {
            addReplacedParts(body, scanText(body), found);
            JsonNode tree = jsonBody(body);
            if (tree != null) {
                collectBodyLiterals(tree, null, found);
            }
        }
        return found;
    }

    private static void collectUrlLiterals(String url, RequestLiterals found) {
        Masked masked = mask(url);
        String text = masked.text();
        int hash = text.indexOf('#');
        if (hash >= 0) {
            text = text.substring(0, hash);
        }
        int question = text.indexOf('?');
        String beforeQuery = question < 0 ? text : text.substring(0, question);
        addReplacedParts(beforeQuery, redactBeforeQuery(beforeQuery), found);
        if (question < 0) {
            return;
        }
        for (String pair : text.substring(question + 1).split("&", -1)) {
            if (redactQueryPair(pair).equals(pair)) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                addReplacedParts(pair, redactQueryPair(pair), found);
                continue;
            }
            String name = UriRedactor.decodeQueryComponent(masked.unmask(pair.substring(0, eq)));
            String raw = masked.unmask(pair.substring(eq + 1));
            found.queryNames().add(name);
            // The URI carries it as written, the query map and an echo decoded.
            addLiteral(name, raw, found);
            addLiteral(name, UriRedactor.decodeQueryComponent(raw), found);
        }
    }

    private static void collectBodyLiterals(JsonNode node, String name, RequestLiterals found) {
        if (node instanceof ObjectNode object) {
            object.properties().forEach(field -> collectBodyLiterals(field.getValue(), field.getKey(), found));
        } else if (node instanceof ArrayNode array) {
            array.forEach(element -> collectBodyLiterals(element, name, found));
        } else if (isScalar(node) && isMaskableCredential(name, node.asText())) {
            addLiteral(name, node.asText(), found);
        }
    }

    /**
     * Notes a hidden literal: as a credential when it may be one
     * ({@link #isCredentialLiteral}), and the parts of it that can be searched for
     * ({@link #isSearched}).
     */
    private static void addLiteral(String name, String value, RequestLiterals found) {
        if (!isCredentialLiteral(name, value)) {
            return;
        }
        found.credentials().add(name);
        if (REFERENCE_OR_TEMPLATE.matcher(value).find()) {
            // Sent rendered, so only the literal parts are known.
            found.values().addAll(searchedParts(name, value));
            return;
        }
        String literal = value.strip();
        if (isCookie(name)) {
            found.values().add(literal);
            for (String cookie : literal.split(";")) {
                String cookieValue = cookie.substring(cookie.indexOf('=') + 1).strip();
                if (isSearched(cookie.substring(0, Math.max(0, cookie.indexOf('='))), cookieValue)) {
                    found.values().add(cookieValue);
                }
            }
            return;
        }
        if (isSearched(name, literal)) {
            found.values().add(literal);
        }
        // "Bearer <token>": an echo quotes the token without its scheme.
        String token = literal.substring(literal.lastIndexOf(' ') + 1);
        if (token.length() >= MIN_DISTINCTIVE_LITERAL && isSearched(name, token)) {
            found.values().add(token);
        }
    }

    /**
     * Whether a configured value a read hides holds a literal that must not reach
     * another host. Not one: a {@linkplain #PLACEHOLDERS placeholder}, plain words
     * under a name that only ends in "key" or the like ({@code ?key=customer_id}),
     * and text around a reference or template that is no key material: a scheme, a
     * prefix, a separator.
     */
    public static boolean holdsCredential(String name, String value) {
        if (value == null || !isHidden(name, value)) {
            return false;
        }
        if (isCredentialName(name)) {
            return isCredentialLiteral(name, value);
        }
        String normalized = normalize(name);
        if (!normalized.endsWith("headers") && !normalized.endsWith("queryparams")) {
            return true; // a URL or body, of which the read hides the credential only
        }
        JsonNode map = jsonBody(value);
        if (!(map instanceof ObjectNode entries)) {
            return true;
        }
        for (Map.Entry<String, JsonNode> entry : entries.properties()) {
            String text = entry.getValue().asText();
            if (isScalar(entry.getValue()) && judge(entry.getKey(), name, text) != null && isCredentialLiteral(entry.getKey(), text)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCredentialLiteral(String name, String value) {
        String literal = value.strip();
        if (literal.isEmpty() || PLACEHOLDERS.contains(literal.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (REFERENCE_OR_TEMPLATE.matcher(literal).find()) {
            return isLiteral(literal) && !searchedParts(name, literal).isEmpty();
        }
        if (isCookie(name)) {
            for (String cookie : literal.split(";")) {
                int eq = cookie.indexOf('=');
                String cookieName = eq < 0 ? "" : cookie.substring(0, eq).strip();
                String cookieValue = cookie.substring(eq + 1).strip();
                if (!cookieValue.isEmpty() && (isCredentialName(cookieName) || isCredentialQueryName(cookieName)
                        || isSearched(cookieName, cookieValue))) {
                    return true;
                }
            }
            return false;
        }
        return isCredentialName(name) || !isPlainWords(literal);
    }

    private static boolean isCookie(String name) {
        return name != null && "cookie".equals(normalize(name));
    }

    /** The searched literals in a value that also holds references or templates. */
    private static Set<String> searchedParts(String name, String value) {
        Set<String> parts = new HashSet<>();
        String text = value;
        Matcher scheme = LEADING_SCHEME.matcher(value);
        if (scheme.find() && !hasKeyLikeRun(scheme.group(1)) && filter(scheme.group(1)).equals(scheme.group(1))) {
            text = value.substring(scheme.end());
        }
        for (String stretch : REFERENCE_OR_TEMPLATE.split(text)) {
            for (String token : PART_SEPARATOR.split(stretch)) {
                String part = withoutEdges(NAME_BEFORE_VALUE.matcher(token).replaceFirst(""));
                if (part.length() >= MIN_DISTINCTIVE_LITERAL && isSearched(name, part)) {
                    parts.add(part);
                }
            }
        }
        return parts;
    }

    /**
     * Whether a configured literal is searched for in other text, above all in the
     * response of the call. What is found there is replaced, and agents act on
     * responses, so only what is unmistakably the credential qualifies; the rest is
     * hidden in its own place in the request only.
     * <ul>
     * <li>Never: fewer than 4 characters, plain words of up to 24 characters
     * ({@code password}, {@code customer_id}), fewer than 8 digits.</li>
     * <li>Under a {@linkplain #isCredentialName credential name}: 4 to 7 characters
     * that mix letters with something else, and anything else from 8 on.</li>
     * <li>Under any other name ({@code key}, {@code sig}, {@code X-…-Key}, a
     * cookie), which often holds data: a run of 8 or more letters and digits that
     * is neither a word nor a number.</li>
     * </ul>
     */
    private static boolean isSearched(String name, String literal) {
        String text = withoutEdges(literal);
        if (literal.length() < MIN_SEARCHED_LITERAL || isPlainWords(text)
                || literal.length() < MIN_DISTINCTIVE_LITERAL && DIGITS.matcher(text).matches()) {
            return false;
        }
        if (isCredentialName(name)) {
            return literal.length() >= MIN_DISTINCTIVE_LITERAL
                    || literal.chars().anyMatch(Character::isLetter) && !literal.chars().allMatch(Character::isLetter);
        }
        return hasKeyLikeRun(text);
    }

    /** 8 or more letters and digits that are neither a word nor a number. */
    private static boolean hasKeyLikeRun(String text) {
        for (String run : NOT_ALPHANUMERIC.split(text)) {
            if (run.length() >= MIN_DISTINCTIVE_LITERAL && !DIGITS.matcher(run).matches() && !isPlainWords(run)) {
                return true;
            }
        }
        return false;
    }

    /** Without what is no letter or digit at either end. */
    private static String withoutEdges(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && !Character.isLetterOrDigit(text.charAt(start))) {
            start++;
        }
        while (end > start && !Character.isLetterOrDigit(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isPlainWords(String text) {
        return text.length() <= MAX_PLAIN_WORDS && PLAIN_WORDS.matcher(text).matches();
    }

    /**
     * Adds the stretches of {@code original} that {@code redacted} shows as the
     * marker, found between the texts around them.
     */
    private static void addReplacedParts(String original, String redacted, RequestLiterals found) {
        if (redacted.equals(original)) {
            return;
        }
        Set<String> values = found.values();
        found.credentials().add("(text)");
        String[] kept = redacted.split(Pattern.quote(IN_STRING_REDACTED), -1);
        if (!original.startsWith(kept[0])) {
            return; // a rule restated the text in front too; its shape is found again in an echo
        }
        int from = kept[0].length();
        for (int i = 1; i < kept.length; i++) {
            int next = i == kept.length - 1 ? original.length() - kept[i].length() : original.indexOf(kept[i], from);
            if (next < from || !original.startsWith(kept[i], next)) {
                return;
            }
            for (String part : SENTINEL.split(original.substring(from, next))) {
                // Found by its shape or as a userinfo password: a credential, not data.
                if (isSearched("password", part.strip())) {
                    values.add(part.strip());
                }
            }
            from = next + kept[i].length();
        }
    }

    /**
     * A request EDDI recorded ({@code IRequest#toMap}), by the keys every one has.
     */
    public static boolean isRecordedRequest(Object value) {
        return value instanceof Map<?, ?> map && map.get("uri") instanceof String && map.get("method") instanceof String
                && map.containsKey("headers");
    }

    /**
     * The entry of a recorded request that says the configured literals of its body
     * were hidden before the body was rendered ({@link ConfiguredBodyMask}). Set by
     * the executor only. A record without it may hold one.
     */
    public static final String LITERALS_HIDDEN = "configuredLiteralsHidden";

    /**
     * A copy of a recorded request whose URI, query parameters and body are
     * redacted by the rules of the configuration read on top of the runtime ones,
     * so the record never shows what the configuration hides. Headers are left to
     * the caller. Also for a record stored before the two rule sets agreed, which
     * is judged more strictly ({@link #redactRecordedBody}).
     */
    public static Map<String, Object> redactRecordedRequest(Map<?, ?> request) {
        Map<String, Object> copy = new LinkedHashMap<>();
        request.forEach((key, value) -> copy.put(String.valueOf(key), value));
        if (copy.get("uri") instanceof String uri) {
            copy.put("uri", redactRecordedUri(uri));
        }
        if (copy.get("queryParams") instanceof Map<?, ?> queryParams) {
            Map<String, Object> shown = new LinkedHashMap<>();
            queryParams.forEach((key, value) -> {
                String name = String.valueOf(key);
                shown.put(name, value instanceof List<?> values
                        ? values.stream().map(v -> redactRecordedQueryValue(name, v == null ? null : v.toString())).toList()
                        : redactRecordedQueryValue(name, value == null ? null : value.toString()));
            });
            copy.put("queryParams", shown);
        }
        if (copy.get("body") instanceof String body) {
            copy.put("body", redactRecordedBody(body, Boolean.TRUE.equals(copy.get(LITERALS_HIDDEN))));
        }
        return copy;
    }

    /** {@link UriRedactor#redactUri}, and the configuration read's URL rule. */
    public static String redactRecordedUri(String uri) {
        return uri == null ? null : withRuntimeMarker(redactUrl(UriRedactor.redactUri(uri)));
    }

    /** {@link UriRedactor#redactQueryParamValue}, and the read's name rule. */
    private static String redactRecordedQueryValue(String name, String value) {
        String redacted = UriRedactor.redactQueryParamValue(name, value);
        return !redacted.isBlank() && isCredentialQueryName(name) && isLiteral(redacted) ? SecretRedactionFilter.REDACTED : redacted;
    }

    /**
     * Stands in for the body of a record that may hold a configured literal nobody
     * can locate for certain.
     */
    static final String BODY_WITHHELD = SecretRedactionFilter.REDACTED
            + " (body withheld: it names a credential field but is not unambiguous JSON as sent)";

    /**
     * {@link JsonArgumentRedactor#redactBodyForRecord}, and the read's rule for the
     * fields of a JSON body: every value under a credential name is replaced in its
     * place, by position, so nothing else in the body changes. Before the other
     * redaction, which falls back to plain text for a repeated key.
     *
     * @param literalsHidden
     *            whether the configured literals are out of the body already. If
     *            not (a record stored by an earlier release, a body whose
     *            configured form is no JSON), what a chat user typed may have
     *            reshaped the text around one: a body that does not parse, or
     *            repeats a key, is withheld whole when it names a credential field.
     */
    static String redactRecordedBody(String body, boolean literalsHidden) {
        if (body == null || !looksLikeJson(body)) {
            return JsonArgumentRedactor.redactBodyForRecord(body);
        }
        if (!literalsHidden && !isUnambiguousJson(body) && namesCredentialField(body)) {
            return BODY_WITHHELD;
        }
        String redacted = JsonArgumentRedactor.redactBodyForRecord(isJsonBody(body) ? ConfiguredBodyMask.maskCredentialValues(body) : body);
        return literalsHidden || isJsonBody(redacted) || !namesCredentialField(redacted) ? redacted : BODY_WITHHELD;
    }

    /** One JSON object or array in which no key repeats. */
    private static boolean isUnambiguousJson(String body) {
        return jsonBody(body, MAPPER.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)) != null;
    }

    private static boolean looksLikeJson(String body) {
        String text = body.stripLeading();
        return text.startsWith("{") || text.startsWith("[");
    }

    /** Whether a body is one JSON object or array. */
    public static boolean isJsonBody(String body) {
        return body != null && jsonBody(body) != null;
    }

    /** How far back a name with an escaped quote in it is looked for. */
    private static final int MAX_ESCAPED_NAME = 256;

    /**
     * Whether a text that is not valid JSON holds a quoted credential name in front
     * of a colon.
     * <p>
     * Runs on text a chat user can shape, so the work is bounded: from each colon
     * it goes back over white space to the closing quote and on to the quote before
     * it. No two colons share such a stretch, so the walk is linear in the text.
     * Only a name with an escaped quote in it is followed further, by at most
     * {@link #MAX_ESCAPED_NAME} characters.
     */
    static boolean namesCredentialField(String body) {
        for (int colon = body.indexOf(':'); colon >= 0; colon = body.indexOf(':', colon + 1)) {
            int close = colon - 1;
            while (close >= 0 && Character.isWhitespace(body.charAt(close))) {
                close--;
            }
            if (close < 1 || body.charAt(close) != '"') {
                continue;
            }
            int open = body.lastIndexOf('"', close - 1);
            if (open < 0) {
                continue;
            }
            // JSON text inside a string ({"t":"{\"a\":1}"}): the backslash is not the
            // name's.
            int end = isEscapedQuote(body, close) ? Math.max(open + 1, close - 1) : close;
            if (isCredentialNameAsWritten(body.substring(open + 1, end))) {
                return true;
            }
            if (isEscapedQuote(body, open)) {
                int floor = Math.max(0, close - MAX_ESCAPED_NAME);
                do {
                    open--;
                } while (open >= floor && (body.charAt(open) != '"' || isEscapedQuote(body, open)));
                if (open >= floor && isCredentialNameAsWritten(body.substring(open + 1, end))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isEscapedQuote(String text, int quote) {
        return quote > 0 && text.charAt(quote - 1) == '\\';
    }

    /** The content of a JSON string, or as written when it cannot be decoded. */
    static String decoded(String content) {
        if (content.indexOf('\\') < 0) {
            return content;
        }
        try {
            return MAPPER.readValue("\"" + content + "\"", String.class);
        } catch (JsonProcessingException notOneString) {
            return content;
        }
    }

    private static boolean isCredentialNameAsWritten(String name) {
        if (name.indexOf('\\') < 0) {
            return isCredentialName(name);
        }
        try {
            return isCredentialName(MAPPER.readValue("\"" + name + "\"", String.class));
        } catch (JsonProcessingException notAName) {
            return true;
        }
    }

    /** {@code uri} with the value of every parameter in {@code names} hidden. */
    public static String hideQueryValues(String uri, Set<String> names) {
        int question = uri == null ? -1 : uri.indexOf('?');
        if (question < 0 || names.isEmpty()) {
            return uri;
        }
        int hash = uri.indexOf('#', question);
        String query = hash < 0 ? uri.substring(question + 1) : uri.substring(question + 1, hash);
        StringBuilder out = new StringBuilder(uri.substring(0, question + 1));
        String separator = "";
        for (String pair : query.split("&", -1)) {
            int eq = pair.indexOf('=');
            boolean hidden = eq >= 0 && names.contains(UriRedactor.decodeQueryComponent(pair.substring(0, eq)));
            out.append(separator).append(hidden ? pair.substring(0, eq + 1) + SecretRedactionFilter.REDACTED : pair);
            separator = "&";
        }
        return hash < 0 ? out.toString() : out.append(uri.substring(hash)).toString();
    }

    private static String withRuntimeMarker(String text) {
        return text.replace(REDACTED, SecretRedactionFilter.REDACTED).replace(IN_STRING_REDACTED, SecretRedactionFilter.REDACTED);
    }

    /**
     * Every place in {@code document} where a string value carries
     * {@link #MARKER_PREFIX}, as paths such as {@code tasks[0].parameters.apiKey}.
     * Empty for a document that never went through a redacted read. Unlike the
     * redaction itself this skips nothing: a marker is corruption wherever it sits.
     */
    public static List<String> markerPaths(Object document) {
        List<String> found = new ArrayList<>();
        if (document != null) {
            collectMarkers(MAPPER.valueToTree(document), "", found);
        }
        return found;
    }

    private static void collectMarkers(JsonNode node, String path, List<String> found) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            if (node.asText().contains(MARKER_PREFIX)) {
                found.add(path.isEmpty() ? "$" : path);
            }
        } else if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                collectMarkers(field.getValue(), path.isEmpty() ? field.getKey() : path + "." + field.getKey(), found);
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                collectMarkers(array.get(i), path + "[" + i + "]", found);
            }
        }
    }

    private static boolean isOnlySentinels(String text) {
        return SENTINEL.matcher(text).replaceAll("").isBlank();
    }

    private static Masked mask(String value) {
        if (value.indexOf(SENTINEL_OPEN) >= 0 || value.indexOf(SENTINEL_CLOSE) >= 0) {
            // Cannot happen in a real config; if it does, scan unmasked rather than
            // let a planted sentinel smuggle text past the scan.
            return new Masked(value, List.of());
        }
        List<String> held = new ArrayList<>();
        Matcher matcher = REFERENCE_OR_TEMPLATE.matcher(value);
        StringBuilder out = new StringBuilder(value.length());
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(SENTINEL_OPEN + Integer.toString(held.size()) + SENTINEL_CLOSE));
            held.add(matcher.group());
        }
        matcher.appendTail(out);
        return new Masked(out.toString(), held);
    }

    private record Masked(String text, List<String> held) {
        String unmask(String redacted) {
            if (held.isEmpty()) {
                return redacted;
            }
            Matcher matcher = SENTINEL.matcher(redacted);
            StringBuilder out = new StringBuilder(redacted.length());
            while (matcher.find()) {
                int index = Integer.parseInt(matcher.group(1));
                matcher.appendReplacement(out, Matcher.quoteReplacement(index < held.size() ? held.get(index) : ""));
            }
            matcher.appendTail(out);
            return out.toString();
        }
    }
}
