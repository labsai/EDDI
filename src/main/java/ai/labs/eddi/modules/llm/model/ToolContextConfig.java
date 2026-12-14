/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import java.util.List;

/**
 * Cross-turn tool context: what an LLM task's model is told, in later turns,
 * about the tool calls it made in earlier ones.
 * <p>
 * The history the model sees replays only each turn's user input and reply
 * text. The tool calls of a turn, their arguments and their results are stored
 * on the step ({@code langchain:trace:<type>:<taskId>}) but never reach the
 * model again, so an id it created or read one turn earlier is gone the next —
 * an agent then reports a record it just created as "not found". With this
 * configuration the task adds a bounded, deterministic digest of those stored
 * traces to its system message, next to the rolling summary: no extra model
 * call, no new storage, the same bytes for the same conversation.
 * <p>
 * <b>Shape: opt-in by absence.</b> A {@code null} {@code toolContext} is off,
 * and the prompt is byte-identical to a task without the field. A present
 * object is on unless {@link #enabled} is {@code false}; every other field is a
 * default, not a switch: an omitted one takes the value documented on it.
 * Values below a field's minimum are refused at save time; values above its
 * maximum are clamped at run time.
 *
 * <pre>
 * "toolContext": {
 *   "maxTurns": 6, "maxTokens": 1500,
 *   "exclude": ["discover_tools"], "argumentsOnly": [],
 *   "pin": ["http.post:*", "http.put:*", "http.patch:*", "http.delete:*"], "maxPinned": 20,
 *   "includeFailed": true,
 *   "result": { "maxChars": 600, "maxArrayItems": 20, "maxStringChars": 80, "maxDepth": 4,
 *               "itemFields": ["id", "_id", "*Id", "name", "title", "*Count", "total*"],
 *               "dropFields": ["*Url*", "image*", "description", "headers"] }
 * }
 * </pre>
 *
 * Tool patterns ({@link #exclude}, {@link #argumentsOnly}, {@link #pin}) use
 * the {@code toolApprovals} grammar: {@code *} is the only wildcard, and a
 * pattern matches a call's tool name, its {@code source:name} form
 * ({@code mcp:read_*}) or, for an httpcall tool, its endpoint
 * ({@code http.post:/api/items}).
 *
 * @since 6.8.0
 */
public class ToolContextConfig {

    public static final int DEFAULT_MAX_TURNS = 6;
    public static final int MAX_MAX_TURNS = 50;
    public static final int DEFAULT_MAX_TOKENS = 1500;
    public static final int MIN_MAX_TOKENS = 100;
    public static final int MAX_MAX_TOKENS = 20_000;
    public static final int DEFAULT_MAX_PINNED = 20;
    public static final int MAX_MAX_PINNED = 200;
    /** Most patterns one of the pattern lists may hold. */
    public static final int MAX_PATTERNS = 100;

    /** The tools left out unless {@link #exclude} says otherwise. */
    public static final List<String> DEFAULT_EXCLUDE = List.of("discover_tools");

    /** Mutations: the calls whose ids matter longest. */
    public static final List<String> DEFAULT_PIN = List.of("http.post:*", "http.put:*", "http.patch:*", "http.delete:*");

    /** {@code false} turns a present block off; null or true is on. */
    private Boolean enabled;

    /**
     * Earlier turns whose calls are shown (default 6, at least 1, at most 50).
     * Pinned calls are kept beyond this window.
     */
    private Integer maxTurns;

    /**
     * Token budget of the block (default 1500, at least 100, at most 20000),
     * counted with the task's own token estimator. Pinned calls are packed first,
     * then the rest newest first. In token-aware windowing
     * ({@code maxContextTokens}) the block's tokens are taken from the history
     * budget.
     */
    private Integer maxTokens;

    /**
     * Tools whose calls are never shown. Null means {@link #DEFAULT_EXCLUDE}; an
     * empty list excludes nothing.
     */
    private List<String> exclude;

    /**
     * Tools whose calls are shown with arguments and outcome but without a result
     * digest. Null or empty: every shown call carries its result.
     */
    private List<String> argumentsOnly;

    /**
     * Calls kept beyond {@link #maxTurns}: the mutations whose ids matter longest.
     * Null means {@link #DEFAULT_PIN}; an empty list pins nothing.
     */
    private List<String> pin;

    /**
     * Most pinned calls kept, newest first (default 20, at most 200; 0 pins none).
     */
    private Integer maxPinned;

    /** Whether failed, refused and declined calls are shown (default true). */
    private Boolean includeFailed;

    /**
     * How a call's result is reduced. Null: every default of {@link ResultDigest}.
     */
    private ResultDigest result;

    /**
     * Whether a block is built: the object is present and {@link #enabled} is not
     * {@code false}.
     */
    public static boolean isOn(ToolContextConfig config) {
        return config != null && !Boolean.FALSE.equals(config.enabled);
    }

    public int resolvedMaxTurns() {
        return clamp(maxTurns, DEFAULT_MAX_TURNS, 1, MAX_MAX_TURNS);
    }

    public int resolvedMaxTokens() {
        return clamp(maxTokens, DEFAULT_MAX_TOKENS, MIN_MAX_TOKENS, MAX_MAX_TOKENS);
    }

    public int resolvedMaxPinned() {
        return clamp(maxPinned, DEFAULT_MAX_PINNED, 0, MAX_MAX_PINNED);
    }

    public List<String> resolvedExclude() {
        return exclude != null ? exclude : DEFAULT_EXCLUDE;
    }

    public List<String> resolvedArgumentsOnly() {
        return argumentsOnly != null ? argumentsOnly : List.of();
    }

    public List<String> resolvedPin() {
        return pin != null ? pin : DEFAULT_PIN;
    }

    public boolean resolvedIncludeFailed() {
        return !Boolean.FALSE.equals(includeFailed);
    }

    public ResultDigest resolvedResult() {
        return result != null ? result : new ResultDigest();
    }

    static int clamp(Integer value, int fallback, int min, int max) {
        if (value == null) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Integer getMaxTurns() {
        return maxTurns;
    }

    public void setMaxTurns(Integer maxTurns) {
        this.maxTurns = maxTurns;
    }

    public Integer getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(Integer maxTokens) {
        this.maxTokens = maxTokens;
    }

    public List<String> getExclude() {
        return exclude;
    }

    public void setExclude(List<String> exclude) {
        this.exclude = exclude;
    }

    public List<String> getArgumentsOnly() {
        return argumentsOnly;
    }

    public void setArgumentsOnly(List<String> argumentsOnly) {
        this.argumentsOnly = argumentsOnly;
    }

    public List<String> getPin() {
        return pin;
    }

    public void setPin(List<String> pin) {
        this.pin = pin;
    }

    public Integer getMaxPinned() {
        return maxPinned;
    }

    public void setMaxPinned(Integer maxPinned) {
        this.maxPinned = maxPinned;
    }

    public Boolean getIncludeFailed() {
        return includeFailed;
    }

    public void setIncludeFailed(Boolean includeFailed) {
        this.includeFailed = includeFailed;
    }

    public ResultDigest getResult() {
        return result;
    }

    public void setResult(ResultDigest result) {
        this.result = result;
    }

    /**
     * How one result is reduced to a few hundred characters. A JSON result keeps
     * its scalar fields; inside an array each item is projected to
     * {@link #itemFields}; strings, arrays and nesting are capped, each cut with an
     * explicit marker. A result that is not JSON is cut at its head. Every field is
     * a default.
     */
    public static class ResultDigest {

        public static final int DEFAULT_MAX_CHARS = 600;
        public static final int MIN_MAX_CHARS = 50;
        public static final int MAX_MAX_CHARS = 10_000;
        public static final int DEFAULT_MAX_ARRAY_ITEMS = 20;
        public static final int MAX_MAX_ARRAY_ITEMS = 200;
        public static final int DEFAULT_MAX_STRING_CHARS = 80;
        public static final int MIN_MAX_STRING_CHARS = 8;
        public static final int MAX_MAX_STRING_CHARS = 2_000;
        public static final int DEFAULT_MAX_DEPTH = 4;
        public static final int MAX_MAX_DEPTH = 10;
        /** Most field patterns one list may hold. */
        public static final int MAX_FIELD_PATTERNS = 50;

        public static final List<String> DEFAULT_ITEM_FIELDS = List.of("id", "_id", "*Id", "name", "title", "*Count", "total*");
        public static final List<String> DEFAULT_DROP_FIELDS = List.of("*Url*", "image*", "description", "headers");

        /** Longest digest of one result (default 600, at least 50, at most 10000). */
        private Integer maxChars;

        /** Items kept per array (default 20, at least 1, at most 200). */
        private Integer maxArrayItems;

        /** Longest kept string value (default 80, at least 8, at most 2000). */
        private Integer maxStringChars;

        /** Deepest nesting kept (default 4, at least 1, at most 10). */
        private Integer maxDepth;

        /**
         * Field-name globs kept on an array item. Null means
         * {@link #DEFAULT_ITEM_FIELDS}.
         */
        private List<String> itemFields;

        /**
         * Field-name globs dropped everywhere. Null means {@link #DEFAULT_DROP_FIELDS}.
         */
        private List<String> dropFields;

        public int resolvedMaxChars() {
            return clamp(maxChars, DEFAULT_MAX_CHARS, MIN_MAX_CHARS, MAX_MAX_CHARS);
        }

        public int resolvedMaxArrayItems() {
            return clamp(maxArrayItems, DEFAULT_MAX_ARRAY_ITEMS, 1, MAX_MAX_ARRAY_ITEMS);
        }

        public int resolvedMaxStringChars() {
            return clamp(maxStringChars, DEFAULT_MAX_STRING_CHARS, MIN_MAX_STRING_CHARS, MAX_MAX_STRING_CHARS);
        }

        public int resolvedMaxDepth() {
            return clamp(maxDepth, DEFAULT_MAX_DEPTH, 1, MAX_MAX_DEPTH);
        }

        public List<String> resolvedItemFields() {
            return itemFields != null ? itemFields : DEFAULT_ITEM_FIELDS;
        }

        public List<String> resolvedDropFields() {
            return dropFields != null ? dropFields : DEFAULT_DROP_FIELDS;
        }

        public Integer getMaxChars() {
            return maxChars;
        }

        public void setMaxChars(Integer maxChars) {
            this.maxChars = maxChars;
        }

        public Integer getMaxArrayItems() {
            return maxArrayItems;
        }

        public void setMaxArrayItems(Integer maxArrayItems) {
            this.maxArrayItems = maxArrayItems;
        }

        public Integer getMaxStringChars() {
            return maxStringChars;
        }

        public void setMaxStringChars(Integer maxStringChars) {
            this.maxStringChars = maxStringChars;
        }

        public Integer getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(Integer maxDepth) {
            this.maxDepth = maxDepth;
        }

        public List<String> getItemFields() {
            return itemFields;
        }

        public void setItemFields(List<String> itemFields) {
            this.itemFields = itemFields;
        }

        public List<String> getDropFields() {
            return dropFields;
        }

        public void setDropFields(List<String> dropFields) {
            this.dropFields = dropFields;
        }
    }
}
