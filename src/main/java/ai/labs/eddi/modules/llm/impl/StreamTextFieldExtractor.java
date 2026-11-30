/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

/**
 * Pulls the decoded value of one top-level string field out of a JSON reply
 * while the reply is still arriving — the engine of the task setting
 * {@code streamTextField}.
 * <p>
 * Fed arbitrary chunks of the raw reply ({@link #feed}), it returns the part of
 * the field's decoded text that each chunk completes. It tracks the JSON
 * structure (depth, strings, escapes) so only a key of the <em>root</em> object
 * matches: the same name inside a nested object, or inside a string value, does
 * not. Escapes ({@code \" \\ \/ \b \f \n \r \t \}{@code uXXXX}, surrogate pairs
 * included) are decoded even when split across chunks, and a surrogate pair is
 * never split across two returned pieces. Once the value's closing quote
 * arrives the extractor is {@link #done()} and returns nothing more; a value
 * that is not a string ({@code null}, a number, an object) yields nothing at
 * all.
 * <p>
 * Before the root object: leading whitespace, a markdown fence
 * (<code>```json</code>) and prose are skipped — or, with
 * {@code passLeadingProse}, prose is returned as it is (a tool round's interim
 * commentary, which streams today) until a <code>{</code> or a fence starts the
 * JSON.
 * <p>
 * Pure and single-threaded: one instance per model call, guarded by its caller.
 * It never throws on malformed input; it simply finds nothing. The complete
 * reply still goes through {@link ModelOutputParser}, which decides what is
 * stored.
 */
final class StreamTextFieldExtractor {

    /** Longest key compared; a longer key cannot be the configured field. */
    private static final int MAX_KEY_CHARS = 256;

    private enum State {
        /** Before anything but whitespace (pass mode only). */
        START,
        /** Returning prose before the JSON (pass mode only). */
        PROSE,
        /** Skipping whatever precedes the root object. */
        BEFORE_ROOT,
        /** Inside the root object, outside the target value. */
        IN_ROOT,
        /** Inside the target string value: returning decoded text. */
        TARGET,
        /** Finished: the value ended, was not a string, or the root closed. */
        DONE
    }

    /** Where the root object's parser is, at depth 1. */
    private enum Slot {
        KEY_EXPECTED, IN_KEY, COLON_EXPECTED, VALUE_EXPECTED, IN_VALUE, AFTER_VALUE
    }

    private final String field;
    private State state;

    // structure tracking inside the root
    private int depth;
    private boolean inString;
    private boolean escape;
    private Slot slot = Slot.KEY_EXPECTED;
    private final StringBuilder key = new StringBuilder();
    private boolean keyEscape;
    private boolean keyTooLong;
    private boolean currentKeyMatches;

    // pass mode: a run of backticks held back until we know whether it opens a
    // fence
    private int heldTicks;

    // target decoding
    private boolean targetEscape;
    /** -1 outside a unicode escape, else how many hex digits were read. */
    private int unicodeDigits = -1;
    private int unicodeValue;
    /** A high surrogate held back until its partner (or the end) arrives. */
    private char pendingHigh;

    private boolean found;
    private boolean emitted;

    /**
     * @param field
     *            the top-level property whose string value is returned
     * @param passLeadingProse
     *            return text before the JSON instead of skipping it
     */
    StreamTextFieldExtractor(String field, boolean passLeadingProse) {
        this.field = field;
        this.state = passLeadingProse ? State.START : State.BEFORE_ROOT;
    }

    /** Whether the field's key was met at the top level of the root object. */
    boolean found() {
        return found;
    }

    /** Whether any decoded field text has been returned. */
    boolean emittedFieldText() {
        return emitted;
    }

    /** Whether the extractor will return nothing more. */
    boolean done() {
        return state == State.DONE;
    }

    /**
     * Feeds the next chunk of the raw reply.
     *
     * @return the text this chunk completes: decoded field text, or leading prose
     *         in pass mode; never null, empty when there is nothing to show yet
     */
    String feed(String chunk) {
        if (chunk == null || chunk.isEmpty() || state == State.DONE) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        if (pendingHigh != 0) {
            out.append(pendingHigh);
            pendingHigh = 0;
        }
        for (int i = 0; i < chunk.length() && state != State.DONE; i++) {
            char c = chunk.charAt(i);
            switch (state) {
                case START -> start(c, out);
                case PROSE -> prose(c, out);
                case BEFORE_ROOT -> {
                    if (c == '{') {
                        enterRoot();
                    }
                }
                case IN_ROOT -> inRoot(c);
                case TARGET -> target(c, out);
                default -> {
                }
            }
        }
        // Never end a returned piece on half a surrogate pair: hold it for the next
        // chunk (or drop it with the reply's end — a lone high surrogate is not text).
        if (state == State.TARGET && !out.isEmpty() && Character.isHighSurrogate(out.charAt(out.length() - 1))) {
            pendingHigh = out.charAt(out.length() - 1);
            out.setLength(out.length() - 1);
        }
        if (state == State.TARGET || (state == State.DONE && found)) {
            emitted |= !out.isEmpty();
        }
        return out.toString();
    }

    private void start(char c, StringBuilder out) {
        if (Character.isWhitespace(c)) {
            // undecided yet: leading whitespace is never shown
            return;
        }
        if (c == '{') {
            enterRoot();
        } else if (c == '`') {
            state = State.BEFORE_ROOT;
        } else {
            state = State.PROSE;
            out.append(c);
        }
    }

    private void prose(char c, StringBuilder out) {
        if (c == '`') {
            heldTicks++;
            if (heldTicks == 3) {
                heldTicks = 0;
                state = State.BEFORE_ROOT;
            }
            return;
        }
        if (heldTicks > 0) {
            out.append("`".repeat(heldTicks));
            heldTicks = 0;
        }
        if (c == '{') {
            enterRoot();
        } else {
            out.append(c);
        }
    }

    private void enterRoot() {
        state = State.IN_ROOT;
        depth = 1;
        slot = Slot.KEY_EXPECTED;
    }

    private void inRoot(char c) {
        if (depth > 1 || slot == Slot.IN_VALUE) {
            nested(c);
            return;
        }
        switch (slot) {
            case KEY_EXPECTED -> {
                if (c == '"') {
                    slot = Slot.IN_KEY;
                    key.setLength(0);
                    keyEscape = false;
                    keyTooLong = false;
                } else if (c == '}') {
                    state = State.DONE;
                }
            }
            case IN_KEY -> readKey(c);
            case COLON_EXPECTED -> {
                if (c == ':') {
                    slot = Slot.VALUE_EXPECTED;
                }
            }
            case VALUE_EXPECTED -> value(c);
            case AFTER_VALUE -> {
                if (c == ',') {
                    slot = Slot.KEY_EXPECTED;
                } else if (c == '}') {
                    state = State.DONE;
                }
            }
            default -> {
            }
        }
    }

    private void readKey(char c) {
        if (keyEscape) {
            keyEscape = false;
            appendKey(c == 'n' ? '\n' : c == 't' ? '\t' : c);
            return;
        }
        if (c == '\\') {
            keyEscape = true;
        } else if (c == '"') {
            currentKeyMatches = !keyTooLong && field.contentEquals(key);
            if (currentKeyMatches) {
                found = true;
            }
            slot = Slot.COLON_EXPECTED;
        } else {
            appendKey(c);
        }
    }

    private void appendKey(char c) {
        if (key.length() < MAX_KEY_CHARS) {
            key.append(c);
        } else {
            keyTooLong = true;
        }
    }

    private void value(char c) {
        if (Character.isWhitespace(c)) {
            return;
        }
        if (currentKeyMatches) {
            if (c == '"') {
                state = State.TARGET;
            } else {
                // null, a number, an object: not text — nothing will ever be returned
                state = State.DONE;
            }
            return;
        }
        if (c == '"') {
            slot = Slot.IN_VALUE;
            inString = true;
        } else if (c == '{' || c == '[') {
            slot = Slot.IN_VALUE;
            depth++;
        } else if (c == ',') {
            slot = Slot.KEY_EXPECTED;
        } else if (c == '}') {
            state = State.DONE;
        } else {
            // a scalar (number, true, false, null): skipped until , or }
            slot = Slot.IN_VALUE;
        }
    }

    /**
     * A value other than the target, at any depth: strings (with escapes) and
     * nesting are skipped until the value ends at depth 1.
     */
    private void nested(char c) {
        if (inString) {
            if (escape) {
                escape = false;
            } else if (c == '\\') {
                escape = true;
            } else if (c == '"') {
                inString = false;
                if (depth == 1) {
                    slot = Slot.AFTER_VALUE;
                }
            }
            return;
        }
        switch (c) {
            case '"' -> inString = true;
            case '{', '[' -> depth++;
            case '}', ']' -> {
                depth--;
                if (depth == 1) {
                    slot = Slot.AFTER_VALUE;
                } else if (depth < 1) {
                    state = State.DONE;
                }
            }
            case ',' -> {
                if (depth == 1) {
                    // the end of a scalar value
                    slot = Slot.KEY_EXPECTED;
                }
            }
            default -> {
            }
        }
    }

    private void target(char c, StringBuilder out) {
        if (unicodeDigits >= 0) {
            int digit = Character.digit(c, 16);
            if (digit < 0) {
                // not a unicode escape after all: keep what was there, leniently
                unicodeDigits = -1;
                target(c, out);
                return;
            }
            unicodeValue = unicodeValue * 16 + digit;
            if (++unicodeDigits == 4) {
                unicodeDigits = -1;
                out.append((char) unicodeValue);
            }
            return;
        }
        if (targetEscape) {
            targetEscape = false;
            switch (c) {
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    unicodeDigits = 0;
                    unicodeValue = 0;
                }
                default -> out.append(c); // \" \\ \/ and, leniently, anything else
            }
            return;
        }
        if (c == '\\') {
            targetEscape = true;
        } else if (c == '"') {
            state = State.DONE;
        } else {
            out.append(c);
        }
    }
}
