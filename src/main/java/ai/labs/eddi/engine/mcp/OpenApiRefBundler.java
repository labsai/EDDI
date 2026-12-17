/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.parser.ObjectMapperFactory;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Inlines every external {@code $ref} of an OpenAPI document before
 * swagger-parser sees it, so the parser never touches the network.
 * <p>
 * swagger-parser, asked to resolve, fetched a remote {@code $ref} with its own
 * {@code HttpURLConnection} client: a deny-list of its own that misses
 * {@code 100.64.0.0/10} (Alibaba's metadata service at
 * {@code 100.100.100.200}), Azure's {@code 168.63.129.16} and Oracle's
 * {@code 192.0.0.192}, ignores {@code eddi.security.ssrf-protection.*},
 * resolves the host again after checking it, follows same-scheme redirects
 * unchecked and reads the body without a limit. Here each referenced document
 * is fetched by {@link OpenApiSpecFetcher} instead — the deployment's
 * {@code OutboundTargetPolicy} on every hop, the same size cap as the spec
 * itself — and the referenced node is copied in place of the reference. What
 * the parser gets afterwards holds internal ({@code #/…}) references only,
 * which {@link #bundle} verifies before returning.
 * <p>
 * Bounded: at most {@value #MAX_REMOTE_DOCUMENTS} distinct documents, their
 * combined size at most {@link OpenApiSpecFetcher#MAX_SPEC_BYTES}, a reference
 * chain at most {@value #MAX_REF_DEPTH} deep and at most
 * {@value #MAX_EXPANDED_NODES} nodes written — so a document that references
 * the same large schema many times over cannot expand without limit. A
 * reference that leads back into a chain being expanded (a recursive schema) is
 * replaced by an empty schema rather than expanded forever. A reference that
 * cannot be fetched or does not point at a node is refused with the reason.
 * <p>
 * A textual {@code $id} is removed from the output: in an OpenAPI 3.1 schema it
 * is the base the parser would resolve that schema's references against, and
 * every reference has been resolved here already. That base is not tracked: a
 * relative or {@code #} reference inside a schema whose {@code $id} names a
 * different base is refused, rather than resolved against the document's own
 * URL and so against the wrong schema. The serialized result is capped at
 * {@value #MAX_SERIALIZED_CHARS} characters while it is written.
 */
final class OpenApiRefBundler {

    private static final Logger LOGGER = Logger.getLogger(OpenApiRefBundler.class);

    /** Distinct remote documents a spec may reference, directly or not. */
    static final int MAX_REMOTE_DOCUMENTS = 32;

    /** Longest chain of references followed into remote documents. */
    static final int MAX_REF_DEPTH = 16;

    /** Most JSON nodes the bundled document may hold. */
    static final int MAX_EXPANDED_NODES = 500_000;

    /**
     * Most characters the bundled document may serialize to: twice the cap on one
     * fetched spec, room for a spec plus the documents it references.
     */
    static final int MAX_SERIALIZED_CHARS = 32 * 1024 * 1024;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final OpenApiSpecFetcher fetcher;
    private final String rootUrl;
    /** Whether the root document was classified internal when it was fetched. */
    private final boolean rootInternal;
    private final Map<String, Doc> documents = new HashMap<>();
    private long fetchedBytes;
    private int expandedNodes;
    /**
     * Distinct documents fetched: {@link #documents} also holds redirect aliases.
     */
    private int fetchedDocuments;
    /**
     * How many enclosing objects carry an {@code $id} that changes the base URI.
     */
    private int foreignBaseDepth;
    /**
     * Schemas a remote discriminator mapping names, moved into the root: key to
     * name.
     */
    private final Map<String, String> relocatedNames = new HashMap<>();
    /** Their expanded content, by the root component name they were given. */
    private final ObjectNode relocated = NODES.objectNode();
    /** The next suffix to try per name stem, so suffixes are not searched again. */
    private final Map<String, Integer> nextSuffix = new HashMap<>();
    /** Component schema names the root document already has. */
    private final Set<String> rootSchemaNames = new HashSet<>();
    /**
     * Referenced nodes already given the downloaded-document checks, by key and
     * context: a node referenced many times is checked once.
     */
    private final Set<String> checkedTargets = new HashSet<>();

    /**
     * @param internal
     *            whether the document was classified internal when it was fetched;
     *            the only basis of the same-origin {@code $ref} exemption
     */
    private record Doc(String url, JsonNode tree, boolean root, boolean internal) {
    }

    private OpenApiRefBundler(OpenApiSpecFetcher fetcher, String rootUrl, boolean rootInternal) {
        this.fetcher = fetcher;
        this.rootUrl = rootUrl;
        this.rootInternal = rootInternal;
    }

    /**
     * {@code content} with its external references inlined, or {@code content}
     * itself when it has none.
     *
     * @param content
     *            the spec, JSON or YAML
     * @param location
     *            the URL it was read from, against which its relative references
     *            resolve; {@code null} for an inline spec, whose external
     *            references must then be absolute http(s) URLs
     * @param fetcher
     *            fetches every referenced document
     * @throws IllegalArgumentException
     *             when a reference is refused by the outbound policy, cannot be
     *             fetched or read, does not point at a node, or a limit is exceeded
     */
    static String bundle(String content, String location, OpenApiSpecFetcher fetcher) {
        return bundle(content, location, fetcher, MAX_SERIALIZED_CHARS);
    }

    /** {@link #bundle(String, String, OpenApiSpecFetcher)} with its output cap. */
    static String bundle(String content, String location, OpenApiSpecFetcher fetcher, int maxSerializedChars) {
        return bundle(content, location, false, fetcher, maxSerializedChars);
    }

    /**
     * {@link #bundle(String, String, OpenApiSpecFetcher)} for a spec whose
     * {@code location} was classified internal when it was fetched
     * ({@link OpenApiSpecFetcher.FetchedSpec#internal}): its same-origin references
     * then resolve on that internal host.
     */
    static String bundle(String content, String location, boolean locationInternal, OpenApiSpecFetcher fetcher) {
        return bundle(content, location, locationInternal, fetcher, MAX_SERIALIZED_CHARS);
    }

    private static String bundle(String content, String location, boolean locationInternal, OpenApiSpecFetcher fetcher,
                                 int maxSerializedChars) {
        JsonNode root = McpApiToolBuilder.deserializeLikeParser(content);
        if (root == null) {
            return content;
        }
        if (!needsBundling(root)) {
            // Nothing to inline, but the other reference-bearing fields are checked all
            // the same: a discriminator mapping is not a $ref and still makes the parser
            // fetch.
            requireInternalRefsOnly(root);
            return content;
        }
        var bundler = new OpenApiRefBundler(fetcher, location == null ? null : withoutFragment(URI.create(location)), locationInternal);
        root.path("components").path("schemas").properties().forEach(entry -> bundler.rootSchemaNames.add(entry.getKey()));
        JsonNode bundled = bundler.expand(root, new Doc(bundler.rootUrl, root, true, bundler.rootInternal), new ArrayDeque<>());
        bundler.attachRelocated(bundled);
        if (root.path("openapi").asText("").startsWith("3.0")) {
            expressBooleanPropertySchemasFor30(bundled);
        }
        requireInternalRefsOnly(bundled);
        // Written through a bounded writer, not into one String: inlining shares a
        // referenced value instead of copying it, so the node cap does not measure
        // output size - a 1 MB description referenced 10,000 times serializes to
        // 10 GB. The writer refuses past the cap as it is written.
        var out = new BoundedWriter(maxSerializedChars);
        try {
            ObjectMapperFactory.createJson().writeValue(out, bundled);
        } catch (IOException e) {
            throw new IllegalArgumentException("OpenAPI spec is larger than " + maxSerializedChars
                    + " characters once its $refs are inlined, or could not be re-serialized; refused", e);
        }
        return out.toString();
    }

    /**
     * OpenAPI 3.0 has no boolean schemas, and swagger-parser drops a property whose
     * schema is {@code false} - which leaves the property allowed under an
     * {@code additionalProperties} schema although the merge forbade it. For a 3.0
     * document a boolean property schema is written the way 3.0 can say it:
     * {@code false} as {@code {"not": {}}}, {@code true} as {@code {}}.
     */
    private static void expressBooleanPropertySchemasFor30(JsonNode bundled) {
        forEachKeywordObject(bundled, Context.KEYWORDS, node -> {
            if (node.get("properties") instanceof ObjectNode properties) {
                for (Map.Entry<String, JsonNode> property : properties.properties()) {
                    if (property.getValue().isBoolean()) {
                        ObjectNode schema = NODES.objectNode();
                        if (!property.getValue().asBoolean()) {
                            schema.putObject("not");
                        }
                        property.setValue(schema);
                    }
                }
            }
        });
    }

    /** Collects serialized output and refuses to grow past a fixed size. */
    static final class BoundedWriter extends Writer {
        private final StringBuilder out = new StringBuilder();
        private final int limit;

        BoundedWriter(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(char[] buffer, int offset, int length) throws IOException {
            if ((long) out.length() + length > limit) {
                throw new IOException("serialized output exceeds " + limit + " characters");
            }
            out.append(buffer, offset, length);
        }

        @Override
        public void flush() {
            // in memory
        }

        @Override
        public void close() {
            // in memory
        }

        @Override
        public String toString() {
            return out.toString();
        }
    }

    /**
     * Whether {@code root} holds an external {@code $ref} or a textual {@code $id}.
     */
    private static boolean needsBundling(JsonNode root) {
        boolean[] found = {false};
        forEachKeywordObject(root, Context.KEYWORDS, node -> {
            JsonNode ref = node.get("$ref");
            JsonNode id = node.get("$id");
            if (ref != null && ref.isTextual() && !ref.asText().trim().startsWith("#") || id != null && id.isTextual()) {
                found[0] = true;
            }
        });
        return found[0];
    }

    /**
     * Fields whose value is the spec author's data, not OpenAPI structure: an
     * {@code example}, {@code default}, {@code const} or {@code enum} value, an
     * Example Object's {@code value}, a JSON Schema {@code examples} array, and any
     * {@code x-} extension. A {@code $ref} inside one is a value like any other —
     * an example payload may well hold one — and is neither a reference nor
     * fetched.
     */
    private static final Set<String> LITERAL_FIELDS = Set.of("example", "default", "const", "enum", "value");

    /**
     * Fields whose value maps names to OpenAPI objects: inside one, a key is a name
     * (a property may be called {@code example}), never a keyword.
     */
    private static final Set<String> NAME_MAPS = Set.of("properties", "patternProperties", "$defs", "definitions", "dependentSchemas",
            "schemas", "parameters", "responses", "examples", "headers", "requestBodies", "securitySchemes", "links", "callbacks",
            "pathItems", "paths", "webhooks", "content", "encoding", "variables");

    /** What the keys of an object are. */
    enum Context {
        /** OpenAPI or JSON Schema keywords, and x- extensions. */
        KEYWORDS,
        /** The Components Object: keywords, whose maps hold no extensions. */
        COMPONENTS,
        /**
         * Names only ({@code components.schemas}, {@code properties}): a schema may be
         * called {@code x-tenant}.
         */
        NAMES,
        /** Names plus x- extensions: the Paths, Responses and Callback Objects. */
        NAMES_WITH_EXTENSIONS,
        /** A map of names to Callback Objects. */
        CALLBACKS,
        /** A map of names to Link Objects (or Reference Objects in their place). */
        LINKS,
        /**
         * A Link Object: keywords, but its {@code parameters} and {@code requestBody}
         * are the values the link supplies - constants or runtime expressions - not
         * OpenAPI structure. A Link Reference Object sits here too: its {@code $ref} is
         * followed, and the Link Object it names is read in this context.
         */
        LINK,
        /**
         * A Discriminator Object: its {@code mapping} maps payload labels to schema
         * names, so a label may be {@code "$ref"} without being a reference.
         */
        DISCRIMINATOR
    }

    static boolean isLiteralField(String name, JsonNode value, Context context) {
        return switch (context) {
            // A key of a pure name map is a name - a schema may be called "x-tenant" - and
            // its value is checked like any other object.
            case NAMES, CALLBACKS, LINKS -> false;
            // A link's constant request body or parameter value may well be an object
            // with a "$ref" field: it is data the link sends, never fetched.
            case LINK -> name.startsWith("x-") || "parameters".equals(name) || "requestBody".equals(name);
            case DISCRIMINATOR -> name.startsWith("x-");
            // The Paths, Responses and Callback Objects allow extensions beside their
            // names.
            case NAMES_WITH_EXTENSIONS -> name.startsWith("x-");
            case KEYWORDS, COMPONENTS -> name.startsWith("x-") || LITERAL_FIELDS.contains(name)
                    || "examples".equals(name) && value.isArray();
        };
    }

    /**
     * The context of the value of field {@code name} of an object in
     * {@code context}.
     */
    static Context childContext(String name, JsonNode value, Context context) {
        if (!value.isObject()) {
            return Context.KEYWORDS;
        }
        return switch (context) {
            case NAMES, NAMES_WITH_EXTENSIONS -> Context.KEYWORDS;
            // A callbacks map holds Callback Objects (expressions plus extensions) or a
            // Reference Object in their place, whose $ref must be followed.
            case CALLBACKS -> value.has("$ref") ? Context.KEYWORDS : Context.NAMES_WITH_EXTENSIONS;
            // A Link Reference Object's $ref is followed (LINK is a keyword context), and
            // the Link Object it names is read as one; a Link Object's payload is not.
            case LINKS -> Context.LINK;
            // The mapping's keys are labels, its values schema names.
            case DISCRIMINATOR -> "mapping".equals(name) ? Context.NAMES : Context.KEYWORDS;
            case KEYWORDS, COMPONENTS, LINK -> {
                if ("links".equals(name) && context != Context.LINK) {
                    yield Context.LINKS;
                }
                if ("discriminator".equals(name) && context == Context.KEYWORDS) {
                    yield Context.DISCRIMINATOR;
                }
                if ("components".equals(name) && context == Context.KEYWORDS) {
                    yield Context.COMPONENTS;
                }
                if ("paths".equals(name)) {
                    yield Context.NAMES_WITH_EXTENSIONS;
                }
                if ("responses".equals(name)) {
                    // An operation's Responses Object allows extensions; the components map does
                    // not.
                    yield context == Context.COMPONENTS ? Context.NAMES : Context.NAMES_WITH_EXTENSIONS;
                }
                if ("callbacks".equals(name)) {
                    yield Context.CALLBACKS;
                }
                yield NAME_MAPS.contains(name) ? Context.NAMES : Context.KEYWORDS;
            }
        };
    }

    private static boolean isKeywordObject(Context context) {
        return context == Context.KEYWORDS || context == Context.COMPONENTS || context == Context.LINK;
    }

    /**
     * Visits every object of {@code node} that holds OpenAPI keywords — not a name
     * map, not inside literal data — in one pass.
     */
    private static void forEachKeywordObject(JsonNode node, Context context, Consumer<JsonNode> visit) {
        if (node.isObject()) {
            if (isKeywordObject(context)) {
                visit.accept(node);
            }
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                if (!isLiteralField(field.getKey(), field.getValue(), context)) {
                    forEachKeywordObject(field.getValue(), childContext(field.getKey(), field.getValue(), context), visit);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                forEachKeywordObject(element, Context.KEYWORDS, visit);
            }
        }
    }

    /**
     * The last line of defence: the parser must be handed internal references only,
     * or it would fetch the rest itself.
     * <p>
     * swagger-parser 2.1.48 reads a document only through
     * {@code ResolverCache.loadRef} (OpenAPI 3.0) and {@code ReferenceVisitor}
     * (3.1). Every path into them starts at an object's {@code $ref} — schema,
     * parameter, response, request body, header, example, link, callback, security
     * scheme, path item — with one exception:
     * {@code SchemaProcessor.processDiscriminatorSchema} and
     * {@code ExternalRefProcessor.processDiscriminator} turn each discriminator
     * {@code mapping} value into a schema {@code $ref} and resolve it. An example's
     * {@code externalValue}, a link's {@code operationRef}, {@code $anchor},
     * {@code $schema} and {@code $dynamicRef} are never read from anywhere; a
     * schema {@code $id} only re-bases references and is removed by
     * {@link #expand}. So the check covers {@code $ref} and discriminator mapping
     * values; a mapping value that is not internal is refused rather than inlined,
     * since it names a schema and not a node that could take its place.
     */
    private static void requireInternalRefsOnly(JsonNode root) {
        forEachKeywordObject(root, Context.KEYWORDS, node -> {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isValueNode() && !ref.asText().trim().startsWith("#")) {
                throw new IllegalArgumentException("OpenAPI spec still holds an external $ref after inlining; refused");
            }
            JsonNode mapping = node.path("discriminator").path("mapping");
            if (mapping.isObject()) {
                for (JsonNode value : mapping) {
                    if (value.isValueNode() && !isInternalMappingValue(value.asText().trim())) {
                        throw new IllegalArgumentException("OpenAPI spec has a discriminator mapping to '" + value.asText().trim()
                                + "', outside the document: only #/... references and component names are allowed there");
                    }
                }
            }
        });
    }

    /**
     * A mapping value swagger-parser resolves in the document itself: a {@code #}
     * reference, or a bare component name, which {@code Schema.set$ref} turns into
     * {@code #/components/schemas/<name>} when it holds no {@code .} and no
     * {@code /}.
     */
    static boolean isInternalMappingValue(String value) {
        return value.startsWith("#") || value.indexOf('.') < 0 && value.indexOf('/') < 0;
    }

    private JsonNode expand(JsonNode node, Doc doc, Deque<String> chain) {
        return expand(node, doc, chain, Context.KEYWORDS);
    }

    private JsonNode expand(JsonNode node, Doc doc, Deque<String> chain, Context context) {
        if (++expandedNodes > MAX_EXPANDED_NODES) {
            throw new IllegalArgumentException(
                    "OpenAPI spec expands to more than " + MAX_EXPANDED_NODES + " nodes once its $refs are inlined; refused");
        }
        if (node.isObject() && !isKeywordObject(context)) {
            // A map of names: every value is an OpenAPI object of its own, and no key is
            // a keyword ($ref, $id, example, ... are names here) - except an x- extension
            // where the object allows one (Paths, Responses, Callback), which is data.
            ObjectNode out = NODES.objectNode();
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                String name = field.getKey();
                JsonNode value = field.getValue();
                out.set(name, isLiteralField(name, value, context) ? value : expand(value, doc, chain, childContext(name, value, context)));
            }
            return out;
        }
        if (node.isObject()) {
            JsonNode id = node.get("$id");
            boolean entersForeignBase = id != null && id.isTextual() && changesBase(id.asText().trim(), doc);
            if (entersForeignBase) {
                foreignBaseDepth++;
            }
            try {
                JsonNode ref = node.get("$ref");
                if (ref != null && ref.isTextual()) {
                    String refText = ref.asText().trim();
                    if (foreignBaseDepth > 0 && !hasScheme(refText)) {
                        // OpenAPI 3.1: a schema's $id is the base its relative $refs (and its
                        // #-references) resolve against. EDDI does not track that base, and
                        // resolving against the document's own URL would load a different
                        // schema - so the reference is refused, never resolved wrongly.
                        throw new IllegalArgumentException("OpenAPI spec has a relative $ref inside a schema whose $id changes the base "
                                + "URI; such references are not resolved. Write the $ref as an absolute http(s) URL; refused");
                    }
                    JsonNode replaced = resolveRef(refText, node, doc, chain, context);
                    if (replaced != null) {
                        return replaced;
                    }
                }
                ObjectNode out = NODES.objectNode();
                for (Map.Entry<String, JsonNode> field : node.properties()) {
                    String name = field.getKey();
                    JsonNode value = field.getValue();
                    if ("$id".equals(name) && value.isTextual()) {
                        continue;
                    }
                    // Literal data is copied as it is: a $ref in an example is not a reference.
                    out.set(name, isLiteralField(name, value, context) ? value : expand(value, doc, chain, childContext(name, value, context)));
                }
                if (!doc.root()) {
                    relocateDiscriminatorMapping(out, doc, chain);
                }
                return out;
            } finally {
                if (entersForeignBase) {
                    foreignBaseDepth--;
                }
            }
        }
        if (node.isArray()) {
            ArrayNode out = NODES.arrayNode(node.size());
            for (JsonNode element : node) {
                out.add(expand(element, doc, chain, Context.KEYWORDS));
            }
            return out;
        }
        return node;
    }

    /**
     * What replaces the object holding {@code ref}, or {@code null} when it stays
     * as it is (an internal reference of the root document).
     */
    private JsonNode resolveRef(String ref, JsonNode holder, Doc doc, Deque<String> chain, Context context) {
        if (ref.startsWith("#") && doc.root()) {
            return null;
        }
        // What the target is read as: a Link Reference Object names a Link Object,
        // whose constant payload is data wherever the link is defined; anything else
        // names a schema or another OpenAPI object read by its keywords.
        Context targetContext = context == Context.LINK ? Context.LINK : Context.KEYWORDS;
        URI target = absolute(ref, doc);
        String docUrl = withoutFragment(target);
        String fragment = target.getFragment() == null ? "" : target.getFragment();
        if (docUrl.equals(rootUrl)) {
            // Points back into the root document: keep it a reference the parser
            // resolves locally.
            ObjectNode local = copySiblings(holder, NODES.objectNode(), doc, chain, context);
            local.put("$ref", "#" + fragment);
            return local;
        }
        String key = docUrl + "#" + fragment;
        if (chain.contains(key)) {
            LOGGER.debugf("OpenAPI $ref %s is recursive; replaced by an empty schema", sanitize(OpenApiSpecFetcher.forMessage(target)));
            return NODES.objectNode();
        }
        if (chain.size() >= MAX_REF_DEPTH) {
            throw new IllegalArgumentException("OpenAPI spec $ref chain is deeper than " + MAX_REF_DEPTH + " levels at "
                    + OpenApiSpecFetcher.forMessage(target) + "; refused");
        }
        Doc referenced = load(docUrl, target, doc);
        JsonNode node = pointAt(referenced.tree(), fragment, target);
        if (checkedTargets.add(key + " " + targetContext)) {
            // The downloaded-document checks, over the part that is inlined and in the
            // context it is read in: from the document's root they read a standalone
            // Link Object's constant payload - or a bare map of them - as structure.
            rejectUnsafeStructuralRefs(node, targetContext);
        }
        chain.push(key);
        // The referenced document is its own base scope: an $id around the reference
        // does not reach into it. An $id ABOVE the fragment in that document does: it
        // is the base the fragment's relative references resolve against, so the
        // fragment starts inside a foreign base when any ancestor sets one.
        int outerForeignBaseDepth = foreignBaseDepth;
        foreignBaseDepth = ancestorChangesBase(referenced, fragment) ? 1 : 0;
        JsonNode expanded;
        try {
            expanded = expand(node, referenced, chain, targetContext);
        } finally {
            foreignBaseDepth = outerForeignBaseDepth;
            chain.pop();
        }
        if (expanded.isBoolean() && expanded.asBoolean() && holder.size() > 1) {
            // A target of true is {}: the siblings still apply. Returned as it is, true
            // would admit every value the siblings restrict. (false admits nothing, and
            // stays false whatever the siblings say.)
            expanded = NODES.objectNode();
        }
        if (expanded.isObject() && holder.size() > 1) {
            // OpenAPI 3.1 lets a reference carry a summary or description beside it.
            expanded = copySiblings(holder, (ObjectNode) expanded, doc, chain, context);
        }
        return expanded;
    }

    /** Bounds where the smaller value is the stricter one. */
    private static final Set<String> UPPER_BOUNDS = Set.of("maxLength", "maxItems", "maxProperties", "maximum", "exclusiveMaximum",
            "maxContains");

    /** Bounds where the larger value is the stricter one. */
    private static final Set<String> LOWER_BOUNDS = Set.of("minLength", "minItems", "minProperties", "minimum", "exclusiveMinimum",
            "minContains");

    /**
     * {@code holder}'s fields other than {@code $ref}, merged into {@code into}.
     * Under OpenAPI 3.1 both the reference's target and its siblings apply, and
     * {@code OpenApiArgumentSchemas} turns an {@code allOf} of non-object parts
     * into an untyped schema, so the two are merged into one schema here instead: a
     * field only one side has is kept; a numeric bound both have keeps the stricter
     * value (the smaller maximum, the larger minimum); {@code required} keeps the
     * union; {@code properties} keeps the union, merging a property both define the
     * same way; {@code enum} keeps the values both allow; any other field both have
     * takes the holder's value (the author's local refinement — a description, a
     * pattern).
     */
    private ObjectNode copySiblings(JsonNode holder, ObjectNode into, Doc doc, Deque<String> chain, Context context) {
        ObjectNode siblings = NODES.objectNode();
        for (Map.Entry<String, JsonNode> field : holder.properties()) {
            String name = field.getKey();
            if ("$ref".equals(name) || "$id".equals(name) && field.getValue().isTextual()) {
                continue;
            }
            siblings.set(name, isLiteralField(name, field.getValue(), context)
                    ? field.getValue()
                    : expand(field.getValue(), doc, chain, childContext(name, field.getValue(), context)));
        }
        return mergeSchemas(into, siblings);
    }

    /**
     * Whether an object on the JSON-pointer path from {@code doc}'s root to
     * {@code fragment} — the root included, the fragment's own node excluded (its
     * {@code $id} is seen when it is expanded) — carries an {@code $id} that
     * changes the base URI.
     */
    private static boolean ancestorChangesBase(Doc doc, String fragment) {
        if (fragment.isEmpty()) {
            return false;
        }
        JsonPointer pointer;
        try {
            pointer = JsonPointer.compile(fragment);
        } catch (IllegalArgumentException e) {
            return false;
        }
        JsonNode current = doc.tree();
        while (current != null && !pointer.matches()) {
            JsonNode id = current.isObject() ? current.get("$id") : null;
            if (id != null && id.isTextual() && changesBase(id.asText().trim(), doc)) {
                return true;
            }
            current = current.isArray() ? current.get(pointer.getMatchingIndex()) : current.get(pointer.getMatchingProperty());
            pointer = pointer.tail();
        }
        return false;
    }

    /**
     * {@code holder}'s fields merged into a copy of {@code target}, field by field,
     * with {@link #stricter} for a field both have.
     */
    private static ObjectNode mergeSchemas(ObjectNode target, JsonNode holder) {
        // A new container sharing the unchanged children: a deep copy duplicated every
        // subtree - a large literal example included - once per reference, on the heap
        // before the node budget or the output cap saw any of it. Nothing mutates a
        // shared child afterwards: every in-place write goes to a container expand()
        // has just created, and the bundled tree is only serialized.
        ObjectNode merged = NODES.objectNode();
        merged.setAll(target);
        for (Map.Entry<String, JsonNode> field : holder.properties()) {
            JsonNode existing = merged.get(field.getKey());
            merged.set(field.getKey(), existing == null ? field.getValue() : stricter(field.getKey(), existing, field.getValue()));
        }
        mergeBoundWithFlag(merged, target, holder, "maximum", "exclusiveMaximum", true);
        mergeBoundWithFlag(merged, target, holder, "minimum", "exclusiveMinimum", false);
        if (holder.isObject()) {
            constrainUndeclared(merged, target, holder);
            constrainUndeclared(merged, holder, target);
        }
        return merged;
    }

    /**
     * Both schemas apply (allOf): a property that only {@code other} declares is,
     * on {@code side}, an additional property, governed by {@code side}'s
     * {@code additionalProperties}. {@code false} forbids it - it is dropped from
     * the merged properties, and the spec is refused when the merged schema also
     * requires it, since no value could ever validate. A schema there is merged
     * into the property's schema. {@code true} or none leaves it as it is.
     * <p>
     * A side with {@code patternProperties} is treated as if those patterns matched
     * nothing. They are ECMA regular expressions from an untrusted spec: evaluating
     * them invites catastrophic backtracking and dialect mismatches, so they are
     * not evaluated. That errs toward the stricter contract - a property that
     * happens to match a pattern is dropped, which only means the tool sends less -
     * and a required one is refused, with a message that says patterns are not
     * evaluated.
     */
    private static void constrainUndeclared(ObjectNode merged, JsonNode side, JsonNode other) {
        JsonNode additional = side.get("additionalProperties");
        JsonNode otherProperties = other.get("properties");
        if (additional == null || otherProperties == null || !otherProperties.isObject()
                || !(merged.get("properties") instanceof ObjectNode shared)) {
            return;
        }
        // A container of its own before it is changed: the merged properties may still
        // be one side's own map.
        ObjectNode mergedProperties = NODES.objectNode();
        mergedProperties.setAll(shared);
        merged.set("properties", mergedProperties);
        JsonNode sideProperties = side.path("properties");
        // Read once per pass: scanning "required" again for every forbidden property
        // was
        // quadratic in two lists the spec author controls.
        Set<String> required = requiredNames(merged);
        for (Map.Entry<String, JsonNode> property : otherProperties.properties()) {
            String key = property.getKey();
            if (sideProperties.has(key)) {
                continue;
            }
            JsonNode propertySchema = mergedProperties.get(key);
            if (additional.isBoolean() && !additional.asBoolean()) {
                if (required.contains(key)) {
                    throw new IllegalArgumentException("OpenAPI spec merges a $ref with a sibling that requires property '" + key
                            + "', which the referenced schema forbids (additionalProperties: false): no value can satisfy both; refused"
                            + (side.has("patternProperties") ? " (patternProperties are not evaluated, so they are taken to match nothing)" : ""));
                }
                mergedProperties.remove(key);
            } else if (additional.isObject() && propertySchema instanceof ObjectNode objectSchema) {
                mergedProperties.set(key, mergeSchemas(objectSchema, additional));
            } else if (additional.isObject() && propertySchema != null && propertySchema.isBoolean()) {
                // An OpenAPI 3.1 boolean schema: true is {} - intersected with the other
                // side's schema, it is that schema. false admits nothing and is KEPT: dropped,
                // the property would fall under the additionalProperties schema and
                // {"c": "ok"} would pass. A required one makes the spec unsatisfiable.
                if (propertySchema.asBoolean()) {
                    mergedProperties.set(key, additional);
                } else if (required.contains(key)) {
                    throw new IllegalArgumentException("OpenAPI spec requires property '" + key + "', whose schema is false: no value can "
                            + "satisfy it; refused");
                }
            }
        }
    }

    /**
     * An OpenAPI 3.0 bound and its boolean exclusivity flag, decided as one pair.
     * {@link #stricter} sees one field at a time: it kept the target's
     * {@code maximum: 10} and took the holder's {@code exclusiveMaximum: false}, so
     * an exclusive 10 became an inclusive one. The stricter number brings its own
     * flag; on equal numbers the bound is exclusive when either side's is; a flag
     * without a number on its side bounds nothing and does not travel. A 3.1
     * numeric {@code exclusiveMaximum} is a bound of its own, left to
     * {@link #stricter}.
     */
    private static void mergeBoundWithFlag(ObjectNode merged, JsonNode target, JsonNode holder, String bound, String flag,
                                           boolean upper) {
        JsonNode targetFlag = target.get(flag);
        JsonNode holderFlag = holder.get(flag);
        if (!(targetFlag != null && targetFlag.isBoolean() || holderFlag != null && holderFlag.isBoolean())) {
            return;
        }
        JsonNode targetBound = target.get(bound);
        JsonNode holderBound = holder.get(bound);
        boolean targetHas = targetBound != null && targetBound.isNumber();
        boolean holderHas = holderBound != null && holderBound.isNumber();
        boolean targetExclusive = targetHas && targetFlag != null && targetFlag.asBoolean(false);
        boolean holderExclusive = holderHas && holderFlag != null && holderFlag.asBoolean(false);
        JsonNode value;
        boolean exclusive;
        if (targetHas && holderHas) {
            int order = new BigDecimal(targetBound.asText()).compareTo(new BigDecimal(holderBound.asText()));
            if (order == 0) {
                value = targetBound;
                exclusive = targetExclusive || holderExclusive;
            } else if (upper == order < 0) {
                value = targetBound;
                exclusive = targetExclusive;
            } else {
                value = holderBound;
                exclusive = holderExclusive;
            }
        } else if (targetHas) {
            value = targetBound;
            exclusive = targetExclusive;
        } else if (holderHas) {
            value = holderBound;
            exclusive = holderExclusive;
        } else {
            // Flags without a number on either side bound nothing.
            return;
        }
        merged.set(bound, value);
        if (exclusive) {
            merged.put(flag, true);
        } else if (merged.get(flag) != null && merged.get(flag).isBoolean()) {
            merged.remove(flag);
        }
    }

    private static Set<String> requiredNames(JsonNode schema) {
        Set<String> names = new HashSet<>();
        JsonNode required = schema.get("required");
        if (required != null && required.isArray()) {
            required.forEach(name -> names.add(name.asText()));
        }
        return names;
    }

    private static JsonNode stricter(String name, JsonNode target, JsonNode holder) {
        if ("properties".equals(name) && target.isObject() && holder.isObject()) {
            // Both sides' properties apply: union them, merging a property both define
            // the same way. Taking the holder's map dropped the target's properties, and
            // the argument converter then dropped them from "required" too.
            ObjectNode properties = NODES.objectNode();
            properties.setAll((ObjectNode) target);
            for (Map.Entry<String, JsonNode> property : holder.properties()) {
                JsonNode existing = properties.get(property.getKey());
                properties.set(property.getKey(), intersectSchemas(existing, property.getValue()));
            }
            return properties;
        }
        if ("additionalProperties".equals(name)) {
            // A constraint, not a description: the holder's "true" must not lift the
            // target's "false". false on either side wins; a schema beats true; two
            // schemas are merged the same way.
            if (target.isBoolean() && !target.asBoolean() || holder.isBoolean() && !holder.asBoolean()) {
                return NODES.booleanNode(false);
            }
            if (target.isObject() && holder.isObject()) {
                return mergeSchemas((ObjectNode) target, holder);
            }
            return target.isObject() ? target : holder;
        }
        if (target.isNumber() && holder.isNumber()) {
            int order = new BigDecimal(target.asText()).compareTo(new BigDecimal(holder.asText()));
            if (UPPER_BOUNDS.contains(name)) {
                return order <= 0 ? target : holder;
            }
            if (LOWER_BOUNDS.contains(name)) {
                return order >= 0 ? target : holder;
            }
        }
        if ("required".equals(name) && target.isArray() && holder.isArray()) {
            Set<String> union = new LinkedHashSet<>();
            target.forEach(value -> union.add(value.asText()));
            holder.forEach(value -> union.add(value.asText()));
            ArrayNode merged = NODES.arrayNode();
            union.forEach(merged::add);
            return merged;
        }
        if ("enum".equals(name) && target.isArray() && holder.isArray()) {
            // Indexed, so two large disjoint enums cost n + m, not n x m comparisons;
            // the holder's order is kept. Membership is JSON Schema equality, not
            // Jackson's: 1 and 1.0 are the same value (Jackson tells an IntNode from a
            // DoubleNode), at any depth of an array or object value.
            Set<String> allowed = new HashSet<>();
            target.forEach(value -> allowed.add(instanceKey(value)));
            ArrayNode both = NODES.arrayNode();
            for (JsonNode value : holder) {
                if (allowed.contains(instanceKey(value))) {
                    both.add(value);
                }
            }
            if (both.isEmpty()) {
                // No value is in both: the merged schema admits nothing. An empty enum
                // does not survive conversion (the argument schema would have no enum at
                // all, so any value), so the spec is refused instead.
                throw new IllegalArgumentException("OpenAPI spec merges a $ref with a sibling whose enum values are disjoint: no "
                        + "value can satisfy both; refused");
            }
            return both;
        }
        return holder;
    }

    /**
     * A key two JSON values share exactly when JSON Schema calls them equal: a
     * number by its mathematical value ({@code 1}, {@code 1.0} and {@code 1e0} are
     * one key), an object regardless of the order of its members, and each kind
     * tagged so that no string, number or literal collides with another.
     */
    static String instanceKey(JsonNode value) {
        StringBuilder key = new StringBuilder();
        appendInstanceKey(value, key);
        return key.toString();
    }

    private static void appendInstanceKey(JsonNode value, StringBuilder key) {
        if (value.isNumber()) {
            // stripTrailingZeros gives each value one unscaled/scale pair, and toString
            // stays in scientific notation, so a huge exponent stays a short key.
            // The number is built before anything is appended, so a failure leaves no
            // stray tag in the key.
            BigDecimal canonical;
            try {
                canonical = new BigDecimal(value.asText()).stripTrailingZeros();
            } catch (NumberFormatException | ArithmeticException unrepresentable) {
                // NaN or an infinity (no JSON text produces one), or a scale that
                // stripTrailingZeros cannot represent: the literal text is its key.
                canonical = null;
            }
            if (canonical != null) {
                key.append('n').append(canonical);
            } else {
                key.append('x').append(value.asText());
            }
        } else if (value.isTextual()) {
            key.append('s').append(NODES.textNode(value.asText()));
        } else if (value.isArray()) {
            key.append('[');
            for (JsonNode element : value) {
                appendInstanceKey(element, key);
                key.append(',');
            }
            key.append(']');
        } else if (value.isObject()) {
            Set<String> names = new TreeSet<>();
            value.fieldNames().forEachRemaining(names::add);
            key.append('{');
            for (String name : names) {
                key.append(NODES.textNode(name)).append(':');
                appendInstanceKey(value.get(name), key);
                key.append(',');
            }
            key.append('}');
        } else {
            // true, false, null
            key.append(value);
        }
    }

    /**
     * Both schemas of a property apply. Two objects are merged; a boolean schema
     * intersects: {@code true} leaves the other schema, {@code false} admits
     * nothing whatever the other says.
     */
    private static JsonNode intersectSchemas(JsonNode existing, JsonNode added) {
        if (existing == null) {
            return added;
        }
        if (existing.isBoolean() || added.isBoolean()) {
            if (existing.isBoolean() && !existing.asBoolean() || added.isBoolean() && !added.asBoolean()) {
                return NODES.booleanNode(false);
            }
            return existing.isBoolean() ? added : existing;
        }
        if (existing instanceof ObjectNode existingSchema && added.isObject()) {
            return mergeSchemas(existingSchema, added);
        }
        return added;
    }

    /**
     * Rewrites the discriminator mapping of an object copied in from a referenced
     * document. Its values name schemas of THAT document ({@code #/components/...}
     * there, or a bare component name), which the root does not have: each mapped
     * schema is moved into the root's {@code components.schemas} under a name of
     * its own, and the value is rewritten to point at it.
     */
    private void relocateDiscriminatorMapping(ObjectNode out, Doc doc, Deque<String> chain) {
        JsonNode discriminator = out.get("discriminator");
        JsonNode mapping = discriminator == null ? null : discriminator.get("mapping");
        if (!(discriminator instanceof ObjectNode discriminatorNode) || mapping == null || !mapping.isObject()) {
            return;
        }
        ObjectNode rewritten = NODES.objectNode();
        for (Map.Entry<String, JsonNode> entry : mapping.properties()) {
            if (!entry.getValue().isTextual()) {
                rewritten.set(entry.getKey(), entry.getValue());
                continue;
            }
            String value = entry.getValue().asText().trim();
            boolean bareName = !value.startsWith("#") && value.indexOf('.') < 0 && value.indexOf('/') < 0;
            rewritten.put(entry.getKey(), relocate(bareName ? "#/components/schemas/" + value : value, doc, chain));
        }
        discriminatorNode.set("mapping", rewritten);
    }

    /**
     * The root reference a mapped schema of {@code doc} is reached by once moved.
     */
    private String relocate(String ref, Doc doc, Deque<String> chain) {
        URI target = absolute(ref, doc);
        String docUrl = withoutFragment(target);
        String fragment = target.getFragment() == null ? "" : target.getFragment();
        if (docUrl.equals(rootUrl)) {
            return "#" + fragment;
        }
        String key = docUrl + "#" + fragment;
        String existing = relocatedNames.get(key);
        if (existing != null) {
            return "#/components/schemas/" + existing;
        }
        String name = relocatedName(fragment);
        // Recorded before expanding, so a mapped schema whose own mapping names this
        // one again reuses the name instead of recursing.
        relocatedNames.put(key, name);
        relocated.set(name, NODES.objectNode());
        ObjectNode holder = NODES.objectNode();
        holder.put("$ref", ref);
        JsonNode schema = resolveRef(ref, holder, doc, chain, Context.KEYWORDS);
        relocated.set(name, schema == null ? NODES.objectNode() : schema);
        return "#/components/schemas/" + name;
    }

    /** A component name from the fragment's last segment, unique in the root. */
    private String relocatedName(String fragment) {
        String last = fragment.substring(fragment.lastIndexOf('/') + 1).replace("~1", "/").replace("~0", "~");
        StringBuilder base = new StringBuilder(last.length());
        for (int i = 0; i < last.length(); i++) {
            char c = last.charAt(i);
            base.append(Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' ? c : '_');
        }
        String stem = base.isEmpty() ? "Schema" : base.toString();
        // A counter per stem: many targets sharing one stem would otherwise rescan
        // every
        // suffix already taken, quadratic in the number of mappings.
        int n = nextSuffix.getOrDefault(stem, 1);
        String name = n == 1 ? stem : stem + "_" + n;
        while (rootSchemaNames.contains(name) || relocated.has(name)) {
            n++;
            name = stem + "_" + n;
        }
        nextSuffix.put(stem, n + 1);
        return name;
    }

    /**
     * Adds the relocated schemas to the bundled root's {@code components.schemas}.
     */
    private void attachRelocated(JsonNode bundled) {
        if (relocated.isEmpty() || !(bundled instanceof ObjectNode root)) {
            return;
        }
        JsonNode components = root.get("components");
        ObjectNode componentsNode = components instanceof ObjectNode object ? object : root.putObject("components");
        JsonNode schemas = componentsNode.get("schemas");
        ObjectNode schemasNode = schemas instanceof ObjectNode object ? object : componentsNode.putObject("schemas");
        relocated.properties().forEach(entry -> schemasNode.set(entry.getKey(), entry.getValue()));
    }

    /**
     * Whether an {@code $id} sets a base other than the document's own: anything
     * but a fragment ({@code #anchor}) or the document's URL itself.
     */
    private static boolean changesBase(String id, Doc doc) {
        if (id.isEmpty() || id.startsWith("#")) {
            return false;
        }
        if (doc.url() == null) {
            return true;
        }
        try {
            return !withoutFragment(new URI(doc.url()).resolve(new URI(id))).equals(doc.url());
        } catch (URISyntaxException | IllegalArgumentException e) {
            return true;
        }
    }

    private static boolean hasScheme(String ref) {
        try {
            return new URI(ref).getScheme() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static URI absolute(String ref, Doc doc) {
        URI target;
        try {
            URI parsed = new URI(ref);
            if (doc.url() == null) {
                target = parsed;
            } else if (parsed.getScheme() == null && parsed.getRawAuthority() == null && parsed.getRawPath().isEmpty()
                    && parsed.getRawQuery() == null) {
                // "" or "#/Pet" is the current document itself (RFC 3986 5.2.2). URI.resolve
                // turned "" into the containing directory: /v1/openapi.json became /v1/.
                target = new URI(doc.url() + (parsed.getRawFragment() == null ? "" : "#" + parsed.getRawFragment()));
            } else if (parsed.getScheme() == null && parsed.getRawAuthority() == null && parsed.getRawPath().isEmpty()
                    && parsed.getRawQuery() != null) {
                // "?part=pet#/Pet" is the same path with another query (RFC 3986 5.2.2).
                // URI.resolve follows RFC 2396 here and drops the last path segment:
                // /v1/openapi.json became /v1/?part=pet, a different resource.
                String base = doc.url();
                int query = base.indexOf('?');
                target = new URI((query < 0 ? base : base.substring(0, query)) + "?" + parsed.getRawQuery()
                        + (parsed.getRawFragment() == null ? "" : "#" + parsed.getRawFragment()));
            } else {
                target = new URI(doc.url()).resolve(parsed);
            }
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IllegalArgumentException("OpenAPI spec contains a $ref that is not a valid URI reference; refused", e);
        }
        String scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
        if (!target.isAbsolute() || !("http".equals(scheme) || "https".equals(scheme)) || target.getHost() == null) {
            throw new IllegalArgumentException("OpenAPI spec contains an external $ref that does not resolve to an http(s) URL; refused");
        }
        return target;
    }

    private Doc load(String docUrl, URI target, Doc referrer) {
        Doc cached = documents.get(docUrl);
        if (cached != null) {
            return cached;
        }
        if (fetchedDocuments >= MAX_REMOTE_DOCUMENTS) {
            throw new IllegalArgumentException(
                    "OpenAPI spec references more than " + MAX_REMOTE_DOCUMENTS + " remote documents through its $refs; refused");
        }
        OpenApiSpecFetcher.FetchedSpec fetched;
        try {
            // A document's publisher names its $ref hosts, not the editor: a target on
            // another origin must be public (or allow-listed) whatever the SSRF switch.
            String referrerUrl = referrer == null ? null : referrer.url();
            boolean referrerInternal = referrer != null && referrer.internal();
            fetcher.requireReferenceAllowed(docUrl, referrerUrl, referrerInternal);
            // Every redirect hop is held to the same rule before it is requested: the
            // deployment gate alone lets a hop to a private address through when SSRF
            // protection is off, and the check on the final location comes too late.
            fetched = fetcher.fetchSpec(docUrl, hop -> fetcher.requireReferenceAllowed(hop, referrerUrl, referrerInternal));
            // And again, after the fetch, for where it was finally read from: a public
            // reference that redirects to a loopback or private address would otherwise
            // have its content inlined all the same. Unconditional, unredirected reads
            // included: a host name judged public before the fetch can resolve to a
            // private address by the time it is read.
            fetcher.requireReferenceAllowed(fetched.location(), referrerUrl, referrerInternal);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "OpenAPI spec $ref " + OpenApiSpecFetcher.forMessage(target) + " refused: " + e.getMessage(), e);
        }
        fetchedDocuments++;
        // Bytes as downloaded: content().length() counts UTF-16 units, and two UTF-8
        // documents each under the cap could pass together.
        fetchedBytes += fetched.bytes();
        if (fetchedBytes > OpenApiSpecFetcher.MAX_SPEC_BYTES) {
            throw new IllegalArgumentException("The documents an OpenAPI spec references through its $refs are larger than "
                    + OpenApiSpecFetcher.MAX_SPEC_BYTES + " bytes together; refused");
        }
        // A referenced document is the publisher's: the same scheme rules as a
        // downloaded spec (no file:, classpath:, UNC or local $id base).
        JsonNode tree = McpApiToolBuilder.deserializeLikeParser(fetched.content());
        if (tree == null) {
            throw new IllegalArgumentException("OpenAPI spec $ref " + OpenApiSpecFetcher.forMessage(target) + " points at an empty document");
        }
        // Its structure is checked where it is inlined (resolveRef), in the context the
        // referencing object gives it: a "$ref" inside an example payload or a link's
        // constant request body is data, and must not refuse the import. A part no
        // reference reaches is never handed to the parser.
        // Relative references in it resolve beside the URL it was finally read from.
        Doc doc = new Doc(withoutFragment(URI.create(fetched.location())), tree, false, fetched.internal());
        documents.put(docUrl, doc);
        documents.putIfAbsent(doc.url(), doc);
        return doc;
    }

    /**
     * The checks a downloaded document gets - no {@code file:}, {@code classpath:},
     * UNC or drive-letter {@code $ref}, no local {@code $id} base - over its
     * structure only: the downloaded root, and every node a {@code $ref} inlines
     * from another document, in the context it is read in. A {@code $ref} inside
     * literal data is a value, not a reference.
     */
    static void rejectUnsafeStructuralRefs(JsonNode tree) {
        rejectUnsafeStructuralRefs(tree, Context.KEYWORDS);
    }

    /**
     * {@link #rejectUnsafeStructuralRefs(JsonNode)} for a node read in
     * {@code context}.
     */
    static void rejectUnsafeStructuralRefs(JsonNode tree, Context context) {
        if (tree != null) {
            forEachKeywordObject(tree, context, node -> McpApiToolBuilder.rejectUnsafeRefAt(node, true));
        }
    }

    private static JsonNode pointAt(JsonNode tree, String fragment, URI target) {
        if (fragment.isEmpty()) {
            return tree;
        }
        JsonNode node;
        try {
            node = tree.at(JsonPointer.compile(fragment));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("OpenAPI spec $ref " + OpenApiSpecFetcher.forMessage(target)
                    + " has a fragment that is not a JSON pointer; refused", e);
        }
        if (node == null || node.isMissingNode()) {
            throw new IllegalArgumentException("OpenAPI spec $ref " + OpenApiSpecFetcher.forMessage(target) + "#" + fragment
                    + " points at nothing in the referenced document");
        }
        return node;
    }

    private static String withoutFragment(URI uri) {
        String text = uri.toString();
        int hash = text.indexOf('#');
        return hash < 0 ? text : text.substring(0, hash);
    }
}
