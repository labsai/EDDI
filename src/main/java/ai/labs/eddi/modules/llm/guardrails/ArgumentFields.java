/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The fields of a tool call's arguments that a {@code toolCallGuardrails} entry
 * screens, and the rewrite of those fields in place.
 * <p>
 * A field is addressed by a JSON pointer (RFC 6901) with one extension: a
 * segment that is exactly {@code *} means "every element of an array, every
 * member of an object". The empty pointer {@code ""} is the whole arguments
 * document, serialized — for a guardrail that reads JSON ({@code expression},
 * {@code json-object}). With no fields configured every string leaf of the
 * arguments is screened.
 * <p>
 * Numbers are kept exact and object members keep their order, and the arguments
 * are re-serialized only when a field actually changed, so a call no guardrail
 * rewrote reaches its tool byte for byte as the model wrote it.
 * <p>
 * Bounded: at most {@link #MAX_LEAVES} fields and {@link #MAX_CHARS} characters
 * of text per call, more for a pattern guardrail ({@link #MAX_PATTERN_LEAVES}).
 * Past either the call is too large to screen ({@link TooLargeException}),
 * which the caller never lets through unscreened: the call is refused, or a
 * human asked, whatever the guardrail's {@code failMode}.
 * <p>
 * A string that holds a JSON document is sent as that document, so for a
 * guardrail that matches patterns ({@link ContentGuardrail#screensDecodedText})
 * a {@link Screening} also reads what the string decodes to.
 *
 * @since 6.7.0
 */
public final class ArgumentFields {

    /** At most this many fields are screened per call and entry. */
    public static final int MAX_LEAVES = 256;

    /** At most this many characters of text are screened per call and entry. */
    public static final int MAX_CHARS = 256 * 1024;

    /**
     * The fields and characters for a guardrail that matches patterns, which costs
     * little per text: as many strings as a document inside one string may hold.
     */
    public static final int MAX_PATTERN_LEAVES = 10_000;
    public static final int MAX_PATTERN_CHARS = 4 * MAX_CHARS;

    /**
     * How many levels of JSON inside a JSON string are decoded for one field. A
     * string below the last level that still holds JSON text could not be checked.
     */
    public static final int MAX_DECODE_DEPTH = 3;

    /**
     * At most this many decoded texts are screened per call and entry, besides the
     * {@link #MAX_LEAVES} fields. A member name counts once.
     */
    public static final int MAX_DECODED_TEXTS = 10_000;

    /** At most this many characters of decoded text, for the same. */
    public static final int MAX_DECODED_CHARS = 16 * MAX_CHARS;

    /** How long one pattern entry may spend on one call. */
    static final long MAX_DECODED_MS = 5_000;

    private static final char BYTE_ORDER_MARK = (char) 0xFEFF;

    /** What stands in a refused call for a value that held what was found. */
    static final String WITHHELD = "[REDACTED]";

    /** The wildcard segment. */
    public static final String WILDCARD = "*";

    /** What a field configuration of "every string leaf" reports as its field. */
    public static final String ALL_STRING_FIELDS = "*";

    private static final ObjectMapper MAPPER = mapper().build();

    /** Exactly one JSON document that a tree holds completely. */
    private static final ObjectMapper STRICT = mapper().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** Reads the tokens of text that is not one strict document. */
    private static final ObjectMapper TOKENS = mapper().enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS).build();

    private static JsonMapper.Builder mapper() {
        return JsonMapper.builder().nodeFactory(JsonNodeFactory.withExactBigDecimals(true))
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    private ArgumentFields() {
    }

    /**
     * The arguments could not be parsed as JSON, or a pointer goes into a string
     * that looks like a JSON object or array but is not exactly one document (it is
     * malformed, repeats a name, or text follows it): what the receiver reads there
     * is not known.
     */
    public static final class UnparseableException extends Exception {
        UnparseableException() {
            super("arguments_unparseable", null, false, false);
        }
    }

    /** The selected fields exceed {@link #MAX_LEAVES} or {@link #MAX_CHARS}. */
    public static final class TooLargeException extends Exception {
        TooLargeException() {
            super("arguments_too_large", null, false, false);
        }
    }

    /**
     * Parses the raw arguments of a tool call. Null or blank arguments are the
     * empty object, as the executors treat them.
     */
    public static Document parse(String rawArguments) throws UnparseableException {
        if (rawArguments == null || rawArguments.isBlank()) {
            return new Document(rawArguments, MAPPER.createObjectNode());
        }
        if (rawArguments.length() > 4 * MAX_CHARS) {
            // Larger than anything that could be screened; not worth parsing.
            return new Document(rawArguments, null);
        }
        try {
            JsonNode root = MAPPER.readTree(rawArguments);
            if (root == null || root.isMissingNode()) {
                throw new UnparseableException();
            }
            return new Document(rawArguments, root);
        } catch (JsonProcessingException e) {
            throw new UnparseableException();
        }
    }

    /**
     * Whether {@code pointer} is a valid field: {@code ""} or a JSON pointer whose
     * {@code ~} escapes are {@code ~0}/{@code ~1} and whose {@code *} appears only
     * as a whole segment. Returns the problem, or null when it is valid.
     */
    public static String pointerProblem(String pointer) {
        if (pointer == null) {
            return "a field must not be null";
        }
        if (pointer.isEmpty()) {
            return null;
        }
        if (pointer.charAt(0) != '/') {
            return "'" + shown(pointer) + "' is not a JSON pointer: it must be \"\" (the whole arguments) or start with '/', e.g. \"/body\"";
        }
        for (String segment : pointer.substring(1).split("/", -1)) {
            for (int i = 0; i < segment.length(); i++) {
                if (segment.charAt(i) == '~' && (i + 1 >= segment.length() || (segment.charAt(i + 1) != '0' && segment.charAt(i + 1) != '1'))) {
                    return "'" + shown(pointer) + "': '~' must be followed by 0 or 1 (~0 is '~', ~1 is '/')";
                }
            }
            if (segment.contains(WILDCARD) && !segment.equals(WILDCARD)) {
                return "'" + shown(pointer) + "': '*' may only stand for a whole segment (every element or member), as in \"/items/*/text\"";
            }
        }
        return null;
    }

    private static String shown(String text) {
        String cut = text.length() > 60 ? text.substring(0, 60) + "..." : text;
        return cut.replaceAll("[\\r\\n\\t]", "_");
    }

    /** One parsed arguments document. Not thread-safe; one per call screening. */
    public static final class Document {
        private final String raw;
        private JsonNode root;
        private boolean changed;
        /**
         * Each JSON-encoded string decoded once, keyed by the string's node: every
         * pointer into it shares one tree, so one field's rewrite is not undone when
         * another's is encoded back.
         */
        private final Map<JsonNode, Embedded> decodedStrings = new IdentityHashMap<>();
        /**
         * The decoded documents rewritten since they were last encoded: encoding waits
         * until the string is read, so that many rewrites in one document cost one
         * encoding.
         */
        private final Set<Embedded> dirty = new HashSet<>();
        /** Rewrites applied so far; see {@link Field#replace}. */
        private int edits;
        /** Bumped when the whole document is replaced: older fields point nowhere. */
        private int generation;

        private Document(String raw, JsonNode root) {
            this.raw = raw;
            this.root = root;
        }

        /** True when a field was rewritten. */
        public boolean changed() {
            return changed;
        }

        /**
         * The arguments to send: the raw text when nothing changed, otherwise the
         * re-serialized document.
         */
        public String arguments() {
            if (!changed) {
                return raw;
            }
            flush(null);
            try {
                return MAPPER.writeValueAsString(root);
            } catch (JsonProcessingException e) {
                // A tree Jackson built itself always serializes.
                throw new IllegalStateException("tool-call arguments could not be serialized", e);
            }
        }

        /**
         * The fields one entry screens: every string leaf when {@code fields} is null
         * or empty, otherwise each pointer's targets (a missing path selects nothing).
         *
         * @throws TooLargeException
         *             past {@link #MAX_LEAVES} fields or {@link #MAX_CHARS} characters
         * @throws UnparseableException
         *             when a pointer goes into a string that is not exactly one JSON
         *             document
         */
        public List<Field> select(List<String> fields) throws TooLargeException, UnparseableException {
            return select(fields, false);
        }

        /**
         * The same, for a guardrail that matches patterns when {@code patterns} is
         * true. It may screen more fields, and a pointer into text that is no JSON
         * document (plain text, or a document with something in front) selects the
         * whole text: the field may be in there for a receiver that reads it. Text that
         * starts like a document but is not exactly one throws for every guardrail:
         * there a field exists, and a pattern for its value ({@code ^9999$}) would not
         * match the text around it.
         */
        public List<Field> select(List<String> fields, boolean patterns) throws TooLargeException, UnparseableException {
            if (root == null) {
                throw new TooLargeException();
            }
            flush(null);
            Selection selected = new Selection(patterns);
            if (fields == null || fields.isEmpty()) {
                collectStrings(root, null, null, "", selected);
                return selected.fields;
            }
            for (String pointer : fields) {
                if (pointer == null) {
                    continue;
                }
                if (pointer.isEmpty()) {
                    selected.add(new Field(this, "", null, null, true, null));
                    continue;
                }
                List<String> segments = new ArrayList<>();
                for (String segment : pointer.substring(1).split("/", -1)) {
                    segments.add(segment);
                }
                walk(root, null, null, segments, 0, pointer, selected, null);
            }
            return selected.fields;
        }

        private void walk(JsonNode node, JsonNode parent, Object key, List<String> segments, int index, String pointer, Selection out,
                          Embedded embedded)
                throws TooLargeException, UnparseableException {
            if (index == segments.size()) {
                out.add(new Field(this, pointer, parent, key, false, embedded));
                return;
            }
            if (node.isTextual()) {
                // The pointer goes on past a string. A tool whose schema declares an
                // object or array accepts that argument JSON-encoded as a string, and the
                // executor sends it decoded (ToolArgumentSchemaValidator), so the fields
                // inside are what is sent: they are screened, and a rewrite is written
                // back into the string. Stopping here selected nothing, and a guardrail
                // on /body/comment did not run at all for such a call.
                Embedded shared = decodedStrings.get(node);
                if (shared == null) {
                    JsonNode decoded = strictContainer(node.textValue());
                    if (decoded == null) {
                        String inside = stripped(node.textValue());
                        if (inside.startsWith("{") || inside.startsWith("[")) {
                            throw new UnparseableException();
                        }
                        if (out.patterns) {
                            out.add(new Field(this, pointer, parent, key, false, embedded));
                        }
                        return;
                    }
                    shared = new Embedded(parent, key, decoded, embedded, node);
                    decodedStrings.put(node, shared);
                }
                walk(shared.decoded, null, null, segments, index, pointer, out, shared);
                return;
            }
            String segment = segments.get(index);
            if (WILDCARD.equals(segment)) {
                if (node.isArray()) {
                    for (int i = 0; i < node.size(); i++) {
                        walk(node.get(i), node, i, segments, index + 1, pointer, out, embedded);
                    }
                } else if (node.isObject()) {
                    Iterator<Map.Entry<String, JsonNode>> members = node.fields();
                    while (members.hasNext()) {
                        Map.Entry<String, JsonNode> member = members.next();
                        walk(member.getValue(), node, member.getKey(), segments, index + 1, pointer, out, embedded);
                    }
                }
                return;
            }
            String name = segment.replace("~1", "/").replace("~0", "~");
            if (node.isObject()) {
                JsonNode child = node.get(name);
                if (child != null) {
                    walk(child, node, name, segments, index + 1, pointer, out, embedded);
                }
            } else if (node.isArray() && isIndex(name)) {
                int i = Integer.parseInt(name);
                if (i < node.size()) {
                    walk(node.get(i), node, i, segments, index + 1, pointer, out, embedded);
                }
            }
        }

        private static boolean isIndex(String name) {
            if (name.isEmpty() || name.length() > 9 || (name.length() > 1 && name.charAt(0) == '0')) {
                return false;
            }
            for (int i = 0; i < name.length(); i++) {
                if (name.charAt(i) < '0' || name.charAt(i) > '9') {
                    return false;
                }
            }
            return true;
        }

        private void collectStrings(JsonNode node, JsonNode parent, Object key, String pointer, Selection out) throws TooLargeException {
            if (node.isTextual()) {
                out.add(new Field(this, pointer, parent, key, false, null));
            } else if (node.isArray()) {
                for (int i = 0; i < node.size(); i++) {
                    collectStrings(node.get(i), node, i, pointer + "/" + i, out);
                }
            } else if (node.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> members = node.fields();
                while (members.hasNext()) {
                    Map.Entry<String, JsonNode> member = members.next();
                    String escaped = member.getKey().replace("~", "~0").replace("/", "~1");
                    collectStrings(member.getValue(), node, member.getKey(), pointer + "/" + escaped, out);
                }
            }
        }

        /**
         * Starts the screening of this document by one entry whose guardrail matches
         * patterns.
         */
        public Screening screening(Visitor visitor) {
            return new Screening(this, visitor);
        }

        /**
         * Encodes the rewritten documents inside {@code within} (itself included), or
         * all of them when it is null, the innermost first: encoding one rewrites the
         * document around it.
         */
        private void flush(Embedded within) {
            int deepest = -1;
            for (Embedded document : dirty) {
                deepest = Math.max(deepest, document.depth);
            }
            for (int depth = deepest; depth >= 0; depth--) {
                // A copy: encoding takes one out and may add the one around it.
                for (Embedded document : List.copyOf(dirty)) {
                    if (document.depth == depth && (within == null || document.isIn(within))) {
                        document.encode(this);
                    }
                }
            }
        }

        private JsonNode node(JsonNode parent, Object key) {
            if (parent == null) {
                return root;
            }
            return key instanceof Integer i ? parent.get(i) : parent.get((String) key);
        }

        /** Stores {@code value} at {@code key} of {@code parent}, or as the root. */
        private void set(JsonNode parent, Object key, JsonNode value) {
            if (parent instanceof ObjectNode object) {
                object.set((String) key, value);
            } else if (parent instanceof ArrayNode array) {
                array.set((Integer) key, value);
            } else {
                // A bare string as the whole arguments: the document is that string.
                root = value;
            }
        }
    }

    /** The fields selected for one entry, within its bounds. */
    private static final class Selection {
        private final List<Field> fields = new ArrayList<>();
        private final boolean patterns;
        private int chars;

        Selection(boolean patterns) {
            this.patterns = patterns;
        }

        void add(Field field) throws TooLargeException {
            chars += field.text().length();
            if (fields.size() >= (patterns ? MAX_PATTERN_LEAVES : MAX_LEAVES) || chars > (patterns ? MAX_PATTERN_CHARS : MAX_CHARS)) {
                throw new TooLargeException();
            }
            fields.add(field);
        }
    }

    /**
     * The document a string holds when it is exactly one JSON object or array
     * without repeated names, which every parser reads alike; else {@code null}.
     */
    private static JsonNode strictContainer(String text) {
        String trimmed = text.strip();
        if (trimmed.isEmpty() || (trimmed.charAt(0) != '{' && trimmed.charAt(0) != '[')) {
            return null;
        }
        try {
            return STRICT.readTree(trimmed);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** {@code text} without the white space and byte order mark around it. */
    private static String stripped(String text) {
        String trimmed = text.strip();
        return !trimmed.isEmpty() && trimmed.charAt(0) == BYTE_ORDER_MARK ? trimmed.substring(1).strip() : trimmed;
    }

    /**
     * {@code text} with every JSON escape in it decoded, wherever it stands;
     * {@code null} when there is none. A backslash that starts no JSON escape
     * ({@code C:\\Users}) stays as it is.
     */
    static String unescaped(String text) {
        int next = text.indexOf('\\');
        if (next < 0) {
            return null;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        while (next >= 0 && next + 1 < text.length()) {
            int length = 2;
            int value = switch (text.charAt(next + 1)) {
                case '"' -> '"';
                case '\\' -> '\\';
                case '/' -> '/';
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> codeUnit(text, next + 2);
                default -> -1;
            };
            if (value >= 0) {
                length = text.charAt(next + 1) == 'u' ? 6 : 2;
                out.append(text, copied, next).append((char) value);
                copied = next + length;
            }
            next = text.indexOf('\\', next + (value >= 0 ? length : 1));
        }
        return copied == 0 ? null : out.append(text, copied, text.length()).toString();
    }

    /**
     * The JSON document {@code text} with the characters it writes as unicode
     * escapes written out (and {@code \/} as a slash), {@code null} when there is
     * nothing to change. Quotes, backslashes and control characters stay escaped
     * and white space stays as it is, so this is the same document, as somebody
     * would write it who hides nothing: a pattern for its text matches.
     */
    static String plainlyWritten(String text) {
        StringBuilder out = null;
        int copied = 0;
        for (int i = text.indexOf('\\'); i >= 0 && i + 1 < text.length();) {
            char kind = text.charAt(i + 1);
            int value = kind == '/' ? '/' : kind == 'u' ? codeUnit(text, i + 2) : -1;
            int end = i + (kind == 'u' && value >= 0 ? 6 : 2);
            String plain = value < 0 ? null : switch (value) {
                case '"' -> "\\\"";
                case '\\' -> "\\\\";
                case '\b' -> "\\b";
                case '\f' -> "\\f";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                default -> value < 0x20 ? null : String.valueOf((char) value);
            };
            if (plain != null) {
                out = out == null ? new StringBuilder(text.length()) : out;
                out.append(text, copied, i).append(plain);
                copied = end;
            }
            i = text.indexOf('\\', end);
        }
        return out == null ? null : out.append(text, copied, text.length()).toString();
    }

    /** The value of the four hex digits at {@code start}, or -1. */
    private static int codeUnit(String text, int start) {
        if (start + 4 > text.length()) {
            return -1;
        }
        int value = 0;
        for (int i = start; i < start + 4; i++) {
            char c = text.charAt(i);
            int digit = c < 0x80 ? Character.digit(c, 16) : -1;
            if (digit < 0) {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }

    /**
     * Whether an escape in {@code text} stands for, or touches, a letter: what one
     * more decoding could reveal. Quotes, slashes and mere runs of backslashes are
     * not worth refusing a call for.
     */
    private static boolean hidesLetters(String text) {
        for (int i = text.indexOf('\\'); i >= 0 && i + 1 < text.length(); i = text.indexOf('\\', i + 1)) {
            char c = text.charAt(i + 1);
            if ("bfnrt".indexOf(c) >= 0 || (c == 'u' && codeUnit(text, i + 2) >= 0)) {
                return true;
            }
        }
        return false;
    }

    /** Every member name of a document, in order. */
    private static List<String> memberNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        if (node.isObject()) {
            node.fields().forEachRemaining(member -> {
                names.add(member.getKey());
                names.addAll(memberNames(member.getValue()));
            });
        } else if (node.isArray()) {
            node.forEach(element -> names.addAll(memberNames(element)));
        }
        return names;
    }

    /** Screens one text; false ends the screening (the call is refused). */
    @FunctionalInterface
    public interface Visitor {
        boolean visit(Field field);
    }

    /**
     * One entry's reading of a call as it will be sent: each selected field, and
     * what the JSON inside it decodes to. A letter written as a unicode escape is
     * hidden from a pattern, but not from whoever decodes the document.
     * <ul>
     * <li><b>A string that is one JSON document</b>: its string values and member
     * names first, then the string itself, as it then reads. In this order a
     * rewrite changes a value inside the document, not the document's text, and the
     * string is only found again by a pattern that matches JSON syntax. Such a
     * pattern also gets the string with its unicode escapes written out,
     * read-only.</li>
     * <li><b>Other text with JSON in it</b> (a repeated name, text after the
     * document, a JSON string literal): the string itself, then every string and
     * name a parser meets, then the text with the escapes in it decoded, both
     * read-only.</li>
     * <li><b>An object or array</b>: its JSON, then the strings and names in
     * it.</li>
     * </ul>
     * Member names are read-only: a finding on one cannot be rewritten, because a
     * renamed member is a different request.
     */
    public static final class Screening {
        private final Document document;
        private final Visitor visitor;
        private final Set<String> names = new HashSet<>();
        private final long deadline = System.nanoTime() + MAX_DECODED_MS * 1_000_000;
        private int texts;
        private int chars;
        private boolean stopped;
        private boolean exhausted;
        private boolean incomplete;

        private Screening(Document document, Visitor visitor) {
            this.document = document;
            this.visitor = visitor;
        }

        /** Whether a bound kept part of the decoded text from being screened. */
        public boolean incomplete() {
            return incomplete;
        }

        /** Screens a selected field. False when the visitor ended the screening. */
        public boolean screen(Field field) {
            if (System.nanoTime() - deadline > 0) {
                incomplete = true;
                return !stopped;
            }
            JsonNode node = field.node();
            if (node != null && node.isTextual()) {
                Embedded inside = document.decodedStrings.get(node);
                if (inside != null) {
                    document.flush(inside);
                }
                field.reread();
                string(field, 0);
            } else {
                document.flush(null);
                field.reread();
                field.keepsNames = true;
                if (show(field)) {
                    JsonNode current = field.node();
                    if (current != null) {
                        children(current, field.parent, field.key, field.embedded, field.pointer, 0);
                    }
                }
            }
            return !stopped;
        }

        /**
         * Screens the member names of the objects in the arguments, for an entry that
         * screens every string. Of the top-level names only those the tool does not
         * declare: a declared one is the tool's own vocabulary, not content.
         *
         * @param declared
         *            the parameter names the tool's specification declares
         */
        public boolean screenMemberNames(Set<String> declared) {
            nativeNames(document.root, null, null, declared);
            return !stopped;
        }

        private void nativeNames(JsonNode node, JsonNode parent, Object key, Set<String> declared) {
            if (node.isObject()) {
                for (String name : namesOf(node)) {
                    if (node != document.root || !declared.contains(name)) {
                        name(name, ALL_STRING_FIELDS, parent, key);
                    }
                    if (done()) {
                        return;
                    }
                    nativeNames(node.get(name), node, name, declared);
                }
            } else if (node.isArray()) {
                for (int i = 0; i < node.size() && !done(); i++) {
                    nativeNames(node.get(i), node, i, declared);
                }
            }
        }

        private boolean done() {
            return stopped || exhausted;
        }

        private boolean show(Field field) {
            if (!stopped && !visitor.visit(field)) {
                stopped = true;
            }
            return !stopped;
        }

        /** Counts a decoded text; false, and nothing more is decoded, past a bound. */
        private boolean admit(String text) {
            if (done()) {
                return false;
            }
            texts++;
            chars += text.length();
            if (texts > MAX_DECODED_TEXTS || chars > MAX_DECODED_CHARS || System.nanoTime() - deadline > 0) {
                exhausted = true;
                incomplete = true;
                return false;
            }
            return true;
        }

        private void string(Field field, int depth) {
            JsonNode decoded = strictContainer(field.text());
            if (decoded == null) {
                if (show(field)) {
                    tokens(field.text(), field.pointer, field.holderParent(), field.holderKey(), depth);
                    views(field);
                }
                return;
            }
            if (depth >= MAX_DECODE_DEPTH) {
                tokens(field.text(), field.pointer, field.holderParent(), field.holderKey(), depth);
            } else {
                JsonNode node = field.node();
                Embedded shared = document.decodedStrings.get(node);
                if (shared == null) {
                    shared = new Embedded(field.parent, field.key, decoded, field.embedded, node);
                    document.decodedStrings.put(node, shared);
                }
                children(shared.decoded, null, null, shared, field.pointer, depth + 1);
            }
            if (!stopped) {
                Embedded inside = document.decodedStrings.get(field.node());
                if (inside != null && document.dirty.contains(inside)) {
                    inside.encode(document);
                }
                field.reread();
                field.keepsNames = true;
                if (show(field)) {
                    String plain = plainlyWritten(field.text());
                    if (plain != null && admit(plain)) {
                        show(new Field(document, field.pointer, plain, field.holderParent(), field.holderKey()));
                    }
                }
            }
        }

        /** The strings and names in {@code node}, which sits at {@code key}. */
        private void children(JsonNode node, JsonNode parent, Object key, Embedded embedded, String pointer, int depth) {
            if (node.isTextual()) {
                Field field = new Field(document, pointer, parent, key, false, embedded);
                if (admit(field.text())) {
                    string(field, depth);
                }
            } else if (node.isArray()) {
                for (int i = 0; i < node.size() && !done(); i++) {
                    children(node.get(i), node, i, embedded, pointer, depth);
                }
            } else if (node.isObject()) {
                for (String name : namesOf(node)) {
                    if (node != document.root) {
                        Embedded outermost = embedded == null ? null : embedded.outermost();
                        name(name, pointer, outermost == null ? parent : outermost.parent, outermost == null ? key : outermost.key);
                    }
                    if (done()) {
                        return;
                    }
                    children(node.get(name), node, name, embedded, pointer, depth);
                }
            }
        }

        private void name(String name, String pointer, JsonNode holderParent, Object holderKey) {
            if (names.add(name) && admit(name)) {
                show(new Field(document, pointer, name, holderParent, holderKey));
            }
        }

        /**
         * Every string and member name a parser meets in {@code text} before it gives
         * up: what follows is plain text, which was screened as such.
         */
        private void tokens(String text, String pointer, JsonNode holderParent, Object holderKey, int depth) {
            String trimmed = stripped(text);
            if (trimmed.isEmpty() || "{[\"".indexOf(trimmed.charAt(0)) < 0) {
                return;
            }
            try (JsonParser parser = TOKENS.createParser(trimmed)) {
                for (JsonToken token = parser.nextToken(); token != null && !done(); token = parser.nextToken()) {
                    boolean name = token == JsonToken.FIELD_NAME;
                    if (!name && token != JsonToken.VALUE_STRING) {
                        continue;
                    }
                    if (depth >= MAX_DECODE_DEPTH) {
                        incomplete = true;
                        return;
                    }
                    String decoded = parser.getText();
                    if (name) {
                        name(decoded, pointer, holderParent, holderKey);
                    } else if (admit(decoded) && show(new Field(document, pointer, decoded, holderParent, holderKey))) {
                        tokens(decoded, pointer, holderParent, holderKey, depth + 1);
                    }
                }
            } catch (StreamConstraintsException e) {
                // Nested or long beyond what is parsed: there may be more in it.
                incomplete = true;
            } catch (IOException e) {
                // Not JSON from here on, for this parser: see views.
            }
        }

        /**
         * Text that is not one JSON document may still be read as one by a receiver
         * whose parser takes what this one refuses ({@code NaN}, a comment, text in
         * front). So no parser is asked: the text is screened again with every escape
         * in it decoded, up to {@link #MAX_DECODE_DEPTH} times, as documents may be
         * nested.
         */
        private void views(Field field) {
            String current = field.text();
            for (int level = 0; !done(); level++) {
                String next = unescaped(current);
                if (next == null) {
                    return;
                }
                if (level == MAX_DECODE_DEPTH) {
                    incomplete |= hidesLetters(current);
                    return;
                }
                if (!admit(next) || !show(new Field(document, field.pointer, next, field.holderParent(), field.holderKey()))) {
                    return;
                }
                current = next;
            }
        }

        private static List<String> namesOf(JsonNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            return names;
        }
    }

    /**
     * A JSON-encoded string a pointer went into: where the string is
     * ({@code parent} and {@code key}, in the outer document or an outer embedded
     * one) and what it decoded to.
     */
    private static final class Embedded {
        private final JsonNode parent;
        private final Object key;
        private final JsonNode decoded;
        private final Embedded outer;
        /** How many encoded strings this one is inside of. */
        private final int depth;
        /** The string node this tree was decoded from, or last encoded into. */
        private JsonNode encoded;

        Embedded(JsonNode parent, Object key, JsonNode decoded, Embedded outer, JsonNode encoded) {
            this.parent = parent;
            this.key = key;
            this.decoded = decoded;
            this.outer = outer;
            this.depth = outer == null ? 0 : outer.depth + 1;
            this.encoded = encoded;
        }

        /** The encoded string of the arguments themselves this one is inside of. */
        Embedded outermost() {
            return outer == null ? this : outer.outermost();
        }

        boolean isIn(Embedded other) {
            return this == other || (outer != null && outer.isIn(other));
        }

        /**
         * Whether this tree is still what the arguments say: false when the string it
         * came from, or one around that, was replaced since (a pointer to the string
         * itself was rewritten).
         */
        boolean isSent(Document document) {
            return document.node(parent, key) == encoded && (outer == null || outer.isSent(document));
        }

        /**
         * Encodes the decoded document again, into the string it came from. That string
         * may sit inside an outer decoded document, which is then to be encoded too.
         */
        void encode(Document document) {
            document.dirty.remove(this);
            if (!isSent(document)) {
                return;
            }
            try {
                JsonNode next = TextNode.valueOf(MAPPER.writeValueAsString(decoded));
                document.set(parent, key, next);
                document.decodedStrings.remove(encoded);
                document.decodedStrings.put(next, this);
                encoded = next;
            } catch (JsonProcessingException e) {
                // A tree Jackson built itself always serializes.
                throw new IllegalStateException("tool-call arguments could not be serialized", e);
            }
            if (outer != null) {
                document.dirty.add(outer);
            }
        }
    }

    /**
     * One selected field: its text and the means to rewrite it. Its pointer is the
     * configured one (wildcards kept) when the field was selected by a pointer, and
     * the concrete one when every string was selected — that one names keys the
     * model wrote, so it is never recorded or shown.
     */
    public static final class Field {
        private final Document document;
        private final String pointer;
        private final JsonNode parent;
        private final Object key;
        private final boolean wholeDocument;
        private final Embedded embedded;
        /** The document's generation when this field was selected. */
        private final int generation;
        private String text;
        /** The document's edit count when {@link #text} was read. */
        private int editsAtText;
        /**
         * A member name, or a string of text that is not one document: {@code parent}
         * and {@code key} are then the value of the arguments it is part of.
         */
        private final boolean readOnly;
        /** A rewrite must leave the JSON this text is valid, its names unchanged. */
        private boolean keepsNames;

        private Field(Document document, String pointer, JsonNode parent, Object key, boolean wholeDocument, Embedded embedded) {
            this.document = document;
            this.pointer = pointer;
            this.parent = parent;
            this.key = key;
            this.wholeDocument = wholeDocument;
            this.embedded = embedded;
            this.generation = document.generation;
            this.readOnly = false;
        }

        /** A text that cannot be rewritten, found in the value at the holder. */
        private Field(Document document, String pointer, String text, JsonNode holderParent, Object holderKey) {
            this.document = document;
            this.pointer = pointer;
            this.parent = holderParent;
            this.key = holderKey;
            this.wholeDocument = false;
            this.embedded = null;
            this.generation = document.generation;
            this.readOnly = true;
            this.text = text;
        }

        private JsonNode node() {
            return wholeDocument ? document.root : document.node(parent, key);
        }

        private void reread() {
            if (!readOnly) {
                text = null;
            }
        }

        /** Where the value of the arguments that holds this field is. */
        private JsonNode holderParent() {
            return embedded == null ? parent : embedded.outermost().parent;
        }

        private Object holderKey() {
            return embedded == null ? key : embedded.outermost().key;
        }

        /**
         * For a call that is refused and whose finding {@link #replace} could not take
         * out: replaces the whole value it was found in, so that the transcript does
         * not keep it. Only for a text read by a {@link Screening} that a rewrite does
         * not fit (a member name, a change that would break the JSON around it).
         */
        public void withhold() {
            if (document.generation != generation || !(readOnly || keepsNames)) {
                return;
            }
            if (wholeDocument || (holderParent() == null && document.root.isObject())) {
                document.root = MAPPER.createObjectNode();
                document.generation++;
            } else {
                document.set(holderParent(), holderKey(), TextNode.valueOf(WITHHELD));
            }
            document.changed = true;
            document.edits++;
        }

        /**
         * The pointer this field was selected by; see the class comment.
         */
        public String pointer() {
            return pointer;
        }

        /**
         * The text a guardrail screens: a string's value, any other value (and the
         * whole document) as JSON.
         */
        public String text() {
            if (text == null) {
                editsAtText = document.edits;
                JsonNode node = node();
                if (node == null) {
                    text = "";
                } else if (node.isTextual()) {
                    text = node.textValue();
                } else {
                    try {
                        text = MAPPER.writeValueAsString(node);
                    } catch (JsonProcessingException e) {
                        text = "";
                    }
                }
            }
            return text;
        }

        /**
         * Replaces this field's value with {@code replacement}. Only a string field can
         * take a text, and the whole document only a text that is itself JSON; any
         * other rewrite cannot be applied and returns false, so the caller fails safe.
         */
        public boolean replace(String replacement) {
            if (replacement == null) {
                return false;
            }
            if (document.generation != generation) {
                // The whole document was replaced after this field was selected: it
                // points into a tree that is no longer sent.
                return false;
            }
            if (replacement.equals(text())) {
                return true;
            }
            if (readOnly || (keepsNames && !sameNames(text, replacement))) {
                return false;
            }
            if (wholeDocument) {
                if (document.edits != editsAtText) {
                    // Another field was rewritten after this text was read: replacing the
                    // document with a rewrite of the older text would undo that rewrite.
                    return false;
                }
                try {
                    JsonNode parsed = MAPPER.readTree(replacement);
                    if (parsed == null || parsed.isMissingNode()) {
                        return false;
                    }
                    document.root = parsed;
                    document.generation++;
                } catch (JsonProcessingException e) {
                    return false;
                }
            } else {
                Embedded inside = document.decodedStrings.get(document.node(parent, key));
                if (inside != null) {
                    document.flush(inside);
                }
                JsonNode current = document.node(parent, key);
                if (current == null || !current.isTextual() || !current.textValue().equals(text)) {
                    // Changed since it was read - the string an encoded field lives in,
                    // rewritten through another pointer: a rewrite of the old text would
                    // put back what that one removed.
                    return false;
                }
                // Inside a JSON-encoded argument what is sent is that string; if it was
                // replaced meanwhile, this rewrite cannot reach it.
                if (embedded != null && !embedded.isSent(document)) {
                    return false;
                }
                document.set(parent, key, TextNode.valueOf(replacement));
                if (embedded != null) {
                    document.dirty.add(embedded);
                }
            }
            text = replacement;
            document.changed = true;
            document.edits++;
            return true;
        }

        /** Whether both are one JSON document, with the same member names. */
        private static boolean sameNames(String before, String after) {
            JsonNode old = strictContainer(before);
            JsonNode rewritten = strictContainer(after);
            return old != null && rewritten != null && memberNames(old).equals(memberNames(rewritten));
        }
    }
}
