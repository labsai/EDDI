/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.secrets.sanitize.ConfiguredBodyMask;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.io.CharacterEscapes;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a model-supplied tool argument from changing the structure of a JSON
 * request body.
 * <p>
 * A request body is a Qute template and the values it substitutes are written
 * as they are. On the tool path the values are chosen by a model (and so, by
 * whoever can talk to it): the argument {@code x","role":"admin} turned
 * {@code {"name":"{name}"}} into a body with a second field, sent with the
 * agent's credentials. This class closes that for <em>tool arguments</em> —
 * author-controlled data ({@code {properties.x}}, {@code {context.y}}, API
 * responses) is not touched.
 *
 * <h2>The guarantee, and how it is reached</h2> While the body of a tool call
 * is rendered with escaping on, two mechanisms work together:
 * <ol>
 * <li><b>The data is escaped, not the references.</b> The body is rendered
 * against a copy of the template data in which every model argument holds an
 * escaped twin of itself: every string, every map key and the text of every map
 * or list is JSON-string-escaped. So whichever way the template reads the value
 * — {@code {name}}, {@code {data:name}}, {@code {#let v=name}}, {@code {#each
 * tags}{it}}, {@code {#for t in tags}}, {@code {#with meta}}, a nested
 * property, a {@code forEach} item, the {@code toString()} of a map — inside a
 * JSON string literal it can only be the content of that literal. Its opening
 * braces are written as JSON escapes too, so no {@code ${ns:…}} reference
 * resolved after rendering can start in an argument.</li>
 * <li><b>A bare position receives only what this class serialised.</b> A plain
 * {@code {arg}} outside a string is rewritten to the argument's canonical JSON
 * (its validated JSON value on a typed call). Anything else outside a string
 * that can be derived from an argument — {@code {id ?: 0}}, an alias, a section
 * — is not trusted: the body is rendered a second time against <em>inert</em>
 * stand-ins (same shapes, same lengths, every string that could form JSON
 * structure replaced by characters that cannot) and the two results must parse
 * as JSON of the same structure: same node kinds, same keys, same array
 * lengths, the same author-written leaves; only argument-derived leaves may
 * differ. That is the backstop. It refuses, with a value-free message, any body
 * in which an argument escaped its slot, however the template got it
 * there.</li>
 * </ol>
 * Two kinds of tag print text that is not the same in two renders although no
 * argument left its place: a lone {@code {json:serialize(...)}} outside a
 * string (its operand may be an argument run through {@code encoder:base64Url},
 * whose inert stand-in encodes to other text) and a helper call inside a string
 * ({@code {uuidUtils:generateUUID()}}). The inert render marks both, and the
 * check asks of them what it can still decide: one JSON value at the slot, one
 * string leaf around the helper's text (see {@code SLOT_OPEN}).
 * <p>
 * The cost per guarded body render is one extra render of the body and two JSON
 * parses plus a tree walk — paid again by every render (each {@code forEach}
 * item, each retry), and only when the body is JSON, escaping is on and the
 * template mentions an argument (or {@code this} or {@code data:}, which reach
 * the data map itself) at all. A guarded body that mentions none is rendered
 * once against the escaped twins, so the raw argument is never reachable from
 * it; it reads no argument, so its output is the same. Every other render (the
 * rule path, a non-JSON body, an opted-out call) is the configured template
 * rendered against the raw data, byte for byte as before.
 * <p>
 * {@code {json:...}} expressions read the raw argument (they are the author's
 * own escaping), and an argument they read that could form a reference there is
 * refused; one that reads an argument through a section variable (an alias, a
 * loop item, a {@code {#with}} scope, {@code this}) would serialise the escaped
 * twin, so the receiver would decode extra backslashes — refused for every call
 * of that template. A whole-body {@code {requestBody}} is the model's own
 * document and left to the provider's body guard.
 */
public final class ToolArgumentBodyEscaper {

    /** Prefix of the data entries holding an argument as canonical JSON. */
    static final String VALUE_PREFIX = "eddiJsonVal_";
    /** Prefix of the data entries holding an argument raw, for {@code json:}. */
    static final String RAW_PREFIX = "eddiJsonRaw_";

    /** Counter of tool calls refused because of their arguments. */
    static final String REFUSED_METRIC = "eddi.httpcalls.tool.argument.refused";

    /**
     * Every {@code reason} tag {@link #refused} passes. Kept next to it so the
     * series can be registered before the first refusal; a source-scanning test
     * fails when a reason is used that is not listed.
     */
    static final List<String> REFUSAL_REASONS = List.of("empty", "not_json", "structure", "reference", "header", "bare_value", "raw_alias",
            "path");

    /**
     * Creates the refusal counter once per reason at zero. A series that first
     * appears with its first refusal has one sample and so no {@code rate()}, which
     * would hide the first refusal of each reason from the dashboard panel.
     * Idempotent; called at startup.
     */
    public static void registerRefusalSeries() {
        registerRefusalSeries(Metrics.globalRegistry);
    }

    static void registerRefusalSeries(MeterRegistry registry) {
        for (String reason : REFUSAL_REASONS) {
            registry.counter(REFUSED_METRIC, "reason", reason);
        }
    }

    /**
     * What an inert stand-in string is made of: private-use characters, which are
     * plain content inside a JSON string and invalid JSON anywhere else.
     */
    private static final char INERT = '';
    private static final char INERT_LAST = '';
    /** The inert render's stand-in for a canonical bare slot: any value. */
    private static final String WILDCARD = "";
    private static final String WILDCARD_JSON = "\"" + WILDCARD + "\"";

    /**
     * Marks, in the template of the inert render only, the output of a tag whose
     * text may legitimately differ between the two renders. Private-use characters
     * given as numbers, so no formatter can turn them into invisible literals.
     * <ul>
     * <li>{@link #SLOT_OPEN}…{@link #SLOT_CLOSE}: a lone
     * {@code {json:serialize(...)}} outside a JSON string. Whatever it reads — an
     * argument run through {@code encoder:base64Url}, a random id — it prints
     * exactly one JSON value, so the structural check reads its span as a
     * {@link #WILDCARD}: one value, any value.</li>
     * <li>{@link #TEXT_OPEN}…{@link #TEXT_CLOSE}: a call into a helper namespace
     * ({@link #HELPER_NAMESPACES}) inside a JSON string. Its text is computed, so
     * it is not the same in two renders (a random id, a clock, an encoding of an
     * argument whose inert stand-in is a different text); the structural check
     * reads its span as one inert character, which makes the leaf argument-derived:
     * a string there, any string.</li>
     * </ul>
     * Neither loosens what an argument may do. The sent body must still parse to
     * the tree the inert render has: one node at a slot, one string leaf around a
     * helper's text, everything else as before — so text that leaves its slot or
     * its string changes the tree and is refused, where two renders that both let
     * it out used to compare equal.
     */
    private static final char SLOT_OPEN = (char) 0xF8F0;
    private static final char SLOT_CLOSE = (char) 0xF8F1;
    private static final char TEXT_OPEN = (char) 0xF8F2;
    private static final char TEXT_CLOSE = (char) 0xF8F3;
    /** First and last character of the Unicode private-use area. */
    private static final char PRIVATE_USE_FIRST = (char) 0xE000;
    private static final char PRIVATE_USE_LAST = (char) 0xF8FF;
    /**
     * The namespaces whose calls compute text: EDDI's own helpers and Qute's string
     * and date helpers. {@code json} is judged on its own and {@code data} is a
     * plain read; the reference namespaces print themselves and stay author text.
     */
    private static final Set<String> HELPER_NAMESPACES = Set.of("encoder", "uuidUtils", "str", "time");

    private static final Pattern WHOLE_BODY_TEMPLATE = Pattern.compile("^\\{([A-Za-z_][A-Za-z0-9_]*)}$");
    /** The boundary parameter of a multipart content type, quoted or not. */
    private static final Pattern MULTIPART_BOUNDARY = Pattern.compile("(?i);\\s*+boundary\\s*+=\\s*+(?:\"([^\"]++)\"|([^;\\s\"]++))");
    /**
     * A dotted path as an expression reads data: {@code name}, {@code user.name}.
     */
    private static final String DATA_PATH = "(?:data:)?+[\\p{L}\\p{N}_$-]++(?:\\.[\\p{L}\\p{N}_$-]++|\\[[0-9]++])*+";
    static final Pattern PLAIN_PATH = Pattern.compile(DATA_PATH);
    /**
     * {@code {json:serialize(path)}} of one plain path, as a form or XML has it.
     */
    static final Pattern PLAIN_SERIALIZE = Pattern.compile("\\{\\s*+json:serialize\\(\\s*+(" + DATA_PATH + ")\\s*+\\)\\s*+}");
    /**
     * An expression that prints a path as it is, or a default when it is absent.
     */
    static final Pattern PLAIN_OUTPUT = Pattern
            .compile(DATA_PATH + "(?:\\?\\?)?+(?:\\s*+\\?:\\s*+(?:'[^']*+'|\"[^\"]*+\"|" + DATA_PATH + "))?+");
    /** Longest construct quoted in a deployment warning. */
    private static final int MAX_NAMED_CONSTRUCT = 120;
    /** A JSON number, as text. */
    private static final Pattern JSON_NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final Pattern NAMESPACE = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*):");
    /**
     * A {@code ${ns:...}} reference (vault, vars, caller, connection, context) is
     * resolved after rendering, so at check time it is still literal text; it is
     * replaced by a neutral token in both renders before they are parsed.
     */
    private static final Pattern CONFIG_REFERENCE = Pattern.compile("\\$\\{[A-Za-z][A-Za-z0-9_-]*:[^{}\\s\"\\\\]*}");
    /**
     * The opener of a reference resolved after rendering: dollar, brace, a name and
     * a colon.
     */
    private static final Pattern REFERENCE_OPENER = Pattern.compile("\\$\\{[A-Za-z][A-Za-z0-9_-]*:");
    /**
     * The part of a reference that text {@code json:deserialize} prints may not
     * start with: a brace, a name and a colon, which a dollar in front completes.
     */
    private static final Pattern REFERENCE_NAME = Pattern.compile("\\{[A-Za-z][A-Za-z0-9_-]*:");
    /** A map key that, printed after the map's own brace, completes a name part. */
    private static final Pattern REFERENCE_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*:");
    /**
     * Reads text as {@code json:deserialize} does: leniently, trailing text
     * ignored.
     */
    private static final ObjectReader DECODE = new ObjectMapper().readerFor(Object.class);
    /** How many JSON encodings deep a raw-read string is decoded and judged. */
    private static final int MAX_DECODE_DEPTH = 4;
    /**
     * How an opening brace of an argument is written inside a JSON string: the same
     * character for the receiver, but no {@code ${…}} resolver run after rendering
     * sees an opener in it.
     */
    private static final String BRACE_ESCAPE = "\\u007b";
    static final Set<String> BLOCK_LABELS = Set.of("else", "is", "case");
    /**
     * What a {@code data:} read can name that is the whole data map, or a view of
     * it, rather than one root entry: it reaches every argument without naming one.
     */
    private static final Set<String> DATA_MAP_VIEWS = Set.of("this", "keys", "keySet", "values", "entrySet", "get", "getOrDefault");

    /** Parses the rendered body for the structural check: strict, lossless. */
    private static final ObjectMapper CHECK_JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    /** Writes canonical JSON: decimals in plain notation, digits unchanged. */
    private static final ObjectMapper PLAIN_JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();

    /**
     * Writes a bare slot's canonical JSON: as {@link #PLAIN_JSON}, with every
     * opening brace inside a string or key written as the JSON escape of a brace.
     */
    private static final ObjectWriter BARE_JSON = PLAIN_JSON.writer().with(new BraceEscapes());

    /**
     * The standard JSON escapes plus the opening brace, which apply in strings
     * only.
     */
    private static final class BraceEscapes extends CharacterEscapes {
        private static final long serialVersionUID = 1L;
        private final int[] ascii;

        BraceEscapes() {
            ascii = CharacterEscapes.standardAsciiEscapesForJSON();
            ascii['{'] = CharacterEscapes.ESCAPE_STANDARD;
        }

        @Override
        public int[] getEscapeCodesForAscii() {
            return ascii;
        }

        @Override
        public SerializableString getEscapeSequence(int ch) {
            return null;
        }
    }

    private ToolArgumentBodyEscaper() {
    }

    /**
     * A model argument cannot be placed in the request; the message is safe to give
     * the model (it names the argument, the header or the expectation, never the
     * value).
     */
    public static final class ArgumentRefusedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** The {@code reason} tag of {@link #REFUSED_METRIC}; null: not counted. */
        private final String reason;
        private final AtomicBoolean counted = new AtomicBoolean();

        public ArgumentRefusedException(String message) {
            this(null, message);
        }

        private ArgumentRefusedException(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    /**
     * Counts {@code refusal} in {@link #REFUSED_METRIC}, once however often it is
     * handed in. Called where a refusal becomes the answer of a tool call (or of
     * one of its retries), not where it is thrown: the same request is also
     * rendered by checks that only look at it — the self-conversation check before
     * an ungated call, the approval gate's pin — and a refusal thrown there is
     * dropped or thrown again when the call executes, so counting at the throw
     * counted one refused call two or three times.
     */
    public static void countRefusal(ArgumentRefusedException refusal) {
        if (refusal.reason != null && refusal.counted.compareAndSet(false, true)) {
            Metrics.globalRegistry.counter(REFUSED_METRIC, "reason", refusal.reason).increment();
        }
    }

    /** Renders a template against data — {@code PrePostUtils#templateValues}. */
    @FunctionalInterface
    public interface Renderer {
        String render(String template, Map<String, Object> data) throws ITemplatingEngine.TemplateEngineException;
    }

    /**
     * Whether a call's content type means the body is a JSON document: the media
     * type alone, parameters stripped, {@code application/json}, {@code text/json}
     * or any {@code +json} suffix.
     */
    public static boolean isJsonContentType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String mediaType = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return mediaType.equals("application/json") || mediaType.equals("text/json") || mediaType.endsWith("+json");
    }

    /**
     * Whether {@code request} sends its body as JSON: by its {@code contentType},
     * or by a {@code Content-Type} among its {@code headers}. The headers are
     * written after the body entity and replace its content type, so a call that
     * leaves {@code contentType} empty and sets the header sends JSON all the same;
     * judged on {@code contentType} alone its body was neither escaped nor checked.
     * A header value that is itself a template is not known here and decides
     * nothing.
     */
    public static boolean sendsJsonBody(Request request) {
        if (request == null) {
            return false;
        }
        if (isJsonContentType(request.getContentType())) {
            return true;
        }
        if (request.getHeaders() != null) {
            for (Map.Entry<String, String> header : request.getHeaders().entrySet()) {
                if (header.getKey() != null && "content-type".equalsIgnoreCase(header.getKey().trim()) && isJsonContentType(header.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * How a body reads the text an argument puts into it, by its content type.
     */
    enum BodyKind {
        /** Rendered twice and compared, see {@link Guard#renderBody}. */
        JSON,
        /** {@code application/x-www-form-urlencoded}: values are percent-encoded. */
        FORM,
        /** XML: values are entity-escaped. */
        XML,
        /** {@code multipart/*}: a value may not hold a part delimiter. */
        MULTIPART,
        /** Anything else: sent as the template renders it. */
        OTHER
    }

    /**
     * The kind of {@code request}'s body. A literal {@code Content-Type} header
     * wins over {@code contentType}, as it does on the wire, except that either one
     * naming JSON makes the body JSON (see {@link #sendsJsonBody}).
     */
    static BodyKind bodyKind(Request request) {
        if (request == null) {
            return BodyKind.OTHER;
        }
        if (sendsJsonBody(request)) {
            return BodyKind.JSON;
        }
        String type = mediaType(effectiveContentType(request));
        if (type.equals("application/x-www-form-urlencoded")) {
            return BodyKind.FORM;
        }
        if (type.equals("application/xml") || type.equals("text/xml") || type.endsWith("+xml")) {
            return BodyKind.XML;
        }
        return type.startsWith("multipart/") ? BodyKind.MULTIPART : BodyKind.OTHER;
    }

    private static String effectiveContentType(Request request) {
        if (request.getHeaders() != null) {
            for (Map.Entry<String, String> header : request.getHeaders().entrySet()) {
                if (header.getKey() != null && header.getValue() != null && "content-type".equalsIgnoreCase(header.getKey().trim())
                        && header.getValue().indexOf('{') < 0) {
                    return header.getValue();
                }
            }
        }
        return request.getContentType();
    }

    private static String mediaType(String contentType) {
        return contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The guard for one tool invocation of {@code call}, or {@code null} when there
     * is nothing to guard: escaping opted out, no request, no model argument, or
     * neither a body of a guarded {@link BodyKind} nor a templated header.
     *
     * @param argumentNames
     *            the template-data keys that came from the model
     * @param typedValues
     *            each typed argument as the schema check validated it (a typed
     *            call), empty for an untyped call — the source of a bare argument's
     *            canonical JSON
     */
    public static Guard guard(ApiCall call, Set<String> argumentNames, Map<String, JsonNode> typedValues) {
        Request request = call.getRequest();
        if (request == null || !call.escapesToolArguments() || argumentNames.isEmpty()) {
            return null;
        }
        String body = request.getBody();
        BodyKind kind = bodyKind(request);
        boolean bodyGuarded = body != null && !body.isEmpty() && kind != BodyKind.OTHER && !isWholeBodyVariable(body);
        boolean headersTemplated = request.getHeaders() != null
                && request.getHeaders().values().stream().anyMatch(value -> value != null && value.indexOf('{') >= 0);
        if (!bodyGuarded && !headersTemplated) {
            return null;
        }
        // The model chooses the keys of an untyped call. One spelled like this
        // class's own bindings is never an argument: see isReservedDataKey.
        Set<String> names = new LinkedHashSet<>(argumentNames);
        names.removeIf(ToolArgumentBodyEscaper::isReservedDataKey);
        if (names.isEmpty()) {
            return null;
        }
        String delimiter = kind == BodyKind.MULTIPART ? partDelimiter(request) : null;
        return new Guard(bodyGuarded ? ConfiguredBodyMask.of(body).template() : null, kind, delimiter, Set.copyOf(names), Map.copyOf(typedValues),
                null);
    }

    /** Whether a body template is one {@code {variable}} and nothing else. */
    static boolean isWholeBodyVariable(String body) {
        return WHOLE_BODY_TEMPLATE.matcher(body.trim()).matches();
    }

    /**
     * What a delimiter line of a multipart body starts with: two dashes and the
     * boundary, or just the dashes when the boundary is not known here because the
     * content type names none or is a template.
     */
    static String partDelimiter(Request request) {
        Matcher parameter = MULTIPART_BOUNDARY.matcher(effectiveContentType(request));
        if (!parameter.find() || request.getHeaders() != null && request.getHeaders().entrySet().stream()
                .anyMatch(header -> header.getKey() != null && header.getValue() != null
                        && "content-type".equalsIgnoreCase(header.getKey().trim()) && header.getValue().indexOf('{') >= 0)) {
            return EncodedBodyTemplate.UNKNOWN_DELIMITER;
        }
        String boundary = parameter.group(1) != null ? parameter.group(1) : parameter.group(2);
        return EncodedBodyTemplate.UNKNOWN_DELIMITER + (boundary.indexOf('{') >= 0 ? "" : boundary);
    }

    /**
     * Whether {@code key} is spelled like one of the entries this class binds for
     * the rewritten body ({@code eddiJsonVal_…}, {@code eddiJsonRaw_…}). Those
     * names belong to the guard: a model argument carrying one is not merged into
     * the template data ({@code HttpCallToolsProvider#safeTemplateMerge}), is never
     * a guarded name, and is taken out of the data of a guarded render, so no
     * argument can stand where a rewritten expression reads.
     */
    public static boolean isReservedDataKey(String key) {
        return key != null && (key.startsWith(VALUE_PREFIX) || key.startsWith(RAW_PREFIX));
    }

    /**
     * What a template substitutes for a typed argument: a string as itself, JSON
     * null as {@code null}, anything else as its canonical JSON. The single
     * definition shared with {@code HttpCallToolsProvider}, so a guard can tell
     * whether the live binding is still the argument it validated.
     */
    public static Object templateValueOf(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isTextual() ? value.asText() : plainJson(value);
    }

    /**
     * The guard of one tool call: renders its body safely and judges its rendered
     * headers. Immutable and shared by the gate-time resolution and the execution
     * of the same call.
     */
    public static final class Guard {
        /** The body template, its configured credentials marked. */
        private final String body;
        private final BodyKind kind;
        /** The {@link #partDelimiter} of a multipart body, else null. */
        private final String delimiter;
        private final Set<String> names;
        private final Map<String, JsonNode> typed;
        /** The {@code forEach} item name: a new value per element, never reused. */
        private final String perItem;
        /** The body's analysis: the body and the names are fixed, so computed once. */
        private volatile Analysis analysis;
        /** The same for a body that is not JSON. */
        private volatile EncodedBodyTemplate template;
        /**
         * The guarded twins of bindings that are the same object for every element of a
         * {@code forEach} (the array itself, the other arguments), by identity: built
         * once per call instead of once per element.
         */
        private final Map<Object, Object[]> twins = Collections.synchronizedMap(new IdentityHashMap<>());
        /** Seeds of argument-derived inert keys, distinct across every render. */
        private final AtomicInteger inertKeys = new AtomicInteger();
        /**
         * The inert stand-in of each argument string, for every render of this call:
         * equal values get equal stand-ins and distinct values distinct ones, also in
         * the twins cached across {@code forEach} elements.
         */
        private final Map<String, String> inertStrings = new ConcurrentHashMap<>();

        private Guard(String body, BodyKind kind, String delimiter, Set<String> names, Map<String, JsonNode> typed, String perItem) {
            this.body = body;
            this.kind = kind;
            this.delimiter = delimiter;
            this.names = names;
            this.typed = typed;
            this.perItem = perItem;
        }

        private Analysis analysis() {
            Analysis computed = analysis;
            if (computed == null) {
                computed = analyse(body, names);
                analysis = computed;
            }
            return computed;
        }

        /**
         * The validated JSON of a typed argument while its live binding still equals
         * the value that was validated; {@code null} once a property instruction, a
         * saved response or a scrub replaced it with a different value — the live value
         * then decides, so a retry sends what it renders and a vaulted plaintext is not
         * put back. Equality, not identity, on purpose: a replacement with the same
         * text renders the same value, and keeps the JSON type the schema declared
         * rather than the untyped heuristic's guess.
         */
        private JsonNode typedFor(String name, Object live) {
            JsonNode node = typed.get(name);
            return node != null && Objects.equals(live, templateValueOf(node)) ? node : null;
        }

        /** The escaped and the inert twin of {@code value}, cached when reusable. */
        private Object[] twinsOf(String name, Object value, Inert stand) {
            if (name.equals(perItem) || value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
                return new Object[]{escapeLeaves(value), stand.of(value, true)};
            }
            return twins.computeIfAbsent(value, v -> new Object[]{escapeLeaves(v), stand.of(v, true)});
        }

        /** The model arguments this guard protects. */
        public Set<String> argumentNames() {
            return names;
        }

        /**
         * Whether the body is rendered through {@link #renderBody}: a JSON, form, XML
         * or multipart body that is not a single whole-body variable. Otherwise only
         * the headers are judged.
         */
        public boolean guardsBody() {
            return body != null;
        }

        /**
         * The guard for one element of a {@code forEach} or batch over
         * {@code pathToTargetArray}: when the path starts at a model argument, the
         * element bound as {@code iterationName} is model text too.
         */
        public Guard forIteration(String pathToTargetArray, String iterationName) {
            if (pathToTargetArray == null || iterationName == null || iterationName.isBlank()) {
                return this;
            }
            if (!names.contains(rootKey(pathToTargetArray))) {
                return this;
            }
            Set<String> withItem = new LinkedHashSet<>(names);
            withItem.add(iterationName.trim());
            // The item differs per element; every other binding is the same object for
            // every element, so its guarded twins are built once (see twins).
            return new Guard(body, kind, delimiter, withItem, typed, iterationName.trim());
        }

        /**
         * Refuses up front what is certain to be refused: a bare {@code {arg}} whose
         * value cannot be written as JSON, and an argument read raw by {@code json:}
         * that holds part of a reference. Run where the template data is prepared, so a
         * refusal reaches the model (and the approval gate) before anything is resolved
         * or mocked.
         */
        public void validate(Map<String, Object> data) {
            if (body == null) {
                return;
            }
            if (kind != BodyKind.JSON) {
                encodedData(data, new HashMap<>());
                return;
            }
            requireNoAliasedRawRead();
            requireNoAmbiguousTypedString(data);
            for (String name : analysis().bare()) {
                Object live = data.get(name);
                bareJson(name, live, typedFor(name, live));
            }
            requireNoRawReference(data);
        }

        /**
         * A {@code json:} expression that reads an argument through a section variable
         * ({@code {#let v=name}}, {@code {#for t in tags}}, {@code {#each}}, a
         * {@code {#with}} scope, {@code this}) serialises the escaped twin that
         * variable holds, not the argument: the receiver would decode a value with
         * extra backslashes, and both renders keep the same structure, so the
         * structural check accepts it. Refused for every call of the template; the
         * argument read by its own name inside {@code json:} is the raw value.
         */
        /**
         * A plain {@code {arg}} whose JSON string state the analysis cannot decide
         * (branches before it leave it inside a string in one path and outside in
         * another) is not rewritten: it renders the escaped text either way. For an
         * argument the schema declared a string that is wrong where it lands outside a
         * string — {@code "2"} would go out as the number {@code 2} — and the two
         * renders agree, so the structural check cannot see it. Refused for a typed
         * string; an untyped value keeps the untyped reading.
         */
        private void requireNoAmbiguousTypedString(Map<String, Object> data) {
            for (String name : analysis().ambiguous()) {
                Object live = data.get(name);
                JsonNode node = typedFor(name, live);
                if (node != null && node.isTextual()) {
                    throw refused("structure", "The request was NOT sent: the tool's body template reads argument '" + name + "', "
                            + "declared a string, where it may be inside or outside a JSON string, so it could be sent as another "
                            + "type. The tool's body template needs fixing: put the quoted and the bare read in separate branches.");
                }
            }
        }

        private void requireNoAliasedRawRead() {
            if (!analysis().aliasedRaw().isEmpty()) {
                throw refused("raw_alias", "The request was NOT sent: the tool's body template serialises a tool argument with json: "
                        + "through a section variable, which would send the value escaped twice. The tool's body template needs "
                        + "fixing: inside json:, read the argument by its own name.");
            }
        }

        /**
         * {@code json:} prints the raw argument, so it is the one route on which an
         * argument can still write the opening brace of a reference (everywhere else
         * that brace goes out as a JSON escape). What could form one is refused
         * outright ({@link #holdsRawReference}): the reference comparison below cannot
         * be relied on for it, because the two renders may take different branches.
         */
        private void requireNoRawReference(Map<String, Object> data) {
            Analysis analysis = analysis();
            for (String name : analysis.raw()) {
                Object value = data.get(name);
                // A read that only serialises never decodes the value, so its decode
                // depth says nothing about what it prints; only a whole opener counts.
                if (analysis.decoded().contains(name) ? holdsRawReference(value) : serializedHoldsReference(value)) {
                    throw refused("reference", "The request was NOT sent: argument '" + name + "' contains a ${...} reference "
                            + "(or its '{name:' part), which is only resolved where the tool's configuration writes it. Send "
                            + "the value without it.");
                }
            }
        }

        /**
         * The data a form, XML or multipart body is rendered against: every argument
         * written the way that format carries text, so the receiver decodes exactly
         * what the model sent and none of it is read as markup or as a delimiter.
         */
        private Map<String, Object> encodedData(Map<String, Object> data, Map<String, String> rawByEncoded) {
            Map<String, Object> encoded = withoutReservedKeys(data);
            for (String name : names) {
                if (data.containsKey(name)) {
                    encoded.put(name, mapLeaves(data.get(name), null, (at, value, text) -> {
                        String result = encodeText(name, text,
                                () -> kind == BodyKind.MULTIPART && template().printedInHeader(name, keysOf(at), value));
                        rawByEncoded.put(result, text);
                        return result;
                    }));
                }
            }
            return encoded;
        }

        private EncodedBodyTemplate template() {
            EncodedBodyTemplate read = template;
            if (read == null) {
                read = new EncodedBodyTemplate(body, names, delimiter);
                template = read;
            }
            return read;
        }

        private String encodeText(String name, String text, BooleanSupplier inPartHeader) {
            return switch (kind) {
                // A dot means something in a path only. A literal "%2E" in the text is
                // "%252E" here, so this never touches it.
                case FORM -> ApiCallExecutor.encodePathSegment(text).replace("%2E", ".");
                case XML -> xmlText(name, text);
                default -> multipartText(name, text, inPartHeader);
            };
        }

        /**
         * A multipart value has no escape form, so it is sent as it is or refused: a
         * value with a part delimiter would end its part, and one with a line break
         * would do so too when the boundary is not known here.
         */
        private String multipartText(String name, String text, BooleanSupplier inPartHeader) {
            boolean endsItsPart = !EncodedBodyTemplate.UNKNOWN_DELIMITER.equals(delimiter)
                    ? text.contains(delimiter) || (text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0) && inPartHeader.getAsBoolean()
                    : text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0;
            if (endsItsPart || EncodedBodyTemplate.holdsMark(text) || text.indexOf('"') >= 0 && inPartHeader.getAsBoolean()) {
                throw refused("structure", "The request was NOT sent: argument '" + name + "' contains a line break, a quote or a part "
                        + "delimiter where the multipart request body cannot carry one. Send the value without it.");
            }
            return text;
        }

        private String renderEncoded(Map<String, Object> data, Renderer renderer) throws ITemplatingEngine.TemplateEngineException {
            Map<String, String> rawByEncoded = new HashMap<>();
            Map<String, Object> encoded = encodedData(data, rawByEncoded);
            EncodedBodyTemplate read = template();
            // {json:serialize(…)}: the JSON of the argument, encoded as a whole. Left to
            // the template it would serialise the encoded values, and a quote in one
            // would reach the receiver unescaped inside that JSON.
            read.serializedArguments().forEach((name, header) -> {
                Object live = data.get(name);
                JsonNode node = typedFor(name, live);
                encoded.put(EncodedBodyTemplate.serializedKey(name), encodeText(name, canonicalText(node != null ? node : live), () -> header));
            });
            String any = String.join("', '", names);
            encoded.put(SerializedValues.KEY, new SerializedValues(rawByEncoded, json -> encodeText(any, json, () -> false)));
            encoded.put(SerializedValues.HEADER_KEY, new SerializedValues(rawByEncoded, json -> encodeText(any, json, () -> true)));
            try {
                String sent = renderer.render(read.template(), encoded);
                String unmarked = read.withoutMarks(sent);
                if (sent != null && unmarked == null) {
                    throw refused("structure", "The request was NOT sent: a value of the arguments '" + any + "' forms a part delimiter of the "
                            + "multipart request body together with the text beside it. Send it without dashes at its start or end.");
                }
                return unmarked;
            } catch (ITemplatingEngine.TemplateEngineException | RuntimeException e) {
                // A value judged while the template prints it: the refusal, not a template
                // error.
                Throwable cause = e;
                for (int depth = 0; cause != null && depth < 20; cause = cause.getCause(), depth++) {
                    if (cause instanceof ArgumentRefusedException refusal) {
                        throw refusal;
                    }
                }
                throw e;
            }
        }

        /**
         * The rendered body, its configured credentials marked
         * ({@link ConfiguredBodyMask}): the caller takes what is sent and what is shown
         * from it. The marks are content of author-written strings and numbers, equal
         * in both renders, so they change nothing the structural check compares.
         *
         * @throws ArgumentRefusedException
         *             a bare argument that is not valid JSON, or a body whose structure
         *             an argument changed (or that is not JSON once the arguments are
         *             in)
         */
        public String renderBody(Map<String, Object> data, Renderer renderer) throws ITemplatingEngine.TemplateEngineException {
            if (body == null) {
                return null;
            }
            if (kind != BodyKind.JSON) {
                return renderEncoded(data, renderer);
            }
            Analysis analysis = analysis();
            requireNoAliasedRawRead();
            requireNoAmbiguousTypedString(data);
            if (!analysis.mentions()) {
                // The raw argument is never reachable from the template, whatever the
                // analysis concluded: a body that does not read an argument renders
                // the same against the escaped twins, and one that reads it in a way
                // the analysis missed reads the escaped value.
                Map<String, Object> escaped = withoutReservedKeys(data);
                for (String name : names) {
                    if (data.containsKey(name)) {
                        escaped.put(name, escapeLeaves(data.get(name)));
                    }
                }
                return renderer.render(body, escaped);
            }
            requireNoRawReference(data);
            Map<String, Object> escaped = withoutReservedKeys(data);
            Map<String, Object> inert = new LinkedHashMap<>(escaped);
            Inert stand = new Inert(inertKeys, inertStrings);
            for (String name : names) {
                Object[] twin = twinsOf(name, data.get(name), stand);
                escaped.put(name, twin[0]);
                inert.put(name, twin[1]);
            }
            for (String name : analysis.raw()) {
                Object value = data.get(name);
                escaped.put(RAW_PREFIX + name, value);
                inert.put(RAW_PREFIX + name, stand.of(value, false));
            }
            for (String name : analysis.bare()) {
                Object live = data.get(name);
                escaped.put(VALUE_PREFIX + name, bareJson(name, live, typedFor(name, live)));
                inert.put(VALUE_PREFIX + name, WILDCARD_JSON);
            }
            String sent = renderer.render(analysis.rewritten(), escaped);
            if (sent == null || sent.isBlank()) {
                // A JSON body template that reads an argument and renders nothing — a
                // model-chosen value switched off the section holding the document —
                // would go out as a request without a body. A call meant to send none
                // configures no body.
                throw refused("empty", "The request was NOT sent: with the arguments substituted, the JSON request body is empty. "
                        + "Send the values the tool needs to build its request.");
            }
            JsonNode actual = parseOrNull(sent);
            if (actual == null) {
                throw refused("not_json", "The request was NOT sent: with the arguments substituted, the request body is not valid "
                        + "JSON. Send plain values; if they are plain already, the tool's body template needs fixing.");
            }
            String marked;
            try {
                marked = renderer.render(analysis.inert(), inert);
            } catch (ITemplatingEngine.TemplateEngineException | RuntimeException e) {
                marked = null;
            }
            // Read twice: with every marked span collapsed, for the structure; with the
            // marks taken out and the text they held kept, for the references.
            JsonNode expected = marked == null ? null : parseOrNull(slotsCollapsed(marked));
            String benign = marked == null ? null : withoutSlotMarks(marked);
            if (expected == null || !sameStructure(expected, actual)) {
                throw refused("structure", "The request was NOT sent: an argument value would change the structure of the JSON "
                        + "request body. A value used outside a JSON string may only be a plain number, true, false or null; "
                        + "send simpler values.");
            }
            if (!referencesComeFromTheTemplate(benign, sent)) {
                // ${vars:…}, ${vault:…} and the other references are resolved AFTER this
                // check. One an argument wrote would be expanded into the body here — a
                // variable's value is not escaped, so it could break the JSON this check
                // just accepted. The escaped data already writes every argument brace as
                // a JSON escape and json: reads are refused above, so this is the
                // backstop for what is left: an argument '$' in front of a '{name:' the
                // author wrote. It compares counts, so it holds only where both renders
                // take the same branches.
                throw refused("reference", "The request was NOT sent: an argument value contains a ${...} reference, which is only "
                        + "resolved where the tool's configuration writes it. Send the value without '${'.");
            }
            return sent;
        }

        /**
         * A rendered header value with a control character (CR, LF, NUL, ...) would
         * split or corrupt the header block. Judged on the rendered value, so no alias
         * or namespace can carry one past it.
         */
        public void checkHeader(String headerName, String renderedValue) {
            if (renderedValue != null && containsControlCharacter(renderedValue)) {
                throw refused("header", "The request was NOT sent: a value substituted into the request header '" + headerName
                        + "' contains a control character (such as a line break), which a header cannot carry. Send the value "
                        + "without control characters.");
            }
        }
    }

    /**
     * The template-data key a {@code forEach} / batch path starts at, read with the
     * grammar the selector uses ({@code PathNavigator}): the path is trimmed, its
     * first {@code .}-separated segment is the key up to an {@code [index]}. So
     * {@code order-items}, {@code items[0].tags} and {@code items} start at the key
     * {@code order-items}, {@code items} and {@code items}.
     */
    static String rootKey(String pathToTargetArray) {
        String path = pathToTargetArray.trim();
        int end = path.indexOf('.');
        String segment = end < 0 ? path : path.substring(0, end);
        int index = segment.indexOf('[');
        return index < 0 ? segment : segment.substring(0, index);
    }

    /** A copy of the template data without the keys reserved for the guard. */
    private static Map<String, Object> withoutReservedKeys(Map<String, Object> data) {
        Map<String, Object> copy = new LinkedHashMap<>(data);
        copy.keySet().removeIf(ToolArgumentBodyEscaper::isReservedDataKey);
        return copy;
    }

    /**
     * The inert render as the structural check reads it: every span the inert
     * template marked is replaced by what it stands for — a wildcard value for a
     * serialised slot, one inert character for a helper's text. A mark without its
     * closing mark is left in: the text then does not parse, or its leaf differs,
     * and the call is refused.
     */
    static String slotsCollapsed(String marked) {
        if (marked.indexOf(SLOT_OPEN) < 0 && marked.indexOf(TEXT_OPEN) < 0) {
            return marked;
        }
        StringBuilder out = new StringBuilder(marked.length());
        int i = 0;
        while (i < marked.length()) {
            char c = marked.charAt(i);
            if (c == SLOT_OPEN || c == TEXT_OPEN) {
                int close = marked.indexOf(c == SLOT_OPEN ? SLOT_CLOSE : TEXT_CLOSE, i + 1);
                if (close >= 0) {
                    out.append(c == SLOT_OPEN ? WILDCARD_JSON : String.valueOf(INERT));
                    i = close + 1;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** The inert render with the marks removed and the text between them kept. */
    static String withoutSlotMarks(String marked) {
        if (marked.indexOf(SLOT_OPEN) < 0 && marked.indexOf(TEXT_OPEN) < 0) {
            return marked;
        }
        StringBuilder out = new StringBuilder(marked.length());
        for (int i = 0; i < marked.length(); i++) {
            char c = marked.charAt(i);
            if (c < SLOT_OPEN || c > TEXT_CLOSE) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Refuses a call whose request path a substituted value cannot be part of. */
    static void refusePath(String message) {
        throw refused("path", message);
    }

    /** A refusal carrying its metric reason; counted by {@link #countRefusal}. */
    private static ArgumentRefusedException refused(String reason, String message) {
        return new ArgumentRefusedException(reason, message);
    }

    /**
     * What a deployment should know about {@code body} as a tool body: every
     * construct that reads a model argument outside a JSON string in a form other
     * than a plain {@code {arg}} — those are checked per call and refused when the
     * value is more than one JSON token. Names constructs, never values; empty when
     * there is nothing to say.
     */
    public static List<String> deployTimeFindings(String body, Set<String> argumentNames) {
        if (body == null || body.isEmpty() || argumentNames.isEmpty() || WHOLE_BODY_TEMPLATE.matcher(body.trim()).matches()) {
            return List.of();
        }
        return analyse(body, argumentNames).findings();
    }

    /**
     * The {@code json:} expressions of {@code body} that read a tool argument
     * through a section variable: every tool call of it is refused
     * ({@code raw_alias}). Names constructs, never values.
     */
    public static List<String> rawAliasFindings(String body, Set<String> argumentNames) {
        if (body == null || body.isEmpty() || argumentNames.isEmpty() || WHOLE_BODY_TEMPLATE.matcher(body.trim()).matches()) {
            return List.of();
        }
        return analyse(body, argumentNames).aliasedRaw().stream().map(expression -> "{" + expression + "}").toList();
    }

    /**
     * The constructs of a form or XML body whose result depends on an argument
     * being written there encoded.
     *
     * @param transformed
     *            read an argument through a function, a method or a comparison,
     *            which work on the encoded text
     * @param asFields
     *            stand where a form field's name is expected, so the argument is
     *            one encoded name and adds no {@code key=value} part
     * @param inCdata
     *            expressions in a CDATA section, where XML entities are not decoded
     */
    record EncodedReads(List<String> transformed, List<String> asFields, List<String> inCdata) {
    }

    /**
     * What a deployment should know about a form or XML {@code body}: see
     * {@link EncodedReads}. A plain {@code {name}}, a default for an absent one, a
     * presence check and a loop over an argument read it as before and are not
     * named. One pass over the body; names constructs, never values.
     */
    static EncodedReads encodedReads(String body, Set<String> argumentNames, boolean form) {
        Set<String> transformed = new LinkedHashSet<>();
        Set<String> asFields = new LinkedHashSet<>();
        Set<String> inCdata = new LinkedHashSet<>();
        var scan = new ArgumentScan(argumentNames);
        // What the CDATA section or comment around the place read now ends with.
        String xmlEnd = null;
        Matcher reference = REFERENCE_OPENER.matcher(body);
        boolean inFieldName = form;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            char next = i + 1 < body.length() ? body.charAt(i + 1) : 0;
            if (next == '{' && (c == '\\' || c == '$' && reference.region(i, body.length()).lookingAt())) {
                // an escaped brace, or a ${ns:…} reference, which is not an expression
                i++;
                continue;
            }
            if (!form && c != '{') {
                if (xmlEnd == null) {
                    xmlEnd = body.startsWith("<![CDATA[", i) ? "]]>" : body.startsWith("<!--", i) ? "-->" : null;
                } else if (body.startsWith(xmlEnd, i)) {
                    xmlEnd = null;
                }
            }
            if (c != '{') {
                inFieldName = form && (c == '&' || c != '=' && inFieldName);
                continue;
            }
            if (next == '!') {
                int close = body.indexOf("!}", i + 2);
                i = close < 0 ? body.length() : close + 1;
                continue;
            }
            boolean section = next == '#';
            if (!section && next != '/' && !isIdentifierStart(next)) {
                continue;
            }
            int end = next == '/' ? body.indexOf('}', i) : tagEnd(body, i + 1);
            if (end < 0) {
                break;
            }
            String tag = body.substring(i + 1, end).trim();
            i = end;
            if (section) {
                if (scan.openSection(tag.substring(1).trim())) {
                    transformed.add(namedConstruct(tag));
                }
            } else if (next == '/') {
                scan.closeSection(tag.substring(1).trim());
            } else if (scan.readsArgument(tag)) {
                if (!PLAIN_OUTPUT.matcher(tag).matches() && !PLAIN_SERIALIZE.matcher("{" + tag + "}").matches()) {
                    transformed.add(namedConstruct(tag));
                } else if (inFieldName) {
                    asFields.add(namedConstruct(tag));
                } else if ("]]>".equals(xmlEnd)) {
                    inCdata.add(namedConstruct(tag));
                }
            }
        }
        return new EncodedReads(List.copyOf(transformed), List.copyOf(asFields), List.copyOf(inCdata));
    }

    /** What the names in a template mean while {@link #encodedReads} walks it. */
    private static final class ArgumentScan {
        /** Template data that is not an argument, nor a property of one. */
        private static final Set<String> DATA_ROOTS = Set.of("properties", "context", "memory", "snippets", "vars", "userInfo",
                "conversationInfo", "conversationLog");
        private static final Set<String> WORDS = Set.of("true", "false", "null", "and", "or", "eq", "ne", "gt", "ge", "lt", "le", "is",
                "in", "ni", "if");

        /**
         * An open section; {@code locals}: names it binds to something else than an
         * argument.
         */
        private record Open(String section, boolean withArgument, Set<String> locals) {
        }

        /** The arguments and their aliases: an alias holds the encoded text as well. */
        private final Set<String> names;
        private final Deque<Open> open = new ArrayDeque<>();

        ArgumentScan(Set<String> argumentNames) {
            names = new HashSet<>(argumentNames);
        }

        boolean readsArgument(String expression) {
            String text = withoutLiterals(expression);
            return mentionsAny(text, names, new ArrayDeque<>()) || readsScopedProperty(text);
        }

        /**
         * Whether {@code text} reads a name that a {@code {#with argument}} around it
         * can resolve to a property of the argument.
         */
        private boolean readsScopedProperty(String text) {
            if (open.stream().noneMatch(Open::withArgument)) {
                return false;
            }
            for (int i = 0; i < text.length(); i++) {
                if (!isIdentifierPart(text.charAt(i))) {
                    continue;
                }
                int start = i;
                while (i < text.length() && isIdentifierPart(text.charAt(i))) {
                    i++;
                }
                char before = start == 0 ? 0 : text.charAt(start - 1);
                char after = i < text.length() ? text.charAt(i) : 0;
                String word = text.substring(start, i);
                if (before != '.' && before != ':' && after != ':' && after != '(' && !Character.isDigit(word.charAt(0))
                        && !WORDS.contains(word) && !DATA_ROOTS.contains(word)
                        && open.stream().noneMatch(section -> section.locals().contains(word))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Reads a section tag. Whether it computes with an argument instead of only
         * testing its presence or walking it.
         */
        boolean openSection(String content) {
            String section = leadingIdentifier(content);
            String params = content.substring(section.length()).trim();
            String source = readPart(section, params);
            boolean reads = readsArgument(source);
            boolean transforms = false;
            Set<String> locals = new HashSet<>();
            switch (section) {
                case "for", "each" -> {
                    bind("each".equals(section) ? "it" : leadingIdentifier(params), reads, locals);
                    transforms = reads && !PLAIN_PATH.matcher(source.trim()).matches();
                }
                case "let", "set" -> {
                    for (String assignment : splitParams(params)) {
                        int eq = assignment.indexOf('=');
                        if (eq > 0) {
                            String value = assignment.substring(eq + 1);
                            boolean readsHere = readsArgument(value);
                            bind(leadingIdentifier(assignment), readsHere, locals);
                            transforms |= readsHere && !PLAIN_OUTPUT.matcher(value).matches();
                        }
                    }
                }
                case "with" -> transforms = reads && !PLAIN_PATH.matcher(params).matches();
                case "if" -> transforms = reads && !testsPresenceOnly(params);
                case "else" -> transforms = reads && !testsPresenceOnly(params.startsWith("if ") ? params.substring(3) : params);
                default -> transforms = reads;
            }
            if (!BLOCK_LABELS.contains(section) && !params.endsWith("/")) {
                open.push(new Open(section, reads && "with".equals(section), locals));
            }
            return transforms;
        }

        private void bind(String name, boolean toArgument, Set<String> locals) {
            if (toArgument) {
                names.add(name);
            } else {
                locals.add(name);
            }
        }

        void closeSection(String section) {
            if (section.isEmpty()) {
                open.poll();
            } else if (open.stream().anyMatch(candidate -> candidate.section().equals(section))) {
                while (!open.pop().section().equals(section)) {
                    // a section left open inside the one that is closed
                }
            }
        }
    }

    /** Whether a condition only asks if values are there: {@code a && !b}. */
    private static boolean testsPresenceOnly(String condition) {
        boolean operandExpected = true;
        for (String part : splitParams(condition.replace('!', ' ').replace('(', ' ').replace(')', ' '))) {
            boolean operator = part.equals("&&") || part.equals("||") || part.equals("and") || part.equals("or");
            if (operator == operandExpected || !operator && !PLAIN_PATH.matcher(part).matches()) {
                return false;
            }
            operandExpected = operator;
        }
        return !operandExpected;
    }

    /** {@code text} with every quoted literal emptied. */
    static String withoutLiterals(String text) {
        StringBuilder out = new StringBuilder(text.length());
        char literal = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (literal == 0) {
                out.append(c);
                literal = c == '\'' || c == '"' ? c : 0;
            } else if (c == literal) {
                out.append(c);
                literal = 0;
            }
        }
        return out.toString();
    }

    private static String namedConstruct(String tag) {
        return "{" + (tag.length() > MAX_NAMED_CONSTRUCT ? tag.substring(0, MAX_NAMED_CONSTRUCT) + "…" : tag) + "}";
    }

    /**
     * The names a section start tag makes local inside it ({@code content} is the
     * tag without its braces and its {@code #}): a {@code for} alias, the
     * {@code it} of an {@code each}, the names a {@code let}/{@code set} declares;
     * {@code null} for a {@code with}, inside which any name may resolve against
     * its object.
     */
    static Set<String> sectionLocals(String content) {
        String trimmed = content.trim();
        String sectionName = leadingIdentifier(trimmed);
        Section section = section("", sectionName, trimmed.substring(sectionName.length()).trim(), false, false, OUTSIDE, Set.of(),
                new ArrayDeque<>());
        return section.shadowsAll ? null : section.aliases;
    }

    /**
     * Whether a {@code {...}} expression reads a tool argument at its root —
     * {@code {name}}, {@code {name.first}}, {@code {data:name}} — and so is escaped
     * on the tool path.
     */
    public static boolean isArgumentExpression(String expression, Set<String> argumentNames) {
        String inner = expression.startsWith("{") && expression.endsWith("}") ? expression.substring(1, expression.length() - 1) : expression;
        if (inner.startsWith("data:")) {
            inner = inner.substring("data:".length());
        }
        return argumentNames.contains(rootName(inner, argumentNames));
    }

    /**
     * Canonical JSON for a non-textual tool argument: decimals in plain notation
     * with their digits unchanged ({@code 0.0000001}, not {@code 1E-7}).
     */
    public static String plainJson(JsonNode node) {
        try {
            return PLAIN_JSON.writeValueAsString(node);
        } catch (Exception e) {
            return node.toString();
        }
    }

    // ------------------------------------------------------------- analysis

    /**
     * The body template rewritten for the escaped render, and what it reads.
     *
     * @param rewritten
     *            plain bare {@code {arg}} pointed at {@code eddiJsonVal_arg},
     *            arguments inside {@code json:} pointed at {@code eddiJsonRaw_arg}
     * @param inert
     *            {@code rewritten} for the inert render: the same template with the
     *            tags whose text may differ between two renders marked (a lone
     *            {@code json:serialize} outside a string, a helper call inside one)
     * @param bare
     *            arguments read as a plain bare {@code {arg}}
     * @param raw
     *            arguments read inside a {@code json:} expression
     * @param decoded
     *            the {@code raw} arguments read by a {@code json:} expression other
     *            than a lone {@code json:serialize(...)}: one that may decode them
     * @param mentions
     *            whether any tag of the template mentions an argument at all
     * @param findings
     *            constructs worth a deploy-time warning
     * @param aliasedRaw
     *            the {@code json:} expressions that read an argument through a
     *            section variable: refused for every call
     * @param ambiguous
     *            arguments read as a plain {@code {arg}} where the JSON string
     *            state is unknown
     */
    record Analysis(String rewritten, String inert, Set<String> bare, Set<String> raw, Set<String> decoded, boolean mentions,
            List<String> findings, Set<String> aliasedRaw, Set<String> ambiguous) {
    }

    /** JSON string state of the analysis: outside a string. */
    private static final int OUTSIDE = 0;
    /** Inside a JSON string. */
    private static final int INSIDE = 1;
    /**
     * Branches of a section left the string state differently: no expression after
     * them is classified as bare; the structural check judges what they render.
     */
    private static final int UNKNOWN = 2;

    private static int toggle(int quote) {
        return quote == UNKNOWN ? UNKNOWN : 1 - quote;
    }

    private static final class Section {
        final String tag;
        final Set<String> aliases;
        final boolean shadowsAll;
        final boolean readsArgument;
        /**
         * Whether what the section binds may hold an argument's escaped twin: it reads
         * an argument, a variable an enclosing section bound from one, {@code this} or
         * the {@code data:} map.
         */
        final boolean tainted;
        /**
         * The variables the section declares that may hold an argument's escaped twin:
         * judged per assignment for a {@code let}/{@code set} (Qute binds each one
         * separately), all of them for a loop whose source is tainted.
         */
        final Set<String> taintedLocals;
        /**
         * A {@code when}/{@code switch}: only its {@code is}/{@code case}/{@code else}
         * blocks render, never the text before the first of them.
         */
        final boolean selector;
        /** Whether a block label of this section has been met. */
        boolean sawBlock;
        /**
         * An {@code if}, {@code when}/{@code switch} or loop: Qute renders one of its
         * alternatives (a loop, its body any number of times), so each alternative
         * starts at {@link #entry} and the state after it is the join of their ends.
         */
        final boolean branching;
        /** A loop, which may render no iteration at all. */
        final boolean loop;
        /** The string state where the section starts. */
        final int entry;
        /** The string state at the end of each alternative closed so far. */
        final List<Integer> ends = new ArrayList<>();
        /** Whether a default alternative ({@code {#else}}) is present. */
        boolean hasDefault;
        boolean reported;

        Section(String tag, Set<String> aliases, boolean shadowsAll, boolean readsArgument, boolean tainted, Set<String> taintedLocals,
                boolean selector, boolean branching, boolean loop, int entry) {
            this.tag = tag;
            this.aliases = aliases;
            this.shadowsAll = shadowsAll;
            this.readsArgument = readsArgument;
            this.tainted = tainted;
            this.taintedLocals = taintedLocals;
            this.selector = selector;
            this.branching = branching;
            this.loop = loop;
            this.entry = entry;
        }

        /** The string state after the section: the join of every way through it. */
        int join(int last) {
            Set<Integer> states = new HashSet<>(ends);
            states.add(last);
            if (loop || !hasDefault) {
                states.add(entry);
            }
            return states.size() == 1 ? states.iterator().next() : UNKNOWN;
        }
    }

    private static final Set<String> THIS = Set.of("this");
    private static final Set<String> BRANCHING_SECTIONS = Set.of("if", "when", "switch", "each", "for");
    private static final Set<String> LOOP_SECTIONS = Set.of("each", "for");
    private static final Set<String> SELECTOR_SECTIONS = Set.of("when", "switch");

    /**
     * One linear pass over the template that tracks JSON string state (unescaped
     * quotes), Qute comments ({@code {! !}}), unparsed blocks ({@code {| |}}), the
     * Qute brace escape ({@code \{}) and the aliases that sections declare. Each
     * alternative of an {@code if}, {@code when}/{@code switch} or loop starts at
     * the string state of the section's entry, and the state after the section is
     * the one its alternatives agree on — or unknown, where no expression is
     * classified as bare. {@code mentions} errs on the side of yes: it only decides
     * whether the guarded render runs, and running it where it was not needed costs
     * a render, while skipping it where it was needed would send raw values.
     */
    static Analysis analyse(String body, Set<String> names) {
        StringBuilder out = new StringBuilder(body.length() + 32);
        Set<String> bare = new LinkedHashSet<>();
        Set<String> raw = new LinkedHashSet<>();
        Set<String> decoded = new LinkedHashSet<>();
        Set<String> findings = new LinkedHashSet<>();
        Set<String> aliasedRaw = new LinkedHashSet<>();
        Set<String> ambiguous = new LinkedHashSet<>();
        Deque<Section> sections = new ArrayDeque<>();
        // Where the inert template differs: {start, end, open mark} in `out`.
        List<int[]> marks = new ArrayList<>();
        boolean mentions = false;
        int quote = OUTSIDE;
        int n = body.length();
        int i = 0;
        while (i < n) {
            char c = body.charAt(i);
            if (c == '\\') {
                // Inside a JSON string: a JSON escape, two characters. Outside: only the
                // Qute brace escape matters, and it makes the brace literal text.
                int span = i + 1 < n && (quote != OUTSIDE || body.charAt(i + 1) == '{') ? 2 : 1;
                out.append(body, i, i + span);
                i += span;
                continue;
            }
            if (c == '"') {
                quote = toggle(quote);
                out.append(c);
                i++;
                continue;
            }
            if (c != '{' || i + 1 >= n) {
                out.append(c);
                i++;
                continue;
            }
            char next = body.charAt(i + 1);
            if (next == '!') {
                int close = body.indexOf("!}", i + 2);
                int stop = close < 0 ? n : close + 2;
                // Over-approximated: a name in a comment still counts as a mention, so
                // a misread of Qute's syntax can only make the guard run, never skip it.
                mentions |= mentionsAny(body.substring(i + 2, close < 0 ? n : close), names, sections);
                out.append(body, i, stop);
                i = stop;
                continue;
            }
            if (next == '|') {
                int close = body.indexOf("|}", i + 2);
                int contentEnd = close < 0 ? n : close;
                mentions |= mentionsAny(body.substring(i + 2, contentEnd), names, sections);
                // Literal output: its quotes are JSON quotes, its braces are not tags.
                for (int k = i + 2; k < contentEnd; k++) {
                    char u = body.charAt(k);
                    if (quote == INSIDE && u == '\\') {
                        k++;
                    } else if (u == '"') {
                        quote = toggle(quote);
                    }
                }
                int stop = close < 0 ? n : close + 2;
                out.append(body, i, stop);
                i = stop;
                continue;
            }
            // Qute skips a brace inside a quoted literal of a section or expression
            // ({#let a='}' b=name}), so the tag ends at the first brace outside one.
            int end = next == '#' || isIdentifierStart(next) ? tagEnd(body, i + 1) : body.indexOf('}', i + 1);
            if (end < 0) {
                out.append(body, i, n);
                break;
            }
            String tag = body.substring(i + 1, end);
            if (next == '#') {
                String content = tag.substring(1).trim();
                String sectionName = leadingIdentifier(content);
                String params = content.substring(sectionName.length()).trim();
                String read = readPart(sectionName, params);
                boolean readsArgument = mentionsAny(read, names, sections);
                mentions |= readsArgument;
                boolean selfClosing = params.endsWith("/");
                if (BLOCK_LABELS.contains(sectionName)) {
                    // The next alternative of the enclosing section starts where the
                    // section started, not where the previous alternative ended.
                    Section owner = sections.peek();
                    if (owner != null && owner.branching) {
                        // A when/switch renders only its blocks: the text before the first
                        // one is not an alternative, so its end state is not joined.
                        if (!owner.selector || owner.sawBlock) {
                            owner.ends.add(quote);
                        }
                        owner.sawBlock = true;
                        quote = owner.entry;
                        if ("else".equals(sectionName) && params.isEmpty() || "else".equals(params)) {
                            owner.hasDefault = true;
                        }
                    }
                } else if (!selfClosing) {
                    boolean tainted = readsArgument || readsTaintedName(read, sections);
                    sections.push(section("{" + tag + "}", sectionName, params, readsArgument, tainted, quote, names, sections));
                }
                out.append(body, i, end + 1);
                i = end + 1;
                continue;
            }
            if (next == '/') {
                if (!sections.isEmpty()) {
                    Section closed = sections.pop();
                    if (closed.branching) {
                        quote = closed.join(quote);
                    }
                }
                out.append(body, i, end + 1);
                i = end + 1;
                continue;
            }
            if (!isIdentifierStart(next)) {
                out.append(c);
                i++;
                continue;
            }
            int tagStart = out.length();
            out.append('{').append(expression(tag, quote, names, sections, bare, raw, decoded, findings, aliasedRaw, ambiguous)).append('}');
            char mark = slotMark(tag, quote);
            if (mark != 0) {
                marks.add(new int[]{tagStart, out.length(), mark});
            }
            mentions |= mentionsAny(tag, names, sections) || expressionRootIsArgument(tag, names, sections);
            i = end + 1;
        }
        // Fail closed: mentions only decides whether the guarded render runs, and a
        // misread of Qute's syntax above must never make it skip a body that names an
        // argument. Any standalone occurrence of a name (not a property after a dot)
        // counts, aliases and literals included.
        // `this` at the template root is the data map itself, whose entries include
        // the arguments: a dynamic lookup or an iteration over it never spells a
        // name, so it counts as a read and gets the full check.
        // The data: namespace reaches the same map ({#for v in data:values}), so any
        // data: counts as well.
        mentions |= namesAnywhere(body, names) || namesAnywhere(body, THIS) || body.contains("data:");
        return new Analysis(out.toString(), inertTemplate(out, marks), bare, raw, decoded, mentions, List.copyOf(findings), aliasedRaw,
                ambiguous);
    }

    /**
     * Whether {@code text} has a {@code data:} read of the whole data map or a view
     * of it ({@link #DATA_MAP_VIEWS}), or one whose root is not a plain name. A
     * {@code data:} read of a named root entry is that entry, nothing more.
     */
    private static boolean readsWholeDataMap(String text) {
        for (int at = text.indexOf("data:"); at >= 0; at = text.indexOf("data:", at + 1)) {
            if (at > 0 && (isIdentifierPart(text.charAt(at - 1)) || text.charAt(at - 1) == '.')) {
                continue;
            }
            String root = leadingIdentifier(text.substring(at + 5));
            if (root.isEmpty() || DATA_MAP_VIEWS.contains(root)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a section's read part reads {@code this}, the {@code data:} map or a
     * variable that an enclosing tainted section bound (or any name inside a
     * tainted {@code {#with}}): what the new section binds may then hold an
     * argument's escaped twin.
     */
    private static boolean readsTaintedName(String text, Deque<Section> sections) {
        if (readsWholeDataMap(text) || anyNonPlainLocal(text, sections, word -> localIsTainted(word, sections))) {
            return true;
        }
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (isIdentifierStart(c) && (i == 0 || !isIdentifierPart(text.charAt(i - 1)) && text.charAt(i - 1) != '.')) {
                int end = i;
                while (end < text.length() && isIdentifierPart(text.charAt(end))) {
                    end++;
                }
                String word = text.substring(i, end);
                boolean namespaceName = end < text.length() && text.charAt(end) == ':';
                // a named data: read resolves against the root data, never a local or a
                // with-scope; the whole-map views were judged above
                // a name right after a namespace (json:serialize, str:concat) is that
                // namespace's function, not a variable
                if (!namespaceName && !afterNamespace(text, i) && ("this".equals(word) || localIsTainted(word, sections))) {
                    return true;
                }
                i = end;
                continue;
            }
            i++;
        }
        return false;
    }

    /**
     * Whether a variable of an enclosing section whose name is not a plain
     * identifier ({@code item-label}) stands whole in {@code text} and passes
     * {@code test}. Qute reads such a name as one identifier — a part runs to
     * whitespace, a dot, a bracket, a parenthesis or a comma — so a scan by
     * identifier characters would split it into names that match nothing. An
     * occurrence counts at the start of the text or after a name delimiter other
     * than a dot ({@link #startsQuteName}), not after a {@code data:} namespace;
     * one inside a quoted literal counts too, which can only refuse. Both ends must
     * be Qute name delimiters, so a variable is never matched inside a longer name
     * ({@code item-label} in {@code other-item-label}).
     */
    /**
     * Whether a Qute name can start right after {@code c}: whitespace, a bracket,
     * parenthesis, brace or comma, an operator ({@code !}, {@code =}), a namespace
     * colon or a literal's quote. Not a dot (a property follows it) and not a
     * character that belongs to a name ({@code -}, letters, digits, ...).
     */
    private static boolean startsQuteName(char c) {
        return Character.isWhitespace(c) || "[](){},!=:'\"".indexOf(c) >= 0;
    }

    /**
     * Whether a Qute name ends at {@code c}: a delimiter of {@link #endsQutePart},
     * or a closing bracket or brace, a colon or a literal's quote.
     */
    private static boolean endsQuteName(char c) {
        return endsQutePart(c) || "]}:'\"".indexOf(c) >= 0;
    }

    private static boolean anyNonPlainLocal(String text, Deque<Section> sections, Predicate<String> test) {
        for (Section section : sections) {
            for (String alias : section.aliases) {
                if (isPlainIdentifier(alias)) {
                    continue;
                }
                for (int at = text.indexOf(alias); at >= 0; at = text.indexOf(alias, at + 1)) {
                    int after = at + alias.length();
                    // Qute's name runs between delimiters: '-' and every other character
                    // that is not one belong to the name, so other-item-label is not
                    // item-label. A name after a dot is a property, after data: a root.
                    boolean startOk = at == 0 || startsQuteName(text.charAt(at - 1)) && !afterDataNamespace(text, at);
                    boolean endOk = after == text.length() || endsQuteName(text.charAt(after));
                    if (startOk && endOk && test.test(alias)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Whether {@code word}, read inside the enclosing sections, resolves to a
     * variable bound from an argument: the innermost section declaring it is
     * tainted, or a {@code {#with}} on the way to it is tainted (any name may
     * resolve against its object).
     */
    private static boolean localIsTainted(String word, Deque<Section> sections) {
        for (Section section : sections) {
            if (section.aliases.contains(word)) {
                return section.taintedLocals.contains(word);
            }
            if (section.shadowsAll && section.tainted) {
                return true;
            }
        }
        return false;
    }

    /**
     * The mark the inert template puts around the tag {@code expression}, or 0 for
     * a tag both renders must agree on. Decided by where the tag stands and what it
     * is, never by what it reads: outside a JSON string a lone
     * {@code json:serialize(...)} prints one JSON value whatever its operand;
     * inside one, a helper call prints text that only has to stay inside that
     * string. Where the string state is unknown nothing is marked.
     */
    private static char slotMark(String expression, int quote) {
        Matcher namespace = NAMESPACE.matcher(expression);
        if (!namespace.find()) {
            return 0;
        }
        String ns = namespace.group(1);
        if (quote == OUTSIDE && "json".equals(ns) && isLoneSerialize(expression)) {
            return SLOT_OPEN;
        }
        if (quote == INSIDE && HELPER_NAMESPACES.contains(ns)) {
            return TEXT_OPEN;
        }
        return 0;
    }

    /** {@code rewritten} with each marked tag between its open and close mark. */
    private static String inertTemplate(StringBuilder rewritten, List<int[]> marks) {
        if (marks.isEmpty()) {
            return rewritten.toString();
        }
        StringBuilder inert = new StringBuilder(rewritten.length() + 2 * marks.size());
        int from = 0;
        for (int[] mark : marks) {
            char open = (char) mark[2];
            inert.append(rewritten, from, mark[0]).append(open).append(rewritten, mark[0], mark[1])
                    .append(open == SLOT_OPEN ? SLOT_CLOSE : TEXT_CLOSE);
            from = mark[1];
        }
        return inert.append(rewritten, from, rewritten.length()).toString();
    }

    /**
     * Whether any argument name occurs in {@code body} as a token of its own: not
     * preceded by an identifier character or a dot, not followed by an identifier
     * character. A name that is not a plain identifier counts wherever it occurs.
     */
    static boolean namesAnywhere(String body, Set<String> names) {
        for (String name : names) {
            if (name.isEmpty()) {
                continue;
            }
            if (!isPlainIdentifier(name)) {
                if (body.contains(name)) {
                    return true;
                }
                continue;
            }
            for (int at = body.indexOf(name); at >= 0; at = body.indexOf(name, at + 1)) {
                int after = at + name.length();
                boolean startOk = at == 0 || !isIdentifierPart(body.charAt(at - 1)) && body.charAt(at - 1) != '.';
                boolean endOk = after == body.length() || !isIdentifierPart(body.charAt(after));
                if (startOk && endOk) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The closing brace of the tag that starts at {@code from}, skipping braces
     * inside a single- or double-quoted literal, as Qute does; -1 when none.
     */
    static int tagEnd(String body, int from) {
        char literal = 0;
        for (int k = from; k < body.length(); k++) {
            char ch = body.charAt(k);
            if (literal != 0) {
                if (ch == literal) {
                    literal = 0;
                }
            } else if (ch == '\'' || ch == '"') {
                literal = ch;
            } else if (ch == '}') {
                return k;
            }
        }
        return -1;
    }

    /**
     * Whether {@code expression} is exactly one {@code json:serialize(...)} call:
     * no other {@code json:} inside it and nothing chained after its closing
     * parenthesis (a method on the serialised text could rebuild what it escaped).
     */
    static boolean isLoneSerialize(String expression) {
        String call = "json:serialize(";
        if (!expression.startsWith(call) || expression.indexOf("json:", 5) >= 0) {
            return false;
        }
        int depth = 0;
        char literal = 0;
        for (int k = call.length() - 1; k < expression.length(); k++) {
            char ch = expression.charAt(k);
            if (literal != 0) {
                if (ch == literal) {
                    literal = 0;
                }
            } else if (ch == '\'' || ch == '"') {
                literal = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')' && --depth == 0) {
                return expression.substring(k + 1).isBlank();
            }
        }
        return false;
    }

    /** Section parameters split on whitespace outside quoted literals. */
    static List<String> splitParams(String params) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char literal = 0;
        for (int k = 0; k < params.length(); k++) {
            char ch = params.charAt(k);
            if (literal == 0 && Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    parts.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            if (literal != 0 && ch == literal) {
                literal = 0;
            } else if (literal == 0 && (ch == '\'' || ch == '"')) {
                literal = ch;
            }
            current.append(ch);
        }
        if (!current.isEmpty()) {
            parts.add(current.toString());
        }
        return parts;
    }

    /**
     * The part of a section's parameters that reads data: what follows {@code in}
     * of a {@code for}, the right-hand sides of a {@code let}/{@code set} — the
     * names an alias declares are not reads.
     */
    static String readPart(String sectionName, String params) {
        if ("for".equals(sectionName)) {
            int in = params.indexOf(" in ");
            return in < 0 ? params : params.substring(in + 4);
        }
        if ("let".equals(sectionName) || "set".equals(sectionName)) {
            StringBuilder read = new StringBuilder();
            for (String assignment : splitParams(params)) {
                int eq = assignment.indexOf('=');
                read.append(eq < 0 ? assignment : assignment.substring(eq + 1)).append(' ');
                if (eq > 0 && assignment.charAt(eq - 1) == '?') {
                    // name?=default keeps what name resolves to unless that is null:
                    // the name itself is read too
                    read.append(assignment, 0, eq - 1).append(' ');
                }
            }
            return read.toString();
        }
        return params;
    }

    private static Section section(String tag, String sectionName, String params, boolean readsArgument, boolean tainted, int quote,
                                   Set<String> names, Deque<Section> sections) {
        Set<String> aliases = new HashSet<>();
        Set<String> taintedLocals = new HashSet<>();
        boolean shadowsAll = false;
        switch (sectionName) {
            case "for" -> {
                // Qute takes the alias as the whole first token ({#for item-x in items})
                List<String> tokens = splitParams(params);
                if (!tokens.isEmpty() && !"in".equals(tokens.get(0))) {
                    aliases.add(tokens.get(0));
                }
            }
            case "each" -> aliases.add("it");
            case "let", "set" -> {
                for (String assignment : splitParams(params)) {
                    int eq = assignment.indexOf('=');
                    if (eq > 0) {
                        // name?=default declares name: the ? marks the conditional default
                        String alias = assignment.substring(0, eq).trim();
                        boolean conditional = alias.endsWith("?");
                        alias = conditional ? alias.substring(0, alias.length() - 1).trim() : alias;
                        if (!alias.isEmpty()) {
                            aliases.add(alias);
                            // this variable's own read: its value, and itself for name?=default
                            String read = assignment.substring(eq + 1) + (conditional ? " " + alias : "");
                            if (mentionsAny(read, names, sections) || readsTaintedName(read, sections)) {
                                taintedLocals.add(alias);
                            }
                        }
                    }
                }
            }
            case "with" -> shadowsAll = true;
            default -> {
                // if, when, switch and anything else declare no alias.
            }
        }
        if (!"let".equals(sectionName) && !"set".equals(sectionName) && tainted) {
            taintedLocals.addAll(aliases);
        }
        return new Section(tag, aliases, shadowsAll, readsArgument, tainted, taintedLocals, SELECTOR_SECTIONS.contains(sectionName),
                BRANCHING_SECTIONS.contains(sectionName), LOOP_SECTIONS.contains(sectionName), quote);
    }

    /** Rewrites one {@code {...}} expression and records what it reads. */
    private static String expression(String expression, int quote, Set<String> names, Deque<Section> sections, Set<String> bare,
                                     Set<String> raw, Set<String> decoded, Set<String> findings, Set<String> aliasedRaw,
                                     Set<String> ambiguous) {
        boolean inString = quote != OUTSIDE;
        Matcher namespace = NAMESPACE.matcher(expression);
        String target = expression;
        String prefix = "";
        if (namespace.find()) {
            String ns = namespace.group(1);
            if ("json".equals(ns)) {
                // Only a lone json:serialize(...) never decodes what it reads.
                boolean decodes = !isLoneSerialize(expression);
                String rewritten = rawReferences(expression, names, sections, raw, decodes ? decoded : null);
                if (readsArgumentThroughVariable(expression, names, sections)) {
                    // reported by rawAliasFindings, with advice of its own
                    aliasedRaw.add(expression);
                }
                return rewritten;
            }
            if (!"data".equals(ns)) {
                if (!inString && mentionsAny(expression, names, sections)) {
                    findings.add("{" + expression + "} reads a tool argument outside a JSON string");
                }
                return expression;
            }
            prefix = "data:";
            target = expression.substring(namespace.end());
        }
        String root = rootName(target, names);
        String rest = target.substring(root.length());
        // data: reads the template data itself, past every local a section declares,
        // so an alias of the same name does not make it anything but the argument.
        boolean dataRead = !prefix.isEmpty();
        boolean argumentRoot = names.contains(root) && (dataRead || !shadowed(root, sections));
        if (quote == UNKNOWN && argumentRoot && rest.isBlank() && (dataRead || !insideWith(sections))) {
            ambiguous.add(root);
        }
        if (!inString) {
            // Inside {#with x} an unqualified name may resolve against x; a data: read
            // still reads the root data, so it keeps its namespace in the rewrite.
            boolean withScope = insideWith(sections);
            if (argumentRoot && rest.isBlank() && (dataRead || !withScope)) {
                bare.add(root);
                return (withScope ? "data:" : "") + VALUE_PREFIX + root;
            }
            if (argumentRoot || mentionsAny(expression, names, sections)) {
                findings.add("{" + expression + "} reads a tool argument outside a JSON string in a compound expression");
            } else {
                for (Section section : sections) {
                    if (section.readsArgument && !section.reported && (section.shadowsAll || section.aliases.contains(root))) {
                        section.reported = true;
                        findings.add(section.tag + " reads a tool argument, and {" + expression + "} inside it uses the result "
                                + "outside a JSON string");
                    }
                }
            }
        }
        return prefix + target;
    }

    /**
     * Inside {@code json:}: argument identifiers read the raw value. Each one is
     * recorded in {@code raw}, and in {@code decoded} too when that is not
     * {@code null}.
     */
    private static String rawReferences(String expression, Set<String> names, Deque<Section> sections, Set<String> raw,
                                        Set<String> decoded) {
        StringBuilder out = new StringBuilder(expression.length() + 16);
        int i = 0;
        char quote = 0;
        while (i < expression.length()) {
            char c = expression.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == quote) {
                    quote = 0;
                }
                i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                out.append(c);
                i++;
                continue;
            }
            boolean partStart = i == 0 || !isIdentifierPart(expression.charAt(i - 1)) && expression.charAt(i - 1) != '.';
            String hyphenated = partStart ? nonPlainNameAt(expression, i, names) : "";
            if (!hyphenated.isEmpty() || isIdentifierStart(c) && partStart) {
                int end = i + hyphenated.length();
                while (hyphenated.isEmpty() && end < expression.length() && isIdentifierPart(expression.charAt(end))) {
                    end++;
                }
                String word = expression.substring(i, end);
                boolean namespaceName = end < expression.length() && expression.charAt(end) == ':';
                // data: reads the template data itself, past every alias and with-scope
                boolean dataRead = afterDataNamespace(expression, i);
                if (!namespaceName && names.contains(word) && (dataRead || !shadowed(word, sections) && !insideWith(sections))) {
                    raw.add(word);
                    if (decoded != null) {
                        decoded.add(word);
                    }
                    out.append(RAW_PREFIX).append(word);
                } else {
                    out.append(word);
                }
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * Whether a {@code json:} expression reads an identifier that may hold an
     * argument's escaped twin rather than the argument: {@code this}, a variable
     * bound from an argument, or — inside a {@code {#with}} — an argument name or
     * any name of a tainted scope. A {@code data:} read is the template data itself
     * and is rewritten to the raw value instead.
     */
    private static boolean readsArgumentThroughVariable(String expression, Set<String> names, Deque<Section> sections) {
        if (anyNonPlainLocal(expression, sections, word -> variableMayHoldArgument(word, names, sections))) {
            return true;
        }
        int i = 0;
        char quote = 0;
        while (i < expression.length()) {
            char c = expression.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                i++;
                continue;
            }
            boolean partStart = i == 0 || !isIdentifierPart(expression.charAt(i - 1)) && expression.charAt(i - 1) != '.';
            String hyphenated = partStart ? nonPlainNameAt(expression, i, names) : "";
            if (!hyphenated.isEmpty() || isIdentifierStart(c) && partStart) {
                int end = i + hyphenated.length();
                while (hyphenated.isEmpty() && end < expression.length() && isIdentifierPart(expression.charAt(end))) {
                    end++;
                }
                String word = expression.substring(i, end);
                boolean namespaceName = end < expression.length() && expression.charAt(end) == ':';
                if (!namespaceName && afterDataNamespace(expression, i) && DATA_MAP_VIEWS.contains(word)) {
                    // data:this, data:values, data:get(...): the escaped twins in the whole map
                    return true;
                }
                // a name right after a namespace (json:serialize) is that namespace's
                // function, not a variable; data: was judged above
                if (!namespaceName && !afterNamespace(expression, i)) {
                    if ("this".equals(word) && !shadowed(word, sections)) {
                        return true;
                    }
                    if (variableMayHoldArgument(word, names, sections)) {
                        return true;
                    }
                }
                i = end;
                continue;
            }
            i++;
        }
        return false;
    }

    /**
     * Whether {@code word} resolves, through the enclosing sections, to something
     * that may hold an argument's escaped twin: the innermost section declaring it
     * is tainted, or a {@code {#with}} on the way is tainted or the word is an
     * argument name (which may resolve to the argument's escaped twin there).
     */
    private static boolean variableMayHoldArgument(String word, Set<String> names, Deque<Section> sections) {
        for (Section section : sections) {
            if (section.aliases.contains(word)) {
                return section.taintedLocals.contains(word);
            }
            if (section.shadowsAll && (section.tainted || names.contains(word))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the word at {@code at} directly follows a namespace's colon
     * ({@code json:serialize}, {@code data:name}).
     */
    private static boolean afterNamespace(String text, int at) {
        // the colon of an elvis ?: is not a namespace's
        return at > 1 && text.charAt(at - 1) == ':' && isIdentifierPart(text.charAt(at - 2));
    }

    /**
     * Whether the word at {@code at} directly follows a {@code data:} namespace.
     */
    private static boolean afterDataNamespace(String text, int at) {
        return at >= 5 && text.startsWith("data:", at - 5) && (at == 5 || !isIdentifierPart(text.charAt(at - 6)));
    }

    private static boolean expressionRootIsArgument(String expression, Set<String> names, Deque<Section> sections) {
        boolean dataRead = expression.startsWith("data:");
        String root = rootName(dataRead ? expression.substring(5) : expression, names);
        return names.contains(root) && (dataRead || !shadowed(root, sections));
    }

    /**
     * The name an expression starts with, as Qute reads it: Qute takes a whole
     * non-whitespace run up to a dot as one identifier, so {@code order-items} is
     * the argument {@code order-items}, never {@code order}. A declared argument
     * name that is not a plain identifier is matched whole; otherwise the leading
     * identifier.
     */
    private static String rootName(String text, Set<String> names) {
        String hyphenated = nonPlainNameAt(text, 0, names);
        return hyphenated.isEmpty() ? leadingIdentifier(text) : hyphenated;
    }

    /**
     * The longest declared name that is not a plain identifier
     * ({@code order-items}, {@code a$b}) and stands whole at {@code at}: followed
     * by the end, a dot, whitespace or a bracket, parenthesis or comma. Empty when
     * none does.
     * <p>
     * Only a name Qute reads as one identifier ({@link #isOneQutePart}) is matched.
     * On an untyped call the model chooses the keys, and one such as
     * {@code properties.userId} is not an argument a template can read: matched
     * whole, it turned the author's own {@code {properties.userId}} into a read of
     * {@code eddiJsonVal_properties}, an entry the model could supply as a second
     * argument. Such a key stays a guarded name, so its value is escaped wherever a
     * template does reach it, but no expression is ever rewritten for it.
     */
    private static String nonPlainNameAt(String text, int at, Set<String> names) {
        String found = "";
        for (String name : names) {
            if (name.length() > found.length() && !isPlainIdentifier(name) && isOneQutePart(name) && text.startsWith(name, at)) {
                int after = at + name.length();
                if (after == text.length() || endsQutePart(text.charAt(after))) {
                    found = name;
                }
            }
        }
        return found;
    }

    private static boolean endsQutePart(char c) {
        return Character.isWhitespace(c) || c == '.' || c == '[' || c == '(' || c == ')' || c == ',';
    }

    static boolean isPlainIdentifier(String name) {
        return !name.isEmpty() && leadingIdentifier(name).length() == name.length();
    }

    /**
     * Whether {@code name} is one identifier to Qute: letters, digits, {@code _},
     * {@code -} and {@code $} only. Anything else — a dot, whitespace, a bracket, a
     * parenthesis, a comma, a colon, a quote — ends a part of an expression or
     * starts another construct, so a key holding one spans more than the root of an
     * expression and must not be matched as that root.
     */
    static boolean isOneQutePart(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isIdentifierPart(c) && c != '-' && c != '$') {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code text} names an argument as an identifier of its own (not as a
     * property after a dot, not as a namespace). A name read through {@code data:}
     * is the argument even where a section declares an alias of the same name: that
     * namespace reads the template data, not the section's locals. A declared name
     * that is not a plain identifier ({@code order-items}, which Qute reads as one
     * identifier) is a mention wherever its text appears.
     */
    private static boolean mentionsAny(String text, Set<String> names, Deque<Section> sections) {
        for (String name : names) {
            if (!isPlainIdentifier(name) && text.contains(name)) {
                return true;
            }
        }
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (isIdentifierStart(c) && (i == 0 || !isIdentifierPart(text.charAt(i - 1)) && text.charAt(i - 1) != '.')) {
                int end = i;
                while (end < text.length() && isIdentifierPart(text.charAt(end))) {
                    end++;
                }
                String word = text.substring(i, end);
                boolean namespaceName = end < text.length() && text.charAt(end) == ':' && !"data".equals(word);
                boolean dataRead = i >= 5 && text.startsWith("data:", i - 5) && (i == 5 || !isIdentifierPart(text.charAt(i - 6)));
                if (!namespaceName && names.contains(word) && (dataRead || !shadowed(word, sections))) {
                    return true;
                }
                i = end;
                continue;
            }
            i++;
        }
        return false;
    }

    /** Whether an enclosing section declares {@code name} as its own alias. */
    private static boolean shadowed(String name, Deque<Section> sections) {
        for (Section section : sections) {
            if (section.aliases.contains(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Inside {@code {#with x}} a bare name may resolve to a property of {@code x}
     * as well as to the argument, so nothing there is rewritten — it reads the
     * escaped data and the structural check judges it.
     */
    private static boolean insideWith(Deque<Section> sections) {
        for (Section section : sections) {
            if (section.shadowsAll) {
                return true;
            }
        }
        return false;
    }

    static String leadingIdentifier(String text) {
        int end = 0;
        while (end < text.length() && isIdentifierPart(text.charAt(end))) {
            end++;
        }
        return end > 0 && isIdentifierStart(text.charAt(0)) ? text.substring(0, end) : "";
    }

    static boolean isIdentifierStart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean containsControlCharacter(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 && c != '\t' || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------- escaped values

    /**
     * The argument with every string, every map key and the text of every map or
     * list JSON-string-escaped: whatever part of it a template prints, no quote,
     * backslash or control character survives unescaped.
     */
    static Object escapeLeaves(Object value) {
        return mapLeaves(value, null, (at, leaf, text) -> escapeContent(text));
    }

    /**
     * A place inside an argument; {@code key} is null for a position in a list, and
     * the argument itself is {@code null}.
     */
    private record Place(Place parent, String key) {
    }

    /** The keys from the argument down to {@code place}. */
    private static List<String> keysOf(Place place) {
        List<String> keys = new ArrayList<>();
        for (Place at = place; at != null; at = at.parent()) {
            keys.add(at.key());
        }
        Collections.reverse(keys);
        return keys;
    }

    /** Encodes one text of an argument. */
    private interface LeafEncoder {
        /**
         * @param value
         *            what {@code text} is the text of; null for a map key
         */
        String encode(Place at, Object value, String text);
    }

    /**
     * The argument with {@code encoder} applied to every string, every map key and
     * the text a map or list prints.
     */
    private static Object mapLeaves(Object value, Place at, LeafEncoder encoder) {
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            TextMap copy = new TextMap(() -> encoder.encode(at, map, canonicalText(map)));
            map.forEach((k, v) -> {
                Place entry = new Place(at, String.valueOf(k));
                copy.put(encoder.encode(entry, null, entry.key()), mapLeaves(v, entry, encoder));
            });
            return copy;
        }
        if (value instanceof Iterable<?> items) {
            TextList copy = new TextList(() -> encoder.encode(at, items, canonicalText(items)));
            items.forEach(item -> copy.add(mapLeaves(item, new Place(at, null), encoder)));
            return copy;
        }
        return encoder.encode(at, value, String.valueOf(value));
    }

    /**
     * {@code text} as XML character data or a quoted attribute value. Line breaks
     * and tabs are written as references too, because a parser normalises literal
     * ones; so are {@code $} and the opening brace, so no {@code ${ns:…}} resolver
     * that runs on the rendered body finds an opener an argument wrote.
     */
    private static String xmlText(String name, String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                case '{' -> out.append("&#123;");
                case '$' -> out.append("&#36;");
                case '\t' -> out.append("&#9;");
                case '\n' -> out.append("&#10;");
                case '\r' -> out.append("&#13;");
                default -> {
                    if (c < 0x20 || c >= 0xD800 && c <= 0xDFFF || c == 0xFFFE || c == 0xFFFF) {
                        throw refused("structure", "The request was NOT sent: argument '" + name + "' contains a character XML cannot "
                                + "carry (a control character). Send the value without it.");
                    }
                    out.appendCodePoint(c);
                }
            }
        }
        return out.toString();
    }

    /**
     * {@code s} as the content of a JSON string literal: quotes, backslashes and
     * control characters escaped, and every opening brace written as its JSON
     * escape. The receiver decodes the same text, but a {@code ${ns:…}} resolver
     * that runs on the rendered body later never finds an opener an argument wrote,
     * whichever branch the template took (a {@code $} the template writes in front
     * of the argument included). A JSON escape never contains a brace itself, so
     * the replacement cannot touch one.
     */
    static String escapeContent(String s) {
        String quoted = new String(JsonStringEncoder.getInstance().quoteAsString(s));
        return quoted.indexOf('{') < 0 ? quoted : quoted.replace("{", BRACE_ESCAPE);
    }

    static String canonicalText(Object value) {
        try {
            return PLAIN_JSON.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /**
     * Whether an argument read raw by {@code json:} could write a reference into
     * the body. {@code json:serialize} prints its JSON, which starts with a quote,
     * a bracket, a brace and a quote, or a scalar, so no {@code $} outside it can
     * join it: only a whole opener (dollar, brace, name, colon) inside counts.
     * {@code json:deserialize} prints the decoded value, whole or by a property
     * path into it, so every string the argument holds that is JSON is decoded (up
     * to {@link #MAX_DECODE_DEPTH} encodings; deeper is refused), and no text it
     * prints may hold an opener or start with the brace, name and colon a {@code $}
     * in front of it would complete.
     */
    static boolean holdsRawReference(Object value) {
        return serializedHoldsReference(value) || value != null && decodedHoldsReference(value, 0);
    }

    /**
     * The check for an argument only {@code json:serialize} reads: its JSON holds a
     * whole opener. Nothing is decoded, so the decode depth does not apply.
     */
    static boolean serializedHoldsReference(Object value) {
        return value != null && REFERENCE_OPENER.matcher(canonicalText(value)).find();
    }

    /** Whether a string {@code value} holds, decoded, prints a reference. */
    private static boolean decodedHoldsReference(Object value, int depth) {
        if (value instanceof String s) {
            Object decoded = decodeOrNull(s);
            if (decoded == null || decoded instanceof Number || decoded instanceof Boolean) {
                return false;
            }
            // this is decoding number depth + 1: past the limit, refused unjudged
            return depth >= MAX_DECODE_DEPTH || printsReference(decoded, depth + 1);
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (decodedHoldsReference(String.valueOf(entry.getKey()), depth) || decodedHoldsReference(entry.getValue(), depth)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Iterable<?> items) {
            for (Object item : items) {
                if (decodedHoldsReference(item, depth)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether a decoded value, or any key or value a template can reach in it,
     * prints text that could form a reference. Judged leaf by leaf, never on a
     * container's whole text (which would cost its size at every level): in the
     * text of a Java map or list a brace is preceded by {@code [}, {@code =},
     * {@code ", "} or nothing, never by a {@code $}, so an opener cannot span two
     * leaves, and the only reference part a container's own text starts with is a
     * map's brace followed by its first key.
     */
    private static boolean printsReference(Object decoded, int depth) {
        if (decoded instanceof String s) {
            return couldFormReference(s) || decodedHoldsReference(s, depth);
        }
        if (decoded instanceof Map<?, ?> map) {
            Iterator<?> keys = map.keySet().iterator();
            if (keys.hasNext() && REFERENCE_KEY.matcher(String.valueOf(keys.next())).lookingAt()) {
                return true;
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (printsReference(String.valueOf(entry.getKey()), depth) || printsReference(entry.getValue(), depth)) {
                    return true;
                }
            }
            return false;
        }
        if (decoded instanceof Iterable<?> items) {
            for (Object item : items) {
                if (printsReference(item, depth)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Printed as it is: an opener anywhere in it, or the brace, name and colon at
     * its start, after which a {@code $} printed in front completes one.
     */
    private static boolean couldFormReference(String text) {
        return REFERENCE_OPENER.matcher(text).find() || REFERENCE_NAME.matcher(text).lookingAt();
    }

    private static Object decodeOrNull(String s) {
        try {
            return DECODE.readValue(s);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A map whose own text — what a template prints for {@code {meta}} — is given,
     * computed only when printed (a nested argument would otherwise cost its whole
     * text at every level).
     */
    static final class TextMap extends LinkedHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        private final transient Supplier<String> text;

        TextMap(Supplier<String> text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text.get();
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    /** A list whose own text is given, computed only when printed. */
    static final class TextList extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;
        private final transient Supplier<String> text;

        TextList(Supplier<String> text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text.get();
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    // -------------------------------------------------------- inert values

    /**
     * Builds the stand-ins of the second render: the same shapes and lengths as the
     * escaped values, with every string that could form JSON structure replaced by
     * private-use characters. A string with no character that can form JSON
     * structure ({@link #isStructureFree}) is kept as it is: outside a string it is
     * at most a run of JSON tokens with nothing to join them, so it cannot change
     * the structure — the rendered body either parses to the same tree or does not
     * parse — and keeping it keeps conditions such as {@code {#if mode == 'express
     * delivery'}} taking the same branch in both renders.
     */
    private static final class Inert {
        private final AtomicInteger keys;
        private final Map<String, String> strings;

        Inert(AtomicInteger keys, Map<String, String> strings) {
            this.keys = keys;
            this.strings = strings;
        }

        Object of(Object value, boolean escapedLengths) {
            if (value instanceof Number number && !Double.isFinite(number.doubleValue())) {
                // Beyond a double: a bare slot refuses it, and so must every other use
                // outside a string — the stand-in cannot be a JSON number.
                return string(String.valueOf(value), escapedLengths);
            }
            if (value == null || value instanceof Number || value instanceof Boolean) {
                return value;
            }
            if (value instanceof String s) {
                return string(s, escapedLengths);
            }
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new TextMap(() -> inert(textLength(map, escapedLengths), 0));
                map.forEach((k, v) -> copy.put(key(String.valueOf(k)), of(v, escapedLengths)));
                return copy;
            }
            if (value instanceof Iterable<?> items) {
                List<Object> copy = new TextList(() -> inert(textLength(items, escapedLengths), 0));
                items.forEach(item -> copy.add(of(item, escapedLengths)));
                return copy;
            }
            return string(String.valueOf(value), escapedLengths);
        }

        private static int textLength(Object container, boolean escapedLengths) {
            String text = canonicalText(container);
            return escapedLengths ? escapeContent(text).length() : text.length();
        }

        /**
         * A structure-free string as it is; any other — and a number beyond the range
         * of a double, which outside a string must be refused as a bare slot refuses it
         * — as private-use characters of the same length. Equal values get equal
         * stand-ins and distinct values distinct ones (while the seeds last; a
         * collision can only refuse), so two argument-derived keys of an object stay
         * two keys and a comparison of two arguments takes the same branch in both
         * renders.
         */
        private String string(String s, boolean escapedLengths) {
            if (isStructureFree(s) && !beyondDouble(s)) {
                return s;
            }
            int length = escapedLengths ? escapeContent(s).length() : s.length();
            return strings.computeIfAbsent((escapedLengths ? 'e' : 'r') + s, k -> inert(length, keys.getAndIncrement() & Integer.MAX_VALUE));
        }

        private String key(String key) {
            if (isStructureFree(key) && !key.isEmpty() && !beyondDouble(key)) {
                return key;
            }
            return inert(Math.max(1, escapeContent(key).length()), keys.getAndIncrement() & Integer.MAX_VALUE);
        }

        /**
         * {@code length} private-use characters spelling {@code seed} in base 4096,
         * lowest digit first; seed 0 is a run of {@link #INERT}.
         */
        private static String inert(int length, int seed) {
            if (length <= 0) {
                return "";
            }
            int radix = INERT_LAST - INERT + 1;
            StringBuilder s = new StringBuilder(length);
            int rest = seed;
            for (int i = 0; i < length; i++) {
                s.append((char) (INERT + rest % radix));
                rest /= radix;
            }
            return s.toString();
        }
    }

    /**
     * Whether {@code s}, trimmed, is a JSON number whose value is beyond the range
     * of a double: written outside a string it would be a number a bare slot
     * refuses.
     */
    static boolean beyondDouble(String s) {
        String t = s.trim();
        if (t.isEmpty() || !JSON_NUMBER.matcher(t).matches()) {
            return false;
        }
        try {
            return Double.isInfinite(Double.parseDouble(t));
        } catch (NumberFormatException e) {
            // unreachable after the pattern; not a number, so nothing to refuse here
            return false;
        }
    }

    /**
     * Whether {@code s} holds no character that can form JSON structure or a
     * post-render reference: no quote, backslash, brace, bracket, comma, colon,
     * dollar sign, control character (CR, LF, TAB, ...) or private-use character
     * (the inert markers, the wildcard and the slot marks are all private-use, so a
     * value kept as it is can spell none of them). Letters of any script, digits,
     * spaces and other punctuation pass: written anywhere in a body, such a value
     * is string content or a run of bare tokens that JSON cannot join without a
     * separator it does not contain.
     */
    static boolean isStructureFree(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '\\' || c == '{' || c == '}' || c == '[' || c == ']' || c == ',' || c == ':'
                    || c == '$' || c >= PRIVATE_USE_FIRST && c <= PRIVATE_USE_LAST) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------- structural check

    /**
     * Whether every {@code ${namespace:...}} reference of the sent body is also in
     * the inert render, counted with multiplicity. The inert render replaces every
     * argument text that could form a reference ({@code $ { : }} are not kept), so
     * a reference only the sent body holds was written — whole or in part — by an
     * argument. References the template or author data wrote are in both.
     */
    static boolean referencesComeFromTheTemplate(String inert, String sent) {
        Map<String, Integer> allowed = new HashMap<>();
        boolean complete = eachReference(inert, reference -> {
            allowed.merge(reference, 1, Integer::sum);
            return true;
        });
        if (!complete) {
            // Too many openers sharing a closing brace to compare; refused rather than
            // judged on a partial count.
            return false;
        }
        // Checked as each reference is met, so the first one the template did not
        // write ends the scan: a value made of thousands of openers costs one
        // refusal, not a list of overlapping suffixes.
        return eachReference(sent, reference -> {
            Integer left = allowed.get(reference);
            if (left == null || left == 0) {
                return false;
            }
            allowed.put(reference, left - 1);
            return true;
        });
    }

    /**
     * Hands each reference opener ({@link #REFERENCE_OPENER}) of {@code text}, with
     * what follows it up to the first closing brace (or the end) — the span a
     * resolver would read — to {@code visitor}, and stops at the first
     * {@code false}. The closing brace is searched once per brace rather than once
     * per opener, so finding the spans is linear however many openers the text
     * holds. The spans themselves are not: openers that share one closing brace
     * give overlapping spans, and materialising each would cost the square of their
     * number. So the characters handed out are capped at
     * {@link #referenceSpanBudget} — twice the text, which spans that do not
     * overlap never come near — and the scan stops, as refused, past it.
     *
     * @return {@code false} when the visitor stopped the scan or the span budget
     *         ran out
     */
    private static boolean eachReference(String text, Predicate<String> visitor) {
        Matcher opener = REFERENCE_OPENER.matcher(text);
        long budget = referenceSpanBudget(text);
        long spent = 0;
        int from = 0;
        int close = -2; // -2: not searched yet, -1: no closing brace at all
        while (from < text.length() && opener.find(from)) {
            if (close == -2 || close >= 0 && close < opener.end()) {
                close = text.indexOf('}', opener.end());
            }
            int end = close < 0 ? text.length() : close + 1;
            spent += end - opener.start();
            if (spent > budget || !visitor.test(text.substring(opener.start(), end))) {
                return false;
            }
            from = opener.end();
        }
        return true;
    }

    /**
     * How many characters of reference spans {@link #eachReference} hands out for
     * {@code text}: twice its length plus a small constant. References that do not
     * overlap add up to at most the text itself.
     */
    static long referenceSpanBudget(String text) {
        return 2L * text.length() + 1024;
    }

    private static JsonNode parseOrNull(String text) {
        try {
            JsonNode node = CHECK_JSON.readTree(CONFIG_REFERENCE.matcher(text).replaceAll("0"));
            return node == null || node.isMissingNode() ? null : node;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether {@code actual} has the structure of {@code expected}, the inert
     * render: the same kind of node everywhere; objects with the same keys in the
     * same order (a key may differ only where the inert key is argument-derived);
     * arrays of the same length; author-written leaves equal; and at an
     * argument-derived string any string — unless the author wrote a JSON document
     * inside that string, which is compared the same way. A wildcard leaf is a
     * canonical bare slot: one value this class serialised itself.
     */
    static boolean sameStructure(JsonNode expected, JsonNode actual) {
        if (expected.isTextual() && WILDCARD.equals(expected.textValue())) {
            return true;
        }
        if (expected.getNodeType() != actual.getNodeType()) {
            return false;
        }
        if (expected.isTextual()) {
            if (!isArgumentDerived(expected.textValue())) {
                return expected.textValue().equals(actual.textValue());
            }
            JsonNode inner = parseOrNull(bareInertAsWildcards(expected.textValue()));
            if (inner == null || !inner.isContainerNode()) {
                return true;
            }
            JsonNode actualInner = parseOrNull(actual.textValue());
            return actualInner != null && sameStructure(inner, actualInner);
        }
        if (expected.isObject()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            Iterator<Map.Entry<String, JsonNode>> e = expected.fields();
            Iterator<Map.Entry<String, JsonNode>> a = actual.fields();
            while (e.hasNext()) {
                var expectedField = e.next();
                var actualField = a.next();
                // A key that is a canonical bare slot ({json:serialize(...)} in key position)
                // is the one string this class serialised itself: any key, like a wildcard
                // value.
                if (!WILDCARD.equals(expectedField.getKey()) && !isArgumentDerived(expectedField.getKey())
                        && !expectedField.getKey().equals(actualField.getKey())) {
                    return false;
                }
                if (!sameStructure(expectedField.getValue(), actualField.getValue())) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!sameStructure(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return expected.equals(actual);
    }

    /**
     * {@code json}, the inert text of a document inside a string, with every
     * argument that stands outside a string literal there written as the wildcard
     * value, so the document parses and that position takes exactly one value.
     */
    private static String bareInertAsWildcards(String json) {
        StringBuilder out = new StringBuilder(json.length() + 16);
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString && c == '\\' && i + 1 < json.length()) {
                out.append(c).append(json.charAt(++i));
            } else if (!inString && c >= INERT && c <= INERT_LAST) {
                while (i + 1 < json.length() && json.charAt(i + 1) >= INERT && json.charAt(i + 1) <= INERT_LAST) {
                    i++;
                }
                out.append(WILDCARD_JSON);
            } else {
                inString ^= c == '"';
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isArgumentDerived(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= INERT && c <= INERT_LAST) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------- bare values

    /**
     * The argument as the canonical JSON text of a bare value position.
     * <ul>
     * <li>a typed call: the value as the schema check validated it, serialised
     * (strings quoted, numbers with their digits);</li>
     * <li>an untyped call: a non-string as its JSON; a string that is valid JSON as
     * that JSON (a number keeps its text exactly); any other string quoted.</li>
     * </ul>
     * A non-finite number (beyond the range of a double) is refused. Every opening
     * brace inside a string or key is written as its JSON escape, as in
     * {@link #escapeContent}.
     */
    static String bareJson(String name, Object value, JsonNode typedValue) {
        JsonNode node;
        if (typedValue != null) {
            node = typedValue;
        } else if (value == null) {
            return "null";
        } else if (value instanceof String text) {
            JsonNode parsed = parseValueOrNull(text);
            if (parsed == null) {
                return "\"" + escapeContent(text) + "\"";
            }
            requireFinite(name, parsed);
            return parsed.isNumber() ? text.trim() : bareText(parsed);
        } else {
            try {
                node = PLAIN_JSON.valueToTree(value);
            } catch (IllegalArgumentException e) {
                throw refused("bare_value", "Argument '" + name + "' cannot be written as a JSON value. The request was NOT sent.");
            }
        }
        requireFinite(name, node);
        return bareText(node);
    }

    private static String bareText(JsonNode node) {
        try {
            return BARE_JSON.writeValueAsString(node);
        } catch (Exception e) {
            throw refused("bare_value", "An argument cannot be written as a JSON value. The request was NOT sent.");
        }
    }

    private static JsonNode parseValueOrNull(String text) {
        try {
            JsonNode node = CHECK_JSON.readTree(text);
            return node == null || node.isMissingNode() ? null : node;
        } catch (Exception e) {
            return null;
        }
    }

    private static void requireFinite(String name, JsonNode node) {
        if (node.isNumber()) {
            double d = node.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw refused("bare_value", "Argument '" + name + "' is a number too large to send. The request was NOT sent.");
            }
            return;
        }
        if (node.isContainerNode()) {
            Collection<JsonNode> children = new ArrayList<>();
            node.elements().forEachRemaining(children::add);
            for (JsonNode child : children) {
                requireFinite(name, child);
            }
        }
    }
}
