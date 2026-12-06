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
 * never split across two returned pieces; a lone surrogate is dropped. Once the
 * value's closing quote arrives the extractor is {@link #done()} and returns
 * nothing more; a value that is not a string ({@code null}, a number, an
 * object) yields nothing at all. An object that closes without the field does
 * not end the scan: a later object in the reply is searched too.
 * <p>
 * Before the root object: leading whitespace, a markdown fence
 * (<code>```json</code>) and prose are skipped — or, with
 * {@code passLeadingProse}, prose is returned as it is (a tool round's interim
 * commentary, which streams today) until a <code>{</code> or a fence starts the
 * JSON. Braces in such commentary that hold no quoted key are shown once they
 * close; an object with keys is never shown raw, and the whitespace after it
 * only in front of more prose ({@code {"x":1}\nok} shows {@code \nok}).
 * <p>
 * Outside the root object, a {@code [} opens an array that is skipped as one
 * unit until its brackets balance (strings inside it included), as
 * {@link ModelOutputParser} does: the parser never takes a root object from
 * inside a top-level array, and an array that never closes ends its search. So
 * {@code [{"answer":"x"}]} and {@code Here: [1, {"answer":"x"}]} return
 * nothing, while {@code [1] {"answer":"x"}} returns {@code x}. In pass mode a
 * bracket that holds no brace ({@code [1]}, {@code [note]}) is shown as prose
 * once it closes; one that holds a brace is never shown.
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
        /** Skipping a top-level array: it holds no root object. */
        IN_ARRAY,
        /** Inside the root object, outside the target value. */
        IN_ROOT,
        /** Inside the target string value: returning decoded text. */
        TARGET,
        /** Finished: the value ended, was not a string, or the root closed. */
        DONE
    }

    /** Where the root object's parser is, at depth 1. */
    private enum Slot {
        KEY_EXPECTED, IN_KEY, COLON_EXPECTED, VALUE_EXPECTED, IN_VALUE, SCALAR, AFTER_VALUE, SKIP
    }

    private final String field;
    private State state;

    // structure tracking inside the root
    private int depth;
    /**
     * The open brackets of the root object, innermost last (the root's own brace
     * first): a closer must match its opener, as in the parser's bracket scan.
     */
    private final StringBuilder rootOpeners = new StringBuilder();
    private boolean inString;
    private boolean escape;
    private Slot slot = Slot.KEY_EXPECTED;
    private final StringBuilder key = new StringBuilder();
    private boolean keyEscape;
    /** -1 outside a unicode escape in a key, else how many hex digits were read. */
    private int keyUnicodeDigits = -1;
    private int keyUnicodeValue;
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

    // a top-level array being skipped (IN_ARRAY)
    /** The open brackets of the array, innermost last. */
    private final StringBuilder arrayOpeners = new StringBuilder();
    private boolean arrayInString;
    private boolean arrayEscape;
    /** Whether the array holds a brace: then it is JSON, never shown as prose. */
    private boolean arrayHasBrace;
    /**
     * Whether the array began in prose (pass mode, outside a fence): only then may
     * it be shown as commentary, and scanning returns to prose after it.
     */
    private boolean arrayInProse;
    /**
     * Pass mode: the array's raw text, to show if it was prose. Null when not kept.
     */
    private StringBuilder arrayRaw;

    private boolean found;
    private boolean emitted;
    /** The decoded field text returned so far (prose excluded). */
    private final StringBuilder fieldText = new StringBuilder();

    /** Whether text before the JSON is returned (a tool round's commentary). */
    private final boolean passLeadingProse;
    /**
     * Pass mode: the raw text of the object being read, so braces in commentary
     * that turn out not to be JSON can be shown after all. Null when not kept.
     */
    private StringBuilder rootRaw;
    /**
     * Pass mode, after an object closed without the field: whitespace is held until
     * prose follows.
     */
    private boolean holdingWhitespace;
    private final StringBuilder heldWhitespace = new StringBuilder();
    /** Whether the object being read has a quoted key: then it is JSON. */
    private boolean rootHasKey;
    /**
     * Whether the root object began in prose (pass mode, outside a fence): only
     * then may braces that held no key be shown, and scanning returns to prose once
     * it closes. Inside a fence it returns to {@code BEFORE_ROOT}.
     */
    private boolean rootInProse;
    /**
     * The scalar value being read, kept only while it can still be {@code true},
     * {@code false} or {@code null}; a number is checked character by character in
     * {@link #numberState}, so a scalar of any length is checked in full.
     */
    private final StringBuilder scalar = new StringBuilder();
    private static final int MAX_LITERAL_CHARS = 5;
    /**
     * Where a JSON number stands: see {@link #nextNumberState}; -1 once it cannot
     * be one.
     */
    private int numberState;
    /** Longest brace text kept for re-showing as prose. */
    private static final int MAX_HELD_BRACE_CHARS = 2_000;

    /**
     * @param field
     *            the top-level property whose string value is returned
     * @param passLeadingProse
     *            return text before the JSON instead of skipping it
     */
    StreamTextFieldExtractor(String field, boolean passLeadingProse) {
        this.field = field;
        this.passLeadingProse = passLeadingProse;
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

    /**
     * The decoded field text returned so far — without the prose a pass-mode
     * extractor returned around it.
     */
    String fieldText() {
        return fieldText.toString();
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
        for (int i = 0; i < chunk.length() && state != State.DONE; i++) {
            char c = chunk.charAt(i);
            switch (state) {
                case START -> start(c, out);
                case PROSE -> prose(c, out);
                case BEFORE_ROOT -> {
                    if (c == '{') {
                        enterRoot();
                    } else if (c == '[') {
                        enterArray();
                    }
                }
                case IN_ARRAY -> inArray(c, out);
                case IN_ROOT -> {
                    if (rootRaw != null) {
                        rootRaw.append(c);
                        if (rootRaw.length() > MAX_HELD_BRACE_CHARS) {
                            rootRaw = null;
                        }
                    }
                    inRoot(c, out);
                }
                case TARGET -> target(c, out);
                default -> {
                }
            }
        }
        // A returned piece never ends on half a surrogate pair: emitChar holds a
        // high surrogate back until its partner arrives. Only emitChar sets
        // emitted: prose returned in pass mode is not field text.
        return out.toString();
    }

    private void start(char c, StringBuilder out) {
        if (Character.isWhitespace(c)) {
            // undecided yet: leading whitespace is never shown
            return;
        }
        if (c == '{') {
            enterRoot();
        } else if (c == '[') {
            enterArray();
        } else if (c == '`') {
            state = State.BEFORE_ROOT;
        } else {
            state = State.PROSE;
            out.append(c);
        }
    }

    private void prose(char c, StringBuilder out) {
        if (holdingWhitespace) {
            // After an object that closed without the field: the line break or blanks
            // that follow a JSON object are shown only in front of more prose, never on
            // their own and never before a fence or the next object.
            if (Character.isWhitespace(c)) {
                heldWhitespace.append(c);
                return;
            }
            holdingWhitespace = false;
            if (c != '`' && c != '{') {
                out.append(heldWhitespace);
            }
            heldWhitespace.setLength(0);
        }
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
        } else if (c == '[') {
            enterArray();
        } else {
            out.append(c);
        }
    }

    private void enterArray() {
        // inside a fence (or wherever prose is not passed) the array is JSON, never
        // commentary: it is skipped silently and scanning goes back to BEFORE_ROOT
        arrayInProse = passLeadingProse && state != State.BEFORE_ROOT;
        state = State.IN_ARRAY;
        arrayOpeners.setLength(0);
        arrayOpeners.append('[');
        arrayInString = false;
        arrayEscape = false;
        arrayHasBrace = false;
        arrayRaw = arrayInProse ? new StringBuilder("[") : null;
    }

    /**
     * One character of a top-level array, skipped until its brackets balance. An
     * array that never closes is skipped to the end, as the parser stops there too.
     */
    private void inArray(char c, StringBuilder out) {
        if (arrayRaw != null) {
            arrayRaw.append(c);
            if (arrayRaw.length() > MAX_HELD_BRACE_CHARS) {
                arrayRaw = null;
            }
        }
        if (arrayInString) {
            if (arrayEscape) {
                arrayEscape = false;
            } else if (c == '\\') {
                arrayEscape = true;
            } else if (c == '"') {
                arrayInString = false;
            }
            return;
        }
        switch (c) {
            case '"' -> arrayInString = true;
            case '{' -> {
                arrayHasBrace = true;
                arrayOpeners.append('{');
            }
            case '[' -> arrayOpeners.append('[');
            case '}', ']' -> {
                if (!closes(arrayOpeners, c)) {
                    mismatch();
                } else if (arrayOpeners.isEmpty()) {
                    arrayClosed(out);
                }
            }
            default -> {
            }
        }
    }

    /**
     * Pops the innermost opener when {@code closer} matches it, as the parser's
     * bracket scan does.
     *
     * @return false for a closer that does not match (or has no opener)
     */
    private static boolean closes(StringBuilder openers, char closer) {
        int last = openers.length() - 1;
        if (last < 0 || openers.charAt(last) != (closer == '}' ? '{' : '[')) {
            return false;
        }
        openers.setLength(last);
        return true;
    }

    /**
     * The array closed: scanning goes on after it, as the parser's does. In pass
     * mode a bracket without a brace was prose and is shown now; JSON is not, and
     * the whitespace after it is held like the whitespace after an object.
     */
    private void arrayClosed(StringBuilder out) {
        if (arrayInProse) {
            if (!arrayHasBrace && arrayRaw != null) {
                out.append(arrayRaw);
            } else {
                holdingWhitespace = true;
            }
            state = State.PROSE;
        } else {
            state = State.BEFORE_ROOT;
        }
        arrayRaw = null;
    }

    private void enterRoot() {
        rootInProse = passLeadingProse && state != State.BEFORE_ROOT;
        state = State.IN_ROOT;
        depth = 1;
        rootOpeners.setLength(0);
        rootOpeners.append('{');
        slot = Slot.KEY_EXPECTED;
        inString = false;
        escape = false;
        rootHasKey = false;
        rootRaw = rootInProse ? new StringBuilder("{") : null;
    }

    /**
     * The object being read closed without the field (once found, the value ends
     * the extraction instead). A model can write another object later — the parser
     * may take that one — so scanning goes on: in pass mode as prose, and braces
     * that held no quoted key (commentary such as "{the order}") are shown after
     * all; a real JSON object is never shown raw.
     */
    private void rootClosed(StringBuilder out) {
        if (found) {
            state = State.DONE;
            return;
        }
        if (rootInProse) {
            if (!rootHasKey && rootRaw != null) {
                out.append(rootRaw);
            }
            state = State.PROSE;
            holdingWhitespace = true;
        } else {
            state = State.BEFORE_ROOT;
        }
        rootRaw = null;
    }

    private void inRoot(char c, StringBuilder out) {
        if (slot == Slot.SKIP) {
            skip(c, out);
            return;
        }
        if (slot == Slot.SCALAR) {
            scalar(c, out);
            return;
        }
        if (depth > 1 || slot == Slot.IN_VALUE) {
            nested(c, out);
            return;
        }
        switch (slot) {
            case KEY_EXPECTED -> {
                if (c == '"') {
                    slot = Slot.IN_KEY;
                    rootHasKey = true;
                    key.setLength(0);
                    keyEscape = false;
                    keyUnicodeDigits = -1;
                    keyTooLong = false;
                } else if (c == '}') {
                    rootClosed(out);
                } else if (!Character.isWhitespace(c)) {
                    invalid(c, out);
                }
            }
            case IN_KEY -> readKey(c);
            case COLON_EXPECTED -> {
                if (c == ':') {
                    slot = Slot.VALUE_EXPECTED;
                } else if (!Character.isWhitespace(c)) {
                    invalid(c, out);
                }
            }
            case VALUE_EXPECTED -> value(c, out);
            case AFTER_VALUE -> {
                if (c == ',') {
                    slot = Slot.KEY_EXPECTED;
                } else if (c == '}') {
                    rootClosed(out);
                } else if (!Character.isWhitespace(c)) {
                    invalid(c, out);
                }
            }
            default -> {
            }
        }
    }

    /**
     * One character of a key. Escapes are decoded as in a value — unicode escapes
     * included, also when split across chunks — so the key is compared with the
     * field by its decoded name, as the parser reads it.
     */
    private void readKey(char c) {
        if (keyUnicodeDigits >= 0) {
            int digit = Character.digit(c, 16);
            if (digit < 0) {
                // not a unicode escape after all: keep what follows, leniently
                keyUnicodeDigits = -1;
                readKey(c);
                return;
            }
            keyUnicodeValue = keyUnicodeValue * 16 + digit;
            if (++keyUnicodeDigits == 4) {
                keyUnicodeDigits = -1;
                appendKey((char) keyUnicodeValue);
            }
            return;
        }
        if (keyEscape) {
            keyEscape = false;
            switch (c) {
                case 'b' -> appendKey('\b');
                case 'f' -> appendKey('\f');
                case 'n' -> appendKey('\n');
                case 'r' -> appendKey('\r');
                case 't' -> appendKey('\t');
                case 'u' -> {
                    keyUnicodeDigits = 0;
                    keyUnicodeValue = 0;
                }
                default -> appendKey(c); // \" \\ \/ and, leniently, anything else
            }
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

    private void value(char c, StringBuilder out) {
        if (Character.isWhitespace(c)) {
            return;
        }
        if (c == ',' || c == ':' || c == ']' || c == '}') {
            // no value at all: the object does not parse
            invalid(c, out);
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
            rootOpeners.append(c);
        } else {
            // a scalar (number, true, false, null): read to its end and checked
            slot = Slot.SCALAR;
            scalar.setLength(0);
            numberState = 0;
            scalar(c, out);
        }
    }

    /**
     * One character of a scalar value other than the target. Where it ends, it must
     * be a JSON number, {@code true}, {@code false} or {@code null}, else the
     * object does not parse ({@code {"x": true false, ...}}) and is skipped.
     */
    private void scalar(char c, StringBuilder out) {
        boolean ends = Character.isWhitespace(c) || c == ',' || c == '}';
        if (!ends) {
            if (c == '"' || c == '{' || c == '[' || c == ']' || c == ':') {
                invalid(c, out);
            } else {
                if (scalar.length() <= MAX_LITERAL_CHARS) {
                    scalar.append(c);
                }
                numberState = nextNumberState(numberState, c);
            }
            return;
        }
        if (!validScalar()) {
            invalid(c, out);
        } else if (c == ',') {
            slot = Slot.KEY_EXPECTED;
        } else if (c == '}') {
            rootClosed(out);
        } else {
            slot = Slot.AFTER_VALUE;
        }
    }

    private boolean validScalar() {
        String token = scalar.toString();
        return token.equals("true") || token.equals("false") || token.equals("null") || numberState == 2 || numberState == 3
                || numberState == 5 || numberState == 8;
    }

    /**
     * One step of the JSON number grammar
     * {@code -?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?}. States: 0 start, 1
     * after {@code -}, 2 a leading {@code 0}, 3 integer digits, 4 after {@code .},
     * 5 fraction digits, 6 after {@code e}, 7 after the exponent's sign, 8 exponent
     * digits; 2, 3, 5 and 8 end a number. -1: not a number.
     */
    private static int nextNumberState(int state, char c) {
        boolean digit = c >= '0' && c <= '9';
        return switch (state) {
            case 0 -> c == '-' ? 1 : c == '0' ? 2 : digit ? 3 : -1;
            case 1 -> c == '0' ? 2 : digit ? 3 : -1;
            case 2 -> c == '.' ? 4 : c == 'e' || c == 'E' ? 6 : -1;
            case 3 -> digit ? 3 : c == '.' ? 4 : c == 'e' || c == 'E' ? 6 : -1;
            case 4, 5 -> digit ? 5 : state == 5 && (c == 'e' || c == 'E') ? 6 : -1;
            case 6 -> c == '+' || c == '-' ? 7 : digit ? 8 : -1;
            case 7, 8 -> digit ? 8 : -1;
            default -> -1;
        };
    }

    /**
     * A closer that does not match its opener: the parser's bracket scan stops
     * there and takes no object from this point on, so neither does the extractor.
     */
    private void mismatch() {
        state = State.DONE;
    }

    /**
     * A character JSON does not allow where the root object expects a key, a colon,
     * a value, or a comma or brace ({@code {"answer" x : ...}}). A closer that does
     * not match is a {@link #mismatch}. Anything else leaves an object that does
     * not parse: the parser skips it as one balanced candidate and tries the next,
     * so the extractor takes no field from it and skips to its end. In pass mode
     * braces that held no key ({the order}) are still shown then.
     */
    private void invalid(char c, StringBuilder out) {
        // nothing of this object's field was shown yet: its value ends the scan
        found = false;
        currentKeyMatches = false;
        slot = Slot.SKIP;
        skip(c, out);
    }

    /**
     * The rest of a root object that cannot parse, skipped to its balanced end:
     * strings (with escapes) and brackets are tracked as in the parser's scan.
     */
    private void skip(char c, StringBuilder out) {
        if (inString) {
            if (escape) {
                escape = false;
            } else if (c == '\\') {
                escape = true;
            } else if (c == '"') {
                inString = false;
            }
            return;
        }
        switch (c) {
            case '"' -> {
                // a quoted string: JSON, not commentary, so never shown raw in pass mode
                inString = true;
                rootHasKey = true;
            }
            case '{', '[' -> rootOpeners.append(c);
            case '}', ']' -> {
                if (!closes(rootOpeners, c)) {
                    mismatch();
                } else if (rootOpeners.isEmpty()) {
                    rootClosed(out);
                }
            }
            default -> {
            }
        }
    }

    /**
     * A value other than the target, at any depth: strings (with escapes) and
     * nesting are skipped until the value ends at depth 1.
     */
    private void nested(char c, StringBuilder out) {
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
            case '{', '[' -> {
                depth++;
                rootOpeners.append(c);
            }
            case '}', ']' -> {
                if (!closes(rootOpeners, c)) {
                    mismatch();
                    return;
                }
                depth--;
                if (depth == 1) {
                    slot = Slot.AFTER_VALUE;
                } else if (depth < 1) {
                    rootClosed(out);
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
                // not a unicode escape: the parser rejects the reply, and keeps it raw
                unicodeDigits = -1;
                invalidEscape();
                return;
            }
            unicodeValue = unicodeValue * 16 + digit;
            if (++unicodeDigits == 4) {
                unicodeDigits = -1;
                emitChar((char) unicodeValue, out);
            }
            return;
        }
        if (targetEscape) {
            targetEscape = false;
            switch (c) {
                case 'b' -> emitChar('\b', out);
                case 'f' -> emitChar('\f', out);
                case 'n' -> emitChar('\n', out);
                case 'r' -> emitChar('\r', out);
                case 't' -> emitChar('\t', out);
                case 'u' -> {
                    unicodeDigits = 0;
                    unicodeValue = 0;
                }
                // \" \\ \/, and \' which the parser repairs before it parses
                case '"', '\\', '/', '\'' -> emitChar(c, out);
                default -> invalidEscape();
            }
            return;
        }
        if (c == '\\') {
            targetEscape = true;
        } else if (c == '"') {
            // the value ends: a high surrogate still waiting for its partner is dropped
            pendingHigh = 0;
            state = State.DONE;
        } else {
            emitChar(c, out);
        }
    }

    /**
     * An escape JSON does not have ({@code \\e}, {@code \\u} without four hex
     * digits): the parser cannot take this object, so nothing more is shown from
     * it. What was shown stays only if the reply is kept raw, where it is part of
     * the text; a field the parser takes from elsewhere replaces it.
     */
    private void invalidEscape() {
        pendingHigh = 0;
        state = State.DONE;
    }

    /**
     * One decoded character of the value. A high surrogate is held until the next
     * character shows whether it completes a pair; a lone surrogate (high or low)
     * is dropped — it is not text, and sent alone it would not encode.
     */
    private void emitChar(char c, StringBuilder out) {
        boolean paired = false;
        if (pendingHigh != 0) {
            if (Character.isLowSurrogate(c)) {
                out.append(pendingHigh);
                fieldText.append(pendingHigh);
                paired = true;
            }
            pendingHigh = 0;
        }
        if (Character.isHighSurrogate(c)) {
            pendingHigh = c;
        } else if (!Character.isLowSurrogate(c) || paired) {
            out.append(c);
            fieldText.append(c);
            emitted = true;
        }
    }
}
