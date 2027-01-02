/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AST-based JSON scrubber that replaces secret values with vault-redacted
 * placeholders. Used during Agent export to prevent plaintext secrets from
 * leaking into ZIP archives.
 * <p>
 * Detection strategy (defense-in-depth):
 * <ol>
 * <li><b>Field name heuristics</b>: known secret field names (apiKey, password,
 * token, etc.), plus suffix and header-map rules for the unconventional
 * spellings — see {@link #isSecretFieldName(String, String)}</li>
 * <li><b>URL credentials</b>: {@code https://user:pass@host} and
 * {@code ?api_key=…} are redacted in place by {@link UriRedactor}, which no
 * whole-value check can catch</li>
 * <li><b>Shannon entropy</b>: high-entropy strings (&gt;3.5 bits/char) that
 * look like API keys</li>
 * <li><b>Vault references</b>: existing ${vault:...} or ${eddivault:...}
 * references are left untouched</li>
 * </ol>
 * Every rule applies to strings inside arrays as well as to object fields.
 */
@ApplicationScoped
public class SecretScrubber {

    private static final Logger LOGGER = Logger.getLogger(SecretScrubber.class);

    /**
     * The marker written in place of a secret value.
     * <p>
     * Public because readers of scrubbed content have to recognise it: the upgrade
     * path puts the target's own value back wherever the source carries this
     * placeholder, and it used to compare against its own copy of the literal — so
     * changing the marker here would have silently stopped that matching and
     * overwritten a production agent's live credentials with placeholders, with no
     * compile error and no failing test.
     */
    public static final String REDACTED = "${vault:REDACTED}";

    /**
     * Minimum length for entropy analysis (short strings are less likely to be
     * secrets)
     */
    private static final int MIN_ENTROPY_LENGTH = 14;

    /**
     * Shannon entropy threshold — API keys typically have entropy > 3.5 bits/char
     */
    private static final double ENTROPY_THRESHOLD = 3.5;

    /** Pattern matching strings that look like API keys / tokens */
    private static final Pattern KEY_LIKE_PATTERN = Pattern.compile("[a-zA-Z0-9_.+/~$\\-]{14,1022}");

    /**
     * A dotted path into the template data model ({@code properties.trackingObj},
     * {@code memory.current.output}, {@code userInfo.userId}): a root the
     * templating engine provides, then identifier segments only. It names where a
     * value lives, never the value, so the entropy heuristic does not judge it —
     * {@code properties.trackingObj} scores 3.88 bits/char, and a behavior rule's
     * {@code valuePath} or an LLM task's {@code pathToTargetArray} was exported as
     * {@code ${vault:REDACTED}}, breaking the imported agent. A segment may not
     * hold {@code -}, {@code +}, {@code /} or {@code ~}, so a key pasted behind a
     * root is not an identifier path and is still judged. The name rules and the
     * credential shape rules are unaffected.
     */
    private static final Pattern TEMPLATE_DATA_PATH = Pattern
            .compile("(?:properties|memory|context|userInfo|conversationInfo|snippets|vars)(?:\\.[A-Za-z_][A-Za-z0-9_]{0,127}+){1,32}+");

    /**
     * A JSON member name made of word characters with no digit
     * ({@code "conversationId":}) in a body template. Removed before the remainder
     * of a vault-referencing value is judged token by token — see
     * {@link #containsSecretMaterial(String)}: a member name is a name, and
     * ordinary ones ({@code conversationId} 3.52, {@code userDisplayName} 3.51) sit
     * over the entropy threshold. Only at a member position (the start of the text,
     * or right after an opening brace or a comma), so quoted text in prose followed
     * by a colon is not taken for a name. A member name holding a digit stays and
     * is judged, so a random token used as a key is not hidden.
     */
    private static final Pattern JSON_MEMBER_NAME = Pattern.compile("(?:^|[{,])\\s*+\"([A-Za-z_\\-]{1,256}+)\"\\s*+:");

    /**
     * A member name scoring over this is random, not a name: ordinary camelCase
     * names sit near 3.5 ({@code conversationId} 3.52), 20 distinct random letters
     * at 4.3. Such a key is left in the text and judged like any token.
     */
    private static final double MEMBER_NAME_ENTROPY_CEILING = 4.0;

    /**
     * A relative URL path made of plain segments
     * ({@code /administration/agents/setup}): judged segment by segment by
     * {@link #isSecretLikeToken(String)}. No empty segment and no {@code +} or
     * {@code =}, so a base64 key that happens to start with {@code /} is still
     * judged whole.
     */
    private static final Pattern RELATIVE_URL_PATH = Pattern.compile("(?:/[A-Za-z0-9_.~\\-]{1,256}+){1,64}+/?+");

    /**
     * A value that is exactly one {@code ${connection:…}} reference — the only
     * shape of connection reference any outbound path accepts, and therefore the
     * only one worth keeping legible. See {@link #scrubTextValue}.
     */
    private static final Pattern SOLE_CONNECTION_REFERENCE = Pattern.compile("\\s*" + ConnectionReference.CONNECTION_PATTERN + "\\s*");

    /**
     * A single {@code ${vault:…}} or {@code ${eddivault:…}} reference. Used to
     * strip the pointers out of a value so what remains can be judged on its own —
     * see {@link #scrubTextValue}.
     */
    private static final ReferenceScanner VAULT_REFERENCE = ReferenceScanner.of("vault", "eddivault");

    /**
     * Splits a vault-reference remainder into candidate credential segments: any
     * run of characters {@link #KEY_LIKE_PATTERN} does not admit ends a segment.
     * Splitting on whitespace alone left punctuation glued to a credential —
     * {@code "sk-live-…,"} — and the whole-token key pattern then rejected it.
     */
    private static final Pattern NON_KEY_CHARACTERS = Pattern.compile("[^a-zA-Z0-9_.+/~$\\-]+");

    /**
     * Words that may legitimately sit beside a vault reference in a
     * credential-named field: HTTP authorization schemes and their common vendor
     * variants, as in {@code "Authorization": "Bearer ${vault:k}"}. Compared
     * case-insensitively. Anything else next to a reference in such a field is
     * treated as a possible plaintext credential — see
     * {@link #isReferenceScaffolding(String)}.
     */
    private static final Set<String> AUTH_SCHEME_WORDS = Set.of("bearer", "basic", "digest", "token", "bot", "apikey", "api-key", "key",
            "ssws", "oauth", "negotiate", "hmac");

    /**
     * Fields whose value is a schema-fixed identifier — a discriminator, a name, or
     * a memory path — and therefore never a credential. Exempt from the entropy
     * heuristic; see {@link #isStructuralFieldName(String, String, boolean)} for
     * why.
     */
    private static final Set<String> STRUCTURAL_FIELD_NAMES = Set.of("type", "subtype", "name", "action", "actions", "expressions",
            "fromobjectpath", "toobjectpath", "behaviorrulename", "scope", "uri", "occurrence",
            // Model identifiers. "claude-sonnet-5" scores over the entropy threshold, so an
            // export rewrote modelName to ${vault:REDACTED} and the imported agent failed
            // every turn with "model not found". Credential-shaped names (apiKey, token,
            // ...) are still caught by the name checks, which run before this exemption.
            "modelname", "model", "modelid", "deploymentname", "embeddingmodel", "embeddingmodelname",
            // titleGeneration.llmModel on an agent: "claude-haiku-4-5-20251001" scores over
            // it too.
            "llmmodel");

    /**
     * A connection's {@code authType} enum ("OAUTH2_AUTHORIZATION_CODE") scores
     * over the entropy threshold as well. Exempt only as a member of the document
     * itself, never in strict mode — see
     * {@link #isStructuralFieldName(String, String, boolean)}. An {@code id} is
     * exempt only conditionally — see {@link #WORD_IDENTIFIER}.
     */
    private static final String AUTH_TYPE_FIELD = "authtype";

    /**
     * A value made of letters joined by {@code _}, {@code -} or {@code .}, with no
     * digit ({@code googleWorkspaceAssistant}). An {@code id} field holding one is
     * an identifier and skips the entropy check; an {@code id} holding anything
     * else — a random token in a {@code queryParams} map, say — is judged as
     * before, which is why {@code id} is not a structural name outright.
     */
    private static final Pattern WORD_IDENTIFIER = Pattern.compile("[A-Za-z]++(?:[_.\\-][A-Za-z]++){0,64}+");

    /**
     * The exact shape of an id EDDI generates: a canonical UUID or a 24-digit
     * MongoDB ObjectId. See {@link #isWordIdentifierId}.
     */
    private static final Pattern RESOURCE_ID = Pattern
            .compile("[0-9a-fA-F]{8}+-[0-9a-fA-F]{4}+-[0-9a-fA-F]{4}+-[0-9a-fA-F]{4}+-[0-9a-fA-F]{12}+|[0-9a-fA-F]{24}+");

    /**
     * A path segment of four characters or more that mixes letters and digits. One
     * in a relative path ({@link #RELATIVE_URL_PATH}) means the path is judged
     * whole, as a single token, rather than segment by segment: segments under
     * {@link #MIN_ENTROPY_LENGTH} are never judged on their own, so
     * {@code /webhook/Xk9pQ2mL7zR4t}, {@code /aB3dE5g/H7jK9mN/pQ1rS3t} or a base64
     * key with slashes would escape. A version segment ({@code v1}, {@code v12}) is
     * too short to count.
     */
    private static final Pattern RANDOM_LOOKING_SEGMENT = Pattern.compile("(?=[^\\d]{0,256}+\\d)(?=[^A-Za-z]{0,256}+[A-Za-z])[^/]{4,256}+");

    /**
     * Where a knowledge base's ingestion sources say what to read: ids, folder
     * paths, names and filters, by their path from the document's root. None of
     * them is meant to hold a credential — a source names a connection for that,
     * and one pasted here is only caught when it has a credential's shape — but the
     * entropy heuristic cannot tell {@code Projects/Drafts}, a Drive folder id or a
     * source's UUID from a key, and an archive with a redacted folder was refused
     * on import. By path, because {@code path} and {@code id} are judged everywhere
     * else. The credential shape rules still apply — see {@link #sourceLocators}.
     */
    private static final Set<String> SOURCE_LOCATOR_PATHS = Set.of("sources[].id", "sources[].name", "sources[].web.userAgent",
            "sources[].sitemap.userAgent",
            "sources[].web.pathPrefix", "sources[].web.excludePatterns[]",
            "sources[].sitemap.pathPrefix", "sources[].sitemap.excludePatterns[]",
            "sources[].googleDrive.connection", "sources[].googleDrive.sharedDriveId", "sources[].googleDrive.folderIds[]",
            "sources[].googleDrive.folders[].id", "sources[].googleDrive.folders[].path", "sources[].googleDrive.folders[].label",
            "sources[].googleDrive.excludeFolders[].id", "sources[].googleDrive.excludeFolders[].path",
            "sources[].googleDrive.excludeFolders[].label", "sources[].googleDrive.mimeTypes[]", "sources[].googleDrive.excludeNamePatterns[]",
            "sources[].microsoft365Files.connection", "sources[].microsoft365Files.site", "sources[].microsoft365Files.driveName",
            "sources[].microsoft365Files.driveId", "sources[].microsoft365Files.folders[].id", "sources[].microsoft365Files.folders[].path",
            "sources[].microsoft365Files.folders[].label", "sources[].microsoft365Files.excludeFolders[].id",
            "sources[].microsoft365Files.excludeFolders[].path", "sources[].microsoft365Files.excludeFolders[].label");

    /** Known secret field names (case-insensitive matching) */
    private static final Set<String> SECRET_FIELD_NAMES = Set.of("apikey", "api_key", "apitoken", "api_token", "password", "passwd", "secret",
            "secretkey", "secret_key", "token", "accesstoken", "access_token", "authorization", "auth", "credential", "credentials", "privatekey",
            "private_key", "clientsecret", "client_secret",
            // The abbreviations and the key-material names a config author reaches for
            // when the field is not literally called "password": a short pwd/pass/pin/otp
            // value scores under the entropy threshold, so the name is the only thing that
            // catches it.
            "pwd", "pass", "passphrase", "pin", "otp", "private_key_pem", "privatekeypem", "pem");

    /**
     * Name suffixes that mark a credential wherever the field appears — unless the
     * name in front of them measures a quantity, see {@link #QUANTITY_QUALIFIERS}.
     * <p>
     * {@code pin}, {@code otp} and {@code pem} are deliberately NOT suffixes: as
     * suffixes they would match {@code spin}, {@code item} and
     * {@code totalPostsSystem}-style names, and a scrubber that over-matches breaks
     * the export → import round trip. They are whole-name matches above.
     */
    private static final Set<String> SECRET_FIELD_NAME_SUFFIXES = Set.of("token", "secret", "password", "passwd", "credential", "credentials",
            "authorization", "pwd", "passphrase", "privatekey", "private_key");

    /**
     * {@code scheme://} at the start of a value. Bounded, so the scan stays linear.
     */
    private static final Pattern SCHEME_PREFIX = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]{0,31}://");

    /**
     * A connection URL whose only secret is a vault reference in the userinfo
     * password slot:
     * {@code jdbc:postgresql://app:${vault:db-password}@db:5432/eddi}. The scheme
     * is one of the connection schemes by name — a grammar would also admit
     * {@code hunter2://…}, and a password cannot be told from a scheme by its
     * shape. That holds for the JDBC subprotocol too ({@code jdbc:hunter2://…}), so
     * it is listed as well: only the drivers that take a
     * {@code //user:password@host} URL (PostgreSQL, MySQL, MariaDB). After the slot
     * only a host name, an optional port and an optional single database name may
     * follow: no further path, no query, no fragment, no further {@code @},
     * reference or template. Possessive or bounded throughout, so it is linear on
     * any input.
     */
    private static final Pattern VAULT_PASSWORD_SLOT_URL = Pattern.compile(
            "\\s*+(?:jdbc:(?:postgresql|mysql|mariadb)|mongodb(?:\\+srv)?|postgres(?:ql)?|mysql|mariadb|redis|rediss|amqps?|nats|https?)"
                    + "://[A-Za-z0-9._-]{0,200}+:\\$\\{(?:vault|eddivault):[A-Za-z0-9._/-]{1,200}+}"
                    + "@[A-Za-z0-9.-]{1,253}+(?::[0-9]{1,5}+)?+(?:/[A-Za-z0-9_.-]{1,128}+)?+/?+\\s*+",
            Pattern.CASE_INSENSITIVE);

    /**
     * Qualifiers that turn a credential noun into a COUNT of them.
     * <p>
     * Without this the suffix rule above is a round-trip bug on the most common LLM
     * parameter there is: {@code maxTokens} singularises to {@code maxtoken}, which
     * ends in {@code token}, so every agent export replaced the model's output
     * limit with a vault placeholder — and the export is stored as
     * {@code Map<String, String>}, so the value IS a JSON string and the rule
     * really fires. {@code maxTokens} is read by eight of the model builders,
     * {@code maxOutputTokens} by Gemini and {@code maxNewTokens} by HuggingFace —
     * every token-shaped parameter key a builder reads is one of those three, and
     * {@code budgetTokens} and {@code maxCompletionTokens} are the same field again
     * wherever a config carries them.
     * <p>
     * Matched as a PREFIX of the whole name and only in front of a credential
     * suffix, so no genuine credential is exempted: {@code apiToken},
     * {@code accessToken}, {@code refreshToken} and {@code authToken} do not begin
     * with a quantity.
     */
    private static final Set<String> QUANTITY_QUALIFIERS = Set.of("max", "min", "num", "number", "total", "budget");

    /**
     * A value that is, in full, an unresolved template expression or a vault
     * reference — a pointer, never the secret itself. Inside an embedded document
     * or a query string it is left legible, as a vault reference is everywhere.
     */
    private static final Pattern WHOLE_POINTER = Pattern.compile("\\s*+(?:\\$?\\{[^{}]*+\\})\\s*+");

    /**
     * A Qute expression inside free text — {@code {properties.apiKey}}, {@code {#if
     * x}}. Masked before the free-text pass so the redaction rules judge the
     * literal text around it, never the expression (a templated {@code "token":
     * "{properties.t}"} is a pointer, not a credential). A JSON object
     * ({@code {"…}) does not match: no double quote may appear inside.
     */
    private static final Pattern TEMPLATE_EXPRESSION = Pattern.compile("\\{[a-zA-Z_#/!][^{}\"]*+\\}");

    /** One {@code name=value} pair of a form-encoded body or query string. */
    private static final Pattern FORM_PAIR = Pattern.compile("[A-Za-z0-9_.\\-\\[\\]%]++=[^&\\s]*+");

    /**
     * Field names whose value is request material — what an outbound call sends (a
     * path, a body, a URL or endpoint). Only these, values inside a header or
     * query-parameter map, and documents embedded in a string get the full
     * {@link SecretRedactionFilter} pass with its name-bound rules
     * ({@code password: ...}, {@code token=...}); any other text — a prompt, a
     * description, an output — only loses tokens that are credentials by their
     * shape, so export never rewrites prose.
     */
    private static final Set<String> REQUEST_MATERIAL_FIELD_NAMES = Set.of("path", "body", "requestbody", "url", "baseurl", "endpoint",
            "targetserverurl", "serverurl", "apiurl", "query", "querystring");

    /** Containers whose string values are request material. */
    private static final Set<String> REQUEST_MATERIAL_CONTAINERS = Set.of("queryparams", "queryparameters", "params", "cookies");

    /**
     * Credential shapes the export pass recognises in prose on top of
     * {@link SecretRedactionFilter#redactCredentialShapes}: provider keys and
     * tokens that are secrets by their form alone. Each is anchored so it does not
     * start inside a word, and possessive so the scan stays linear.
     */
    private static final List<Pattern> EXPORT_CREDENTIAL_SHAPES = List.of(
            Pattern.compile("(?<![A-Za-z0-9_])AIza[0-9A-Za-z_\\-]{35}+"),
            Pattern.compile("(?<![A-Za-z0-9_])gh[pousr]_[A-Za-z0-9]{36,}+"),
            Pattern.compile("(?<![A-Za-z0-9_])github_pat_[A-Za-z0-9_]{22,}+"),
            Pattern.compile("(?<![A-Za-z0-9_])xox[abprs]-[A-Za-z0-9\\-]{10,}+"),
            Pattern.compile("(?<![A-Za-z0-9_])(?:AKIA|ASIA)[0-9A-Z]{16}+(?![0-9A-Z])"),
            Pattern.compile("(?<![A-Za-z0-9_])gsk_[A-Za-z0-9]{20,}+"),
            Pattern.compile("(?<![A-Za-z0-9_])xai-[A-Za-z0-9]{20,}+"),
            Pattern.compile("(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_\\-]{8,}+\\.eyJ[A-Za-z0-9_\\-]{8,}+\\.[A-Za-z0-9_\\-]{8,}+"));

    /** The password of a {@code mongodb(+srv)://user:password@} string in prose. */
    private static final Pattern MONGODB_USERINFO = Pattern.compile("(mongodb(?:\\+srv)?+://[^\\s:/@]++):[^\\s/@]++@");

    /** Brackets a masked template expression in {@link #redactFreeText}. */
    private static final char MASK_OPEN = (char) 0xE000;
    private static final char MASK_CLOSE = (char) 0xE001;

    /** One mask written by {@link #redactFreeText}, to be restored. */
    private static final Pattern MASK = Pattern.compile(MASK_OPEN + "(\\d++)" + MASK_CLOSE);

    private final ObjectMapper objectMapper;

    /**
     * Whether the export-only formatting exemptions are off: the template-path,
     * JSON-member-name, relative-path, word-identifier-id and {@code authType}
     * exemptions exist so an exported config round-trips, and they admit values a
     * detector would otherwise hold back. A strict scrubber judges every value as
     * the entropy heuristic alone does. It backs {@link #containsCredential}, whose
     * callers (the legacy-properties migration, the change-note policy) keep a
     * value out of storage and must not inherit an export convenience.
     */
    private final boolean strict;

    /**
     * The strict twin that answers {@link #containsCredential}; this one if strict.
     */
    private final SecretScrubber strictView;

    @Inject
    public SecretScrubber(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.strict = false;
        this.strictView = new SecretScrubber(objectMapper, true);
    }

    private SecretScrubber(ObjectMapper objectMapper, boolean strict) {
        this.objectMapper = objectMapper;
        this.strict = strict;
        this.strictView = this;
    }

    /**
     * Scrub potential plaintext secrets from a JSON string.
     * <p>
     * Fails closed, like {@link #containsCredential(String)}: a document that
     * cannot be parsed has not been shown to be free of credentials, so it is never
     * handed back as it stands. Even serializer output can fail here: Jackson's
     * read constraints, such as the nesting depth, do not bind the writer. The
     * export then aborts, or skips the section it was building; an agent sync's
     * remote source skips the document.
     * <p>
     * The exception carries neither the input nor the parser's exception as its
     * cause: a parse error quotes the source text it stopped at, which may be the
     * credential, and a cause is printed with the stack trace that logs it.
     *
     * @param json
     *            the JSON string to scrub
     * @return sanitized JSON with secrets replaced by ${vault:REDACTED}
     * @throws IllegalStateException
     *             when {@code json} cannot be parsed or written back
     */
    public String scrubJson(String json) {
        if (json == null || json.isBlank()) {
            return json;
        }

        try {
            JsonNode root = objectMapper.readTree(json);
            scrubNode(root, null);
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not parse a document for secret scrubbing; refusing to pass it on unscrubbed ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Whether scrubbing {@code json} would redact anything — that is, whether it
     * holds a value this class treats as a credential, judged by exactly the rules
     * {@link #scrubJson(String)} applies, except the export-only formatting
     * exemptions (see {@link #strict}), which it never takes. Nothing is changed.
     *
     * <p>
     * For callers that must keep a credential out of somewhere rather than mask it
     * in place, such as the migration that copies legacy properties into long-term
     * memory. JSON that cannot be parsed answers {@code true}: a value that could
     * not be inspected has not been shown to be safe.
     * </p>
     */
    public boolean containsCredential(String json) {
        if (json == null || json.isBlank()) {
            return false;
        }
        if (!strict) {
            // Not the export view: see #strict.
            return strictView.containsCredential(json);
        }
        try {
            JsonNode original = objectMapper.readTree(json);
            JsonNode scrubbed = original.deepCopy();
            scrubNode(scrubbed, null);
            return !scrubbed.equals(original);
        } catch (Exception e) {
            LOGGER.warnv("Could not parse JSON to check it for credentials, treating it as holding one: {0}", e.getMessage());
            return true;
        }
    }

    /**
     * Whether a field of this name holds a credential, whatever its value — the
     * name rules of {@link #scrubJson(String)} on their own. A caller that walks a
     * structure itself needs them for a credential-named field whose value is an
     * object: the scrubber judges the strings inside by their own names.
     */
    public static boolean isCredentialFieldName(String fieldName) {
        return isSecretFieldName(fieldName, null);
    }

    /**
     * The document-level walk: {@link #scrubJson} and {@link #containsCredential}.
     */
    private void scrubNode(JsonNode node, String parentFieldName) {
        maskKeyNamedParameters(node, "");
        List<Runnable> locators = new ArrayList<>();
        if (!strict) {
            sourceLocators(node, "", locators);
        }
        scrubNode(node, parentFieldName, false);
        locators.forEach(Runnable::run);
    }

    /**
     * Collects, before the walk, how to put each value at one of the
     * {@link #SOURCE_LOCATOR_PATHS} back after it. The walk edits the document in
     * place, so the containers stay the same objects. A URL is left to the walk,
     * which takes a credential out of it part by part. A value put back has had the
     * name-bound and shape rules applied ({@link #locatorValue}).
     */
    private static void sourceLocators(JsonNode node, String pattern, List<Runnable> restore) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                String name = field.getKey();
                String path = pattern.isEmpty() ? name : pattern + "." + name;
                if (isSourceLocator(path, field.getValue())) {
                    TextNode kept = locatorValue(field.getValue().asText());
                    restore.add(() -> object.set(name, kept));
                } else {
                    sourceLocators(field.getValue(), path, restore);
                }
            }
        } else if (node instanceof ArrayNode array) {
            String path = pattern + "[]";
            for (int i = 0; i < array.size(); i++) {
                int index = i;
                if (isSourceLocator(path, array.get(i))) {
                    TextNode kept = locatorValue(array.get(i).asText());
                    restore.add(() -> array.set(index, kept));
                } else {
                    sourceLocators(array.get(i), path, restore);
                }
            }
        }
    }

    private static boolean isSourceLocator(String path, JsonNode value) {
        return value.isTextual() && SOURCE_LOCATOR_PATHS.contains(path) && !looksLikeUrl(value.asText());
    }

    /**
     * A locator as it leaves the export: only the entropy decision is waived. A
     * credential named as one — in a query string, or as {@code api_key=…} — is
     * redacted there as anywhere, and so is a token with a credential's shape.
     */
    private static TextNode locatorValue(String value) {
        String result = redactCredentialQueryValues(value);
        String named = redactFreeText(result);
        if (named != null) {
            result = named;
        }
        String shaped = redactCredentialShapes(result);
        return new TextNode(shaped == null ? result : shaped);
    }

    /**
     * In the model-parameter maps listed in
     * {@link ConfigSecretRedactor#KEY_NAMED_CREDENTIAL_PATHS}, any literal under a
     * name ending in {@code key} ({@code accessKey}, {@code subscriptionKey}) is
     * redacted — the rule the read redaction and the save-time check apply there.
     * By path, because the same names are ordinary settings elsewhere (an LLM
     * task's {@code promptCacheKey}), and the export round trip must stay lossless
     * there.
     */
    private static void maskKeyNamedParameters(JsonNode node, String pattern) {
        if (node instanceof ObjectNode object) {
            boolean keyNamed = ConfigSecretRedactor.KEY_NAMED_CREDENTIAL_PATHS.contains(pattern);
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                JsonNode value = field.getValue();
                if (keyNamed && value.isTextual() && ConfigSecretRedactor.isKeyNamedLiteral(field.getKey(), value.asText())) {
                    field.setValue(new TextNode(REDACTED));
                } else {
                    maskKeyNamedParameters(value, pattern.isEmpty() ? field.getKey() : pattern + "." + field.getKey());
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode element : array) {
                maskKeyNamedParameters(element, pattern + "[]");
            }
        }
    }

    /**
     * @param embedded
     *            whether {@code node} is a document that sat inside a string value
     *            (an httpcall {@code request.body}, a service-account JSON), where
     *            a whole template expression is a pointer and stays legible
     */
    private void scrubNode(JsonNode node, String parentFieldName, boolean embedded) {
        if (node.isObject()) {
            ObjectNode objectNode = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = objectNode.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String fieldName = field.getKey();
                JsonNode fieldValue = field.getValue();

                if (fieldValue.isTextual()) {
                    String replacement = scrubTextValue(fieldName, parentFieldName, fieldValue.asText(), embedded);
                    if (replacement != null) {
                        objectNode.set(fieldName, new TextNode(replacement));
                    }
                } else if (fieldValue.isArray()) {
                    scrubArray((ArrayNode) fieldValue, fieldName, parentFieldName, embedded);
                } else if (isEmbeddedScalarCredential(fieldName, fieldValue, embedded)) {
                    field.setValue(new TextNode(REDACTED));
                } else {
                    scrubNode(fieldValue, fieldName, embedded);
                }
            }
        } else if (node.isArray()) {
            scrubArray((ArrayNode) node, parentFieldName, null, embedded);
        }
    }

    /**
     * A number or boolean under a credential name in a request body
     * ({@code {"password": 4711}}): sent as the credential, and hidden by the
     * configuration read. Only in a document held as a string — a field of the
     * configuration itself keeps its JSON type, or it would not import.
     */
    private static boolean isEmbeddedScalarCredential(String name, JsonNode value, boolean embedded) {
        return embedded && (value.isNumber() || value.isBoolean()) && ConfigSecretRedactor.isCredentialName(name);
    }

    /**
     * Scrubs one array. {@code arrayFieldName} is the name the array sits under and
     * {@code containerName} the name of the object that holds it, so a string
     * element is judged exactly like a scalar under that name in that container: an
     * array under {@code id} inside a {@code queryParams} map is a query parameter,
     * not a resource id.
     */
    private void scrubArray(ArrayNode arrayNode, String arrayFieldName, String containerName, boolean embedded) {
        for (int i = 0; i < arrayNode.size(); i++) {
            JsonNode element = arrayNode.get(i);
            if (element.isTextual()) {
                // The hole this closes: the previous version recursed into an array and
                // handed each element to scrubNode with the PARENT's field name — and
                // scrubNode does nothing at all with a node that is neither object nor
                // array. So every string inside every array was exported verbatim,
                // including one under a field named "apiKeys". An element is judged by
                // the array's own field name, in its container, like a scalar there.
                String replacement = scrubTextValue(arrayFieldName, containerName, element.asText(), embedded);
                if (replacement != null) {
                    arrayNode.set(i, new TextNode(replacement));
                }
            } else if (isEmbeddedScalarCredential(arrayFieldName, element, embedded)) {
                arrayNode.set(i, new TextNode(REDACTED));
            } else {
                scrubNode(element, arrayFieldName, embedded);
            }
        }
    }

    /**
     * Decides what one string value becomes, or {@code null} to leave it alone.
     * <p>
     * Three passes the export path lacked, which the runtime redaction had
     * (security review 2026-10-17, M8): a value that is itself structured — a
     * relative {@code request.path} with a query string, a JSON document or a
     * form-encoded body inside a string — is judged part by part, so
     * {@code ?api_key=…}, {@code client_secret=…} and an {@code apiKey} inside a
     * JSON-in-a-string body no longer leave in clear; and every other value finally
     * gets {@link SecretRedactionFilter}'s shape rules, so a provider key pasted
     * into a {@code description} or {@code systemPrompt} is caught by the same
     * patterns the logs use (and any added there later).
     *
     * @param embedded
     *            whether the value sits in a document that was itself a string
     */
    private String scrubTextValue(String fieldName, String parentFieldName, String textValue, boolean embedded) {
        if (embedded && WHOLE_POINTER.matcher(textValue).matches()) {
            return null;
        }
        if (!isSecretFieldName(fieldName, parentFieldName) && isEmbeddedMapName(fieldName)) {
            String map = scrubEmbeddedMap(fieldName, textValue);
            if (map != null) {
                return map.equals(textValue) ? null : map;
            }
        }
        boolean requestMaterial = embedded || isRequestMaterial(fieldName, parentFieldName);
        // A credential-named field is redacted whole below, whatever its shape. Only
        // request material, and a field that names itself a JSON document
        // (serviceAccountJson), is taken apart: a prompt that happens to look like
        // a query string or a JSON example stays prose.
        boolean urlField = !embedded && isUrlFieldName(fieldName);
        if (!isSecretFieldName(fieldName, parentFieldName) && (requestMaterial || urlField || isEmbeddedDocumentName(fieldName))) {
            String structured = scrubStructuredText(textValue, urlField);
            if (structured != null && !structured.equals(textValue)) {
                return structured;
            }
        }
        String decided = scrubSingleValue(fieldName, parentFieldName, textValue, embedded);
        // A structural name only exempts the value from the entropy check (inside
        // scrubSingleValue): a provider key pasted into "model" or "llmModel" still
        // gets the shape rules below, or it would leave in the export as it is.
        if (decided != null || looksLikeUrl(textValue)) {
            return decided;
        }
        return requestMaterial ? redactFreeText(textValue) : redactCredentialShapes(textValue);
    }

    /**
     * Whether the value is something an outbound call sends — see
     * {@link #REQUEST_MATERIAL_FIELD_NAMES}.
     */
    private static boolean isRequestMaterial(String fieldName, String parentFieldName) {
        if (fieldName != null && REQUEST_MATERIAL_FIELD_NAMES.contains(normalizeFieldName(fieldName))) {
            return true;
        }
        return isHeaderContainer(parentFieldName)
                || (parentFieldName != null && REQUEST_MATERIAL_CONTAINERS.contains(normalizeFieldName(parentFieldName)));
    }

    /**
     * A field whose string value is a header or query-parameter map serialized as
     * JSON — an LLM task's {@code customHeaders} / {@code customQueryParams}. The
     * editor read ({@code ConfigSecretRedactor}) judges each entry as if it sat in
     * a real map; this scrubber saw one opaque string and kept a credential header
     * whose value has no recognisable shape.
     */
    private static boolean isEmbeddedMapName(String fieldName) {
        if (fieldName == null) {
            return false;
        }
        String name = normalizeFieldName(fieldName);
        return name.endsWith("headers") || name.endsWith("queryparams");
    }

    /**
     * The map with each entry judged under the map's own name — so a header map's
     * credential header names, and a query map's credential parameter names
     * ({@code key}, {@code sig}, …), apply — re-serialised only when something was
     * redacted. {@code null} when the value is not a JSON object.
     */
    private String scrubEmbeddedMap(String mapName, String textValue) {
        String trimmed = textValue.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            JsonNode original = objectMapper.readTree(trimmed);
            if (!(original instanceof ObjectNode)) {
                return null;
            }
            ObjectNode scrubbed = original.deepCopy();
            boolean queryMap = normalizeFieldName(mapName).endsWith("queryparams");
            Iterator<Map.Entry<String, JsonNode>> entries = scrubbed.properties().iterator();
            while (entries.hasNext()) {
                Map.Entry<String, JsonNode> entry = entries.next();
                if (!entry.getValue().isTextual()) {
                    if (entry.getValue().isValueNode() && !entry.getValue().isNull()) {
                        // A number or boolean is sent as its text, so {"sig": 1234} is a
                        // signature: judged by name like the read path's judgeEmbeddedMap.
                        // scrubNode only walks objects and arrays and passed it through.
                        String key = entry.getKey();
                        boolean credential = isSecretFieldName(key, mapName) || (queryMap && ConfigSecretRedactor.isCredentialQueryName(key))
                                || (!queryMap && ConfigSecretRedactor.isCredentialHeaderName(key));
                        if (credential) {
                            entry.setValue(new TextNode(REDACTED));
                        }
                    } else {
                        scrubNode(entry.getValue(), entry.getKey(), true);
                    }
                    continue;
                }
                String value = entry.getValue().asText();
                String replacement = scrubTextValue(entry.getKey(), mapName, value, true);
                if (replacement == null && queryMap && !value.isEmpty() && !WHOLE_POINTER.matcher(value).matches()
                        && ConfigSecretRedactor.isCredentialQueryName(entry.getKey())) {
                    replacement = REDACTED;
                }
                if (replacement != null) {
                    entry.setValue(new TextNode(replacement));
                }
            }
            return scrubbed.equals(original) ? textValue : objectMapper.writeValueAsString(scrubbed);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A field that says it holds a JSON document, e.g. {@code serviceAccountJson}.
     */
    private static boolean isEmbeddedDocumentName(String fieldName) {
        return fieldName != null && normalizeFieldName(fieldName).endsWith("json");
    }

    /**
     * Only the tokens that are credentials by their shape (see
     * {@link #EXPORT_CREDENTIAL_SHAPES}); {@code null} when nothing matched.
     */
    static String redactCredentialShapes(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        // Vault references are left out of the scan: they are pointers, kept legible,
        // and a key NAME can itself look like a credential ("${vault:sk-prod-key}"),
        // which the shape rules would otherwise rewrite into a pointer to another key.
        // Only the text between references is scanned, segment by segment, so no
        // match can reach into a reference — a connection string's password rule
        // would otherwise swallow the ${vault:pw} in
        // "jdbc:postgresql://u:${vault:pw}@db".
        var references = VAULT_REFERENCE.findAll(text);
        if (references.isEmpty()) {
            String redacted = redactShapesIn(text);
            return redacted.equals(text) ? null : redacted;
        }
        var out = new StringBuilder(text.length());
        int from = 0;
        for (var reference : references) {
            out.append(redactShapesIn(text.substring(from, reference.start()))).append(reference.text());
            from = reference.end();
        }
        out.append(redactShapesIn(text.substring(from)));
        String redacted = out.toString();
        return redacted.equals(text) ? null : redacted;
    }

    /**
     * The credential shape rules over one stretch of text that holds no reference.
     */
    private static String redactShapesIn(String segment) {
        if (segment.isEmpty()) {
            return segment;
        }
        String redacted = SecretRedactionFilter.redactCredentialShapes(segment);
        for (Pattern shape : EXPORT_CREDENTIAL_SHAPES) {
            redacted = shape.matcher(redacted).replaceAll(Matcher.quoteReplacement(SecretRedactionFilter.REDACTED));
        }
        return MONGODB_USERINFO.matcher(redacted).replaceAll("$1:" + Matcher.quoteReplacement(SecretRedactionFilter.REDACTED) + "@");
    }

    /**
     * The value scrubbed part by part when it is structured — a relative URI with a
     * query string, an embedded JSON document, a form-encoded body — or
     * {@code null} when it is none of those (the caller then judges it whole). An
     * unchanged structured value comes back unchanged.
     *
     * @param urlField
     *            whether the field holds a URL or path by its name, so the value
     *            has a query also without a leading {@code /}: the executor adds
     *            it, and the configuration read never asked for it
     */
    private String scrubStructuredText(String textValue, boolean urlField) {
        String trimmed = textValue.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            String document = scrubEmbeddedJson(trimmed);
            if (document != null) {
                // an unchanged document keeps its surrounding whitespace as well
                return document.equals(trimmed) ? textValue : document;
            }
            // A body that is JSON only once rendered: by position, as the editor read.
            String scrubbed = ConfiguredBodyMask.withoutLiterals(trimmed, REDACTED);
            if (scrubbed != null && !scrubbed.equals(trimmed)) {
                String freeText = redactFreeText(scrubbed);
                return freeText != null ? freeText : scrubbed;
            }
        }
        int queryStart = queryStart(textValue);
        if (queryStart > 0 && (textValue.startsWith("/") || urlField && !looksLikeUrl(textValue))) {
            int fragmentStart = textValue.indexOf('#', queryStart);
            String query = fragmentStart < 0 ? textValue.substring(queryStart + 1) : textValue.substring(queryStart + 1, fragmentStart);
            String path = textValue.substring(0, queryStart);
            String fragment = fragmentStart < 0 ? "" : textValue.substring(fragmentStart);
            String redactedPath = redactFreeText(path);
            return (redactedPath != null ? redactedPath : path) + "?" + scrubPairs(query, true) + fragment;
        }
        if (isFormEncoded(textValue)) {
            return scrubPairs(textValue, false);
        }
        return null;
    }

    /** A field whose text is a URL or a path, as {@code ConfigSecretRedactor}. */
    private static boolean isUrlFieldName(String fieldName) {
        String name = fieldName == null ? "" : normalizeFieldName(fieldName);
        return name.equals("path") || name.equals("uri") || name.endsWith("url");
    }

    /** The first {@code ?} that is not part of a template expression, or -1. */
    private static int queryStart(String text) {
        Matcher expressions = TEMPLATE_EXPRESSION.matcher(text);
        int question = text.indexOf('?');
        while (question >= 0 && expressions.find()) {
            if (question < expressions.start()) {
                return question;
            }
            if (question < expressions.end()) {
                question = text.indexOf('?', expressions.end());
            }
        }
        return question;
    }

    /**
     * An embedded JSON document scrubbed with the same rules, re-serialised only
     * when something was redacted — so an unchanged body template keeps its
     * formatting. {@code null} when the text is not JSON (a body template with an
     * unquoted placeholder usually is not; it gets the free-text pass instead).
     */
    private String scrubEmbeddedJson(String text) {
        try {
            JsonNode original = objectMapper.readTree(text);
            if (original == null || !(original.isObject() || original.isArray())) {
                return null;
            }
            JsonNode scrubbed = original.deepCopy();
            scrubNode(scrubbed, null, true);
            return scrubbed.equals(original) ? text : objectMapper.writeValueAsString(scrubbed);
        } catch (Exception e) {
            return null;
        }
    }

    /** Whether the whole value is {@code name=value} pairs joined by {@code &}. */
    private static boolean isFormEncoded(String value) {
        if (value.isEmpty() || value.indexOf('=') < 0) {
            return false;
        }
        for (String pair : value.split("&", -1)) {
            if (!FORM_PAIR.matcher(pair).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Each {@code name=value} pair judged on its own: a credential-named key, or a
     * value {@link SecretRedactionFilter} recognises, loses its value; a value that
     * is a vault reference or a template expression is a pointer and stays.
     *
     * @param queryString
     *            the pairs are a URI's query, whose credential parameter names
     *            ({@code key}, {@code sig}, …) the editor read redacts too — not a
     *            form body, where such a name is ordinary data
     */
    private static String scrubPairs(String pairs, boolean queryString) {
        var out = new StringBuilder(pairs.length());
        for (String pair : pairs.split("&", -1)) {
            if (!out.isEmpty()) {
                out.append('&');
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                String redacted = redactFreeText(pair);
                out.append(redacted != null ? REDACTED : pair);
                continue;
            }
            String name = pair.substring(0, eq);
            // Classified decoded as well: a server reads %61pi_key as api_key.
            String decodedName = UriRedactor.decodeQueryComponent(name);
            String rawValue = pair.substring(eq + 1);
            String decoded;
            try {
                decoded = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException malformedEscape) {
                decoded = rawValue;
            }
            boolean pointer = WHOLE_POINTER.matcher(decoded).matches();
            boolean credential = !decoded.isEmpty() && !pointer
                    && (isSecretFieldName(name, null) || isSecretFieldName(decodedName, null) || UriRedactor.isSensitiveHeaderName(decodedName)
                            || (queryString
                                    && (ConfigSecretRedactor.isCredentialQueryName(name) || ConfigSecretRedactor.isCredentialQueryName(decodedName)))
                            || redactFreeText(decoded) != null);
            out.append(name).append('=').append(credential ? REDACTED : rawValue);
        }
        return out.toString();
    }

    /**
     * {@link SecretRedactionFilter#redact} over free text, with template
     * expressions masked so they are never mistaken for the value of a credential
     * key; {@code null} when nothing was redacted.
     */
    static String redactFreeText(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        List<String> masked = new ArrayList<>();
        Matcher expressions = TEMPLATE_EXPRESSION.matcher(text);
        var maskedText = new StringBuilder(text.length());
        while (expressions.find()) {
            expressions.appendReplacement(maskedText, Matcher.quoteReplacement(MASK_OPEN + Integer.toString(masked.size()) + MASK_CLOSE));
            masked.add(expressions.group());
        }
        expressions.appendTail(maskedText);
        String input = maskedText.toString();
        String redacted = SecretRedactionFilter.redact(input);
        if (redacted.equals(input)) {
            return null;
        }
        return restoreMasks(redacted, masked);
    }

    /** Puts every masked original back into {@code redacted}, in one pass. */
    private static String restoreMasks(String redacted, List<String> masked) {
        if (masked.isEmpty()) {
            return redacted;
        }
        // Every mask restored in ONE pass. A String.replace per expression was
        // O(expressions x length), and a three-character {a} is an expression.
        Matcher masks = MASK.matcher(redacted);
        var restored = new StringBuilder(redacted.length());
        while (masks.find()) {
            // The mask characters are private-use code points, but nothing stops the
            // input from carrying them itself: a digit run too long for an int is not one
            // of our masks and is left as it was.
            String original = masks.group();
            try {
                int index = Integer.parseInt(masks.group(1));
                if (index < masked.size()) {
                    original = masked.get(index);
                }
            } catch (NumberFormatException notOurMask) {
                // keep the token unchanged
            }
            masks.appendReplacement(restored, Matcher.quoteReplacement(original));
        }
        masks.appendTail(restored);
        return restored.toString();
    }

    /**
     * The original whole-value decision: references, credential names, URLs and the
     * entropy heuristic.
     */
    private String scrubSingleValue(String fieldName, String parentFieldName, String textValue, boolean embedded) {
        // A vault reference is a pointer to a secret, not a secret, and is left
        // legible so an operator can still see WHICH key the config used. A
        // connection reference is the same kind of pointer one level up — the
        // connection document holds the vault references — and it sits in exactly
        // the fields this scrubber otherwise redacts (an Authorization header, an
        // apiKey), so without its own exemption every exported httpcall header
        // reading ${connection:jira} came back as ${vault:REDACTED} and the
        // reference was lost before the archive was even written.
        //
        // The two exemptions differ in width, on purpose. "Bearer ${vault:k}" is a
        // legitimate shape, so a vault reference exempts the value it sits in. A
        // connection reference is legitimate ONLY on its own — every outbound path
        // refuses "Bearer sk-… ${connection:jira}" through
        // ConnectionReference.requireSole — so exempting a value that merely contains
        // one would keep a literal credential legible for the sake of a config that
        // cannot run. A sole reference passes; a mixed value is judged like any other.
        //
        // The exemption speaks for one value, and a URL is not one value: it is a
        // host, a path and a set of independent query parameters. Read over a whole
        // URL, "carries a reference somewhere" exempted the LIVE credential sitting
        // in the next parameter —
        // `?api_key=${vault:k}&access_token=<plaintext>` was exported intact. A URL
        // is therefore always handed to the part-by-part pass below, which judges
        // each parameter on its own.
        // A connection string under a credential name — connectionString, recognised by
        // name since the read rules were adopted — whose ONLY secret is a vault
        // reference in the userinfo password slot:
        // "jdbc:postgresql://app:${vault:db-password}@db.internal:5432/eddi". It is
        // kept as written, so the export keeps the pointer and the host. Nothing else
        // is: any other credential-named value containing "://" is judged by the rules
        // below and, being a literal, masked whole. Judging such values part by part
        // kept whatever sat outside the password slot — "hunter2://${vault:k}", a
        // literal in the path, the fragment or a query value — and a scheme grammar
        // cannot tell a password from a scheme name, so the shape is matched exactly:
        // no query, no fragment, no second reference, nothing but a username before the
        // slot.
        if (isSecretFieldName(fieldName, parentFieldName) && VAULT_PASSWORD_SLOT_URL.matcher(textValue).matches()) {
            return textValue;
        }
        if (!looksLikeUrl(textValue)) {
            if (SOLE_CONNECTION_REFERENCE.matcher(textValue).matches()) {
                return null;
            }
            if (textValue.contains("${vault:") || textValue.contains("${eddivault:")) {
                // "Contains a reference" is not "is a reference". A value built from
                // references, optionally with fixed scaffolding like "Bearer ", is a
                // legitimate shape and is left legible so an operator can still read
                // WHICH key the config used. But a value that pairs a reference with a
                // real credential — "Bearer sk-live-… ${vault:x}" — must NOT ride the
                // exemption: the plaintext half would then be exported verbatim. Strip
                // the references and judge only what is left.
                // The linear scanner, not a regex: replaceAll over [^}]* rescans to the
                // end of the text at every unterminated opener.
                String remainder = VAULT_REFERENCE.replaceAll(textValue, reference -> "");
                // The non-reference remainder itself looks like a secret, so redact the
                // whole value rather than leak the plaintext half. Losing the pointer
                // costs nothing — this value could never be a valid single credential.
                if (containsSecretMaterial(remainder)) {
                    return REDACTED;
                }
                // In a credential-named field the entropy test is not enough: a short or
                // low-entropy password ("hunter2 ${vault:k}") passes it and would be
                // exported verbatim. There, only a scheme word and separators may sit
                // beside the reference; anything else redacts the value.
                if (isSecretFieldName(fieldName, parentFieldName) && !isReferenceScaffolding(remainder)) {
                    return REDACTED;
                }
                return null;
            }
        }

        // Check 1: Known secret field names — for a literal. A value made only of
        // references and templates (${vars:x}, ${vars.x}, {properties.key},
        // ${context:…}), optionally with a scheme word ("Bearer ${vars.t}"), is a
        // pointer: the read redaction keeps it (ConfigSecretRedactor.isLiteral) and so
        // does the export now, or the export → import round trip replaced a configured
        // reference with a placeholder. Whatever sits beside a reference is still
        // judged — "sk-… ${vars.x}" or "prefix {properties.t}" is a literal and is
        // masked whole, exactly as the read masks it. Vault references were decided
        // above, by the stricter scaffolding rule. A pointer is returned as it is, so
        // the free-text shape scan that follows a null cannot take "Bearer ${vars.t}"
        // for a bearer token.
        if (isSecretFieldName(fieldName, parentFieldName)) {
            return ConfigSecretRedactor.isLiteral(textValue) ? REDACTED : textValue;
        }

        // Check 2: a credential embedded in a URL. Neither of the other checks can
        // see one — the field is called "targetServerUrl", not "apiKey", and
        // KEY_LIKE_PATTERN requires a WHOLE-string match, which the ':', '/', '?'
        // and '=' of a URL all defeat. So https://user:pass@host and ?api_key=…
        // survived export untouched. Only the credential segment is replaced, not
        // the whole value: an exported config whose target host has become a
        // placeholder is neither reviewable nor importable.
        if (looksLikeUrl(textValue)) {
            // The scrubber's own marker, not the approval card's <REDACTED>: this
            // value goes into an exported config, where the angle brackets are not
            // URI characters and a vault placeholder is both legible and what the
            // importer expects an operator to replace.
            String redactedUrl = redactCredentialQueryValues(UriRedactor.redactUriKeepingReferences(textValue, REDACTED));
            return redactedUrl.equals(textValue) ? null : redactedUrl;
        }

        // Check 3: Shannon entropy on key-like strings — but never on a
        // field whose meaning is fixed by the configuration schema.
        if (!isStructuralFieldName(fieldName, parentFieldName, embedded) && !isWordIdentifierId(fieldName, parentFieldName, textValue, embedded)
                && isSecretLikeToken(textValue, !strict && (embedded || isRequestMaterial(fieldName, parentFieldName)))) {
            return REDACTED;
        }

        return null;
    }

    /**
     * The URL with the value of every query parameter whose NAME marks a credential
     * — by the rule editor reads apply
     * ({@link ConfigSecretRedactor#isCredentialQueryName}: {@code key},
     * {@code sig}, {@code signature}, {@code accessKey} …) — replaced by
     * {@link #REDACTED}.
     * <p>
     * {@link UriRedactor} judges a parameter by its value's shape and by the header
     * words, which an opaque signed-URL signature under {@code sig} passes. An
     * editor's GET hid that value while the export carried it, so the archive was
     * the way to read it back. A pointer (a vault reference or a template
     * expression) stays, as it does everywhere else.
     */
    private static String redactCredentialQueryValues(String url) {
        int queryStart = url.indexOf('?');
        if (queryStart < 0) {
            return url;
        }
        int fragmentStart = url.indexOf('#', queryStart);
        String query = fragmentStart < 0 ? url.substring(queryStart + 1) : url.substring(queryStart + 1, fragmentStart);
        String fragment = fragmentStart < 0 ? "" : url.substring(fragmentStart);
        var out = new StringBuilder(query.length());
        for (String pair : query.split("&", -1)) {
            if (!out.isEmpty()) {
                out.append('&');
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.append(pair);
                continue;
            }
            String name = pair.substring(0, eq);
            // Classified decoded as well: a server reads %73ig as sig.
            String decodedName = UriRedactor.decodeQueryComponent(name);
            String rawValue = pair.substring(eq + 1);
            String decoded;
            try {
                decoded = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException malformedEscape) {
                decoded = rawValue;
            }
            boolean credential = !decoded.isEmpty() && !WHOLE_POINTER.matcher(decoded).matches()
                    && (ConfigSecretRedactor.isCredentialQueryName(name) || ConfigSecretRedactor.isCredentialQueryName(decodedName));
            out.append(name).append('=').append(credential ? REDACTED : rawValue);
        }
        return url.substring(0, queryStart) + "?" + out + fragment;
    }

    /**
     * Any {@code scheme://authority} value, not just the two web schemes.
     * <p>
     * The per-component pass is what pulls a password out of a URI's userinfo, and
     * restricting the gate to http and https meant a connection string never
     * reached it: {@code mongodb://user:pw@host/db} is exactly the shape EDDI's own
     * configuration uses, and its password is not caught by the whole-value checks
     * either — the {@code :}, {@code /}, {@code ?} and {@code =} of a URI defeat
     * the key-like pattern the entropy check requires. So it was exported verbatim.
     * {@code wss://}, {@code redis://}, {@code amqp://} and {@code postgresql://}
     * carry credentials the same way.
     * <p>
     * Matching the RFC 3986 scheme grammar rather than listing schemes: the next
     * one nobody thought of is the one that leaks. {@link UriRedactor#redactUri} is
     * scheme-agnostic, and returns the value unchanged when nothing needed
     * redacting, so widening the gate cannot over-redact a value that is not a URI.
     */
    private static boolean looksLikeUrl(String value) {
        return SCHEME_PREFIX.matcher(value.trim()).find();
    }

    /**
     * Whether a field name marks its value as a credential.
     * <p>
     * The exact-name set alone missed every unconventional spelling.
     * {@code X-Api-Token} normalizes to {@code xapitoken}, which is in no set, so
     * it fell through to the entropy heuristic — and that requires a whole-string
     * match, so {@code Bearer abc…} with its space never matched either. The result
     * was an Authorization-equivalent header exported in full.
     * <p>
     * Two additions, deliberately asymmetric:
     * <ul>
     * <li>a name ENDING in token/secret/password/credential(s)/authorization is a
     * credential wherever it appears, unless a quantity qualifier in front of the
     * suffix makes it a count — see {@link #QUANTITY_QUALIFIERS};</li>
     * <li>a name ending in {@code key}, and the shared header rule
     * {@link UriRedactor#isSensitiveHeaderName(String)}, count only INSIDE a header
     * map. Applied globally, {@code endsWith("key")} would redact
     * {@code publicKey}, {@code groupKey} and every other structural identifier,
     * and export → import is the one round trip that must stay lossless.</li>
     * </ul>
     */
    private static boolean isSecretFieldName(String fieldName, String parentFieldName) {
        if (fieldName == null) {
            return false;
        }
        String name = normalizeFieldName(fieldName);
        // A plural is the same field. "apiKeys" normalizes to apikeys, which is in
        // no set and matches no suffix, so a LIST of credentials — the one shape
        // the array fix above exists to reach — was still exported verbatim.
        String singular = singularize(name);
        if (SECRET_FIELD_NAMES.contains(name) || SECRET_FIELD_NAMES.contains(singular)) {
            return true;
        }
        for (String suffix : SECRET_FIELD_NAME_SUFFIXES) {
            if (isCredentialSuffix(name, suffix, fieldName) || isCredentialSuffix(singular, suffix, fieldName)) {
                return true;
            }
        }
        // Never narrower than the editor read: whatever ConfigSecretRedactor hides
        // from a GET by its name alone (connectionString, nonAzureApiKey,
        // secretAccessKey, any *ApiKey / *SecretKey, and in a query-parameter map
        // key, sig, subscriptionKey, ...) is redacted here too. This scrubber judged
        // those by entropy and shape instead, so a low-entropy literal such as
        // nonAzureApiKey = "my-litellm-master-key" was hidden on GET and exported
        // in clear.
        if (ConfigSecretRedactor.isCredentialName(fieldName)
                || (isQueryParamContainer(parentFieldName) && ConfigSecretRedactor.isCredentialQueryName(fieldName))) {
            return true;
        }
        if (!isHeaderContainer(parentFieldName)) {
            return false;
        }
        // endsWith("key") stays header-local and stays broader than the shared
        // rule: a vendor names its credential header Ocp-Apim-Subscription-Key,
        // which no curated word list predicts. The rest of the header decision is
        // the shared one, so a header this scrubber exports and the same header on
        // an approval card cannot disagree about what is a credential. A Cookie
        // header is a session credential by definition (security review M8).
        return name.endsWith("key") || name.equals("cookie") || name.equals("setcookie") || UriRedactor.isSensitiveHeaderName(fieldName);
    }

    /**
     * Whether {@code name} ends in a credential suffix and is not a count of them.
     */
    private static boolean isCredentialSuffix(String name, String suffix, String originalFieldName) {
        return name.endsWith(suffix) && !startsWithQuantityWord(originalFieldName);
    }

    /**
     * Whether the name's FIRST WORD measures a quantity.
     * <p>
     * A raw prefix test is not enough, and the difference leaks credentials.
     * Normalizing strips the separators that say where the first word ends, so
     * {@code minioSecret} becomes {@code miniosecret} — which begins with
     * {@code min}, took the exemption, and left a real credential in the export in
     * plaintext. {@code numericToken} went the same way. Splitting the ORIGINAL
     * name keeps the camel-case and separator boundaries, so {@code maxTokens}
     * stays exempt for the reason it is meant to be and {@code minioSecret} does
     * not.
     */
    private static boolean startsWithQuantityWord(String fieldName) {
        List<String> words = UriRedactor.splitWords(fieldName);
        return !words.isEmpty() && QUANTITY_QUALIFIERS.contains(words.get(0));
    }

    /**
     * Drops one trailing {@code s}. Crude on purpose: it exists to make
     * {@code apiKeys} match {@code apikey}, and a scrubber that over-matches a
     * plural costs an export a redacted field, while one that under-matches costs a
     * credential.
     */
    private static String singularize(String name) {
        return name.length() > 1 && name.endsWith("s") ? name.substring(0, name.length() - 1) : name;
    }

    /** Whether an enclosing field name denotes a map of HTTP headers. */
    private static boolean isHeaderContainer(String parentFieldName) {
        return parentFieldName != null && normalizeFieldName(parentFieldName).endsWith("headers");
    }

    /**
     * Whether an enclosing field name denotes a query-parameter map — the same test
     * {@link ConfigSecretRedactor} applies, so the two agree on which map's
     * {@code key} or {@code sig} entry is a credential.
     */
    private static boolean isQueryParamContainer(String parentFieldName) {
        return parentFieldName != null && normalizeFieldName(parentFieldName).endsWith("queryparams");
    }

    /**
     * Case-folds a field name and drops the separators that distinguish
     * {@code X-Api-Token} from {@code x_api_token} from {@code xApiToken}.
     * Underscore is included — without it {@code api_token} and {@code apiToken}
     * were two different names to every set in this class.
     */
    private static String normalizeFieldName(String fieldName) {
        return fieldName.toLowerCase(Locale.ROOT).replaceAll("[\\-._]", "");
    }

    /**
     * Whether this field's meaning is fixed by the configuration schema, so its
     * value cannot be a credential no matter how random it looks.
     * <p>
     * The entropy heuristic cannot tell a long identifier from a long key —
     * {@code dynamicvaluematcher} scores 3.68 bits/char and
     * {@code currentWeatherDescription} 3.57, both over the 3.5 threshold. Because
     * this scrubber runs on the export path, that silently rewrote structural
     * values to {@code ${vault:REDACTED}} and produced ZIPs EDDI could not import:
     * a behaviour condition whose {@code type} no longer resolves to any condition
     * class, property names and {@code fromObjectPath} expressions replaced by a
     * vault reference. Export → import is the one round trip that must be lossless.
     * <p>
     * These names are discriminators and identifiers the engine resolves — a
     * condition {@code type} names a class, {@code fromObjectPath} names a memory
     * path — so exempting them costs no secret coverage. Field-name detection
     * (check 1) still runs first, so a field actually called {@code token} or
     * {@code apiKey} is redacted regardless of what this returns.
     */
    private boolean isStructuralFieldName(String fieldName, String parentFieldName, boolean embedded) {
        if (fieldName == null) {
            return false;
        }
        String name = normalizeFieldName(fieldName);
        if (AUTH_TYPE_FIELD.equals(name)) {
            // The connection enum is a member of the connection document itself. An
            // authType nested anywhere else — an httpcall's custom query parameter, a
            // header, a map inside a string — is caller-defined data and is judged.
            return !strict && parentFieldName == null && !embedded;
        }
        return STRUCTURAL_FIELD_NAMES.contains(name);
    }

    /**
     * An {@code id} field whose value is a {@link #WORD_IDENTIFIER} — an LLM task's
     * {@code "googleWorkspaceAssistant"} scores over the entropy threshold and was
     * exported as a placeholder.
     */
    private boolean isWordIdentifierId(String fieldName, String parentFieldName, String value, boolean embedded) {
        // Only the configuration's own identifier, never a caller-defined parameter of
        // the same name: an "id" in a query-parameter or header map, or inside a
        // string-embedded document, is outbound data and is judged by entropy.
        if (strict || embedded || isRequestMaterial(fieldName, parentFieldName) || isQueryParamContainer(parentFieldName) || fieldName == null) {
            return false;
        }
        if ("id".equals(normalizeFieldName(fieldName)) && WORD_IDENTIFIER.matcher(value).matches()) {
            return true;
        }
        // A resource id EDDI generated itself: a UUID (every id on PostgreSQL, and a
        // schedule's id on both stores) or a MongoDB ObjectId, in a field named as an
        // id. A UUID scores over the entropy threshold about half the time, so an
        // export scrubbed a schedule's id and, on PostgreSQL, its
        // persistentConversationId to the placeholder: the imported schedule lost the
        // conversation it continues. The exact shape is required, so a random token
        // in such a field is still judged.
        return isIdFieldName(fieldName) && RESOURCE_ID.matcher(value).matches();
    }

    /**
     * {@code id}, or a name ending in {@code Id}, {@code _id} or {@code -id}
     * ({@code agentId}, {@code persistentConversationId}) — not every name ending
     * in "id" ({@code paid}, {@code valid}), and never one whose stem names a
     * credential: a HashiCorp AppRole {@code secret_id} is a UUID and a credential,
     * and {@code secretId}, {@code apiKeyId} or {@code tokenId} may be one too.
     */
    static boolean isIdFieldName(String fieldName) {
        if ("id".equalsIgnoreCase(fieldName)) {
            return true;
        }
        boolean idSuffix = fieldName.endsWith("Id") || fieldName.endsWith("ID") || fieldName.endsWith("_id") || fieldName.endsWith("-id");
        if (!idSuffix) {
            return false;
        }
        String stem = fieldName.substring(0, fieldName.length() - (fieldName.endsWith("Id") || fieldName.endsWith("ID") ? 2 : 3))
                .toLowerCase(Locale.ROOT);
        return CREDENTIAL_STEM_WORDS.stream().noneMatch(stem::contains);
    }

    /** Words that, in the stem of an id-named field, mark a possible credential. */
    private static final List<String> CREDENTIAL_STEM_WORDS = List.of("secret", "key", "token", "password", "credential");

    /**
     * Whether any segment of {@code remainder} looks like a secret — the same
     * length/key-shape/entropy heuristic {@code scrubTextValue} check 3 applies to
     * a whole value, run per segment here because the remainder of a
     * vault-reference value ("Bearer sk-live-…") is not a single token. Segments
     * are split on every character the key pattern does not admit (see
     * {@link #NON_KEY_CHARACTERS}), not just whitespace, so a credential followed
     * by a comma or wrapped in quotes is still judged on its own.
     * <p>
     * JSON member names without a digit ({@link #JSON_MEMBER_NAME}) are taken out
     * first, and a template path inside an expression
     * ({@code {json:serialize(properties.x)}}) is exempt by
     * {@link #isSecretLikeToken(String)}: an httpcall body template that also
     * carries one vault reference was otherwise judged on its pointers and its key
     * names, any of which can score over the threshold, and the whole body was
     * exported as {@code ${vault:REDACTED}}. Expressions are not removed whole, so
     * a literal inside one ({@code {properties.t.or('<key>')}}) is still judged,
     * and the credential shape rules still run over the whole value afterwards.
     * <p>
     * Field names are judged separately, by the caller — see
     * {@link #isReferenceScaffolding(String)}.
     */
    private boolean containsSecretMaterial(String remainder) {
        if (remainder == null || remainder.isBlank()) {
            return false;
        }
        String literals = strict
                ? remainder
                : JSON_MEMBER_NAME.matcher(remainder)
                        .replaceAll(match -> shannonEntropy(match.group(1)) > MEMBER_NAME_ENTROPY_CEILING
                                ? Matcher.quoteReplacement(match.group())
                                : " ");
        if (literals.isBlank()) {
            return false;
        }
        String text = literals.trim();
        int start = 0;
        Matcher separator = NON_KEY_CHARACTERS.matcher(text);
        while (start <= text.length()) {
            int end = separator.find() ? separator.start() : text.length();
            String token = text.substring(start, end);
            if (!token.isEmpty() && isSecretLikeToken(token, !strict && TEMPLATE_DATA_PATH.matcher(token).matches() && isQuoted(text, start))) {
                return true;
            }
            if (end >= text.length()) {
                break;
            }
            start = separator.end();
        }
        return false;
    }

    /**
     * Whether the token starting at {@code start} is quoted text: right behind a
     * quote, or inside a single-quoted Qute argument of the {@code {…}} expression
     * it sits in. A quoted argument is a literal the author wrote, never a path
     * into the data model, so {@link #TEMPLATE_DATA_PATH} does not apply to it.
     */
    private static boolean isQuoted(String text, int start) {
        if (start > 0 && (text.charAt(start - 1) == '\'' || text.charAt(start - 1) == '"')) {
            return true;
        }
        int open = text.lastIndexOf('{', start);
        int quotes = 0;
        for (int i = open + 1; i < start; i++) {
            if (text.charAt(i) == '\'') {
                quotes++;
            }
        }
        return open >= 0 && quotes % 2 == 1;
    }

    /**
     * The entropy heuristic for one token: long enough, key-shaped, random enough —
     * and not a path into the template data model ({@link #TEMPLATE_DATA_PATH}).
     */
    private boolean isSecretLikeToken(String token) {
        return isSecretLikeToken(token, false);
    }

    private boolean isSecretLikeToken(String token, boolean quoted) {
        if (token.length() < MIN_ENTROPY_LENGTH || !KEY_LIKE_PATTERN.matcher(token).matches()) {
            return false;
        }
        if (strict) {
            return shannonEntropy(token) > ENTROPY_THRESHOLD;
        }
        if (!quoted && TEMPLATE_DATA_PATH.matcher(token).matches()) {
            return false;
        }
        if (RELATIVE_URL_PATH.matcher(token).matches() && !hasRandomLookingSegment(token)) {
            // "/administration/agents/setup" scores over the threshold as a whole, so
            // an httpcall's request.path was exported as a placeholder. A path of
            // word-like segments is judged segment by segment: a long credential
            // segment is still caught, ordinary words are not. A path with a segment
            // that holds a digit falls through and is judged whole.
            for (String segment : token.substring(1).split("/")) {
                if (isSecretLikeToken(segment)) {
                    return true;
                }
            }
            return false;
        }
        return shannonEntropy(token) > ENTROPY_THRESHOLD;
    }

    /**
     * Whether any segment of a relative path is a {@link #RANDOM_LOOKING_SEGMENT}.
     */
    private static boolean hasRandomLookingSegment(String path) {
        for (String segment : path.substring(1).split("/")) {
            if (RANDOM_LOOKING_SEGMENT.matcher(segment).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the non-reference remainder of a value is only scaffolding: nothing,
     * separators, or an authorization-scheme word ({@link #AUTH_SCHEME_WORDS}).
     * {@code "Bearer "} and the {@code ":"} of {@code "${vault:u}:${vault:p}"} are;
     * {@code "hunter2 "} is not. An allow-list, because in a credential-named field
     * a word that is not a known scheme cannot be told apart from a short password.
     */
    private static boolean isReferenceScaffolding(String remainder) {
        for (String word : remainder.split("[^a-zA-Z0-9\\-]+")) {
            if (!word.isEmpty() && !AUTH_SCHEME_WORDS.contains(word.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        // The words alone are not the whole remainder: a password made only of
        // symbols ("!!!${vault:k}") or of non-ASCII letters splits into no word and
        // passed as scaffolding, so the export kept a literal the read masks. Only
        // the characters ConfigSecretRedactor.isLiteral accepts beside a reference
        // are scaffolding: whitespace, ASCII letters, digits and '-', and the
        // separators a scheme uses (':' ',' ';' '=').
        for (int i = 0; i < remainder.length(); i++) {
            char c = remainder.charAt(i);
            boolean scaffolding = Character.isWhitespace(c) || (c < 128 && (Character.isLetterOrDigit(c) || c == '-')) || c == ':'
                    || c == ',' || c == ';' || c == '=';
            if (!scaffolding) {
                return false;
            }
        }
        return true;
    }

    /**
     * Calculate Shannon entropy of a string (bits per character). Higher entropy =
     * more randomness = more likely to be an API key / secret.
     */
    static double shannonEntropy(String s) {
        if (s == null || s.isEmpty())
            return 0.0;

        int[] freq = new int[256];
        for (int i = 0; i < s.length(); i++) {
            freq[s.charAt(i) & 0xFF]++;
        }

        double entropy = 0.0;
        double len = s.length();
        for (int f : freq) {
            if (f > 0) {
                double p = f / len;
                entropy -= p * (Math.log(p) / Math.log(2));
            }
        }
        return entropy;
    }
}
