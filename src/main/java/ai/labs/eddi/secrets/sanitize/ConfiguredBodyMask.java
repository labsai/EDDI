/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The credential literals of a configured request body, found in the body
 * <em>as configured</em> and carried through its rendering.
 * <p>
 * A body is a template, and what a chat user types becomes part of the text it
 * renders to. Looking for the author's literals in that text was defeated again
 * and again: a quote makes it unparseable, a repeated key hides the first
 * value. Here the literals are marked before rendering, in text no user
 * touches, so nothing typed can move, repeat or unmark them.
 * <p>
 * The template is rendered <b>once</b>, marked ({@link #template}). The request
 * is sent with the marks taken out ({@link #sent}), and everything recorded or
 * shown has the marked stretches replaced ({@link #shown}). Two renders could
 * differ ({@code {uuidUtils:generateUUID()}}), and the record would not be of
 * the request that was sent.
 * <ul>
 * <li>A text value keeps its content, between two marks. A template in it
 * renders as always, and the whole value is hidden, as the configuration read
 * hides it. A value that is only references and templates is no literal; it has
 * marks of its own, because an approver is shown what the call takes from its
 * arguments ({@link #shownToApprover}).</li>
 * <li>A bare number or boolean is replaced by a number that stands for it, so
 * that a marked JSON body is still JSON ({@code ToolArgumentBodyEscaper.Guard}
 * parses it).</li>
 * </ul>
 * The marks are random per process and the same for every render of a body: the
 * compiled-template cache keeps working. They are not meant to leave the
 * executor ({@link #clean}), and one that did is worth nothing: a render with
 * more marks than the template holds got them from its data and is refused
 * ({@link #sent}).
 */
public final class ConfiguredBodyMask {

    private static final String PREFIX = "eddiMark";
    private static final String NONCE = new BigInteger(128, new SecureRandom()).setBit(128).toString();
    // A hyphen at both ends: it stands next to author text, and "{" in front of a
    // letter would begin a template expression.
    private static final String OPEN = mark('o');
    private static final String CLOSE = mark('c');
    private static final String RUNTIME_OPEN = mark('a');
    private static final String RUNTIME_CLOSE = mark('b');
    /** Followed by {@link #INDEX_DIGITS} digits. */
    private static final String NUMBER = "7" + new BigInteger(128, new SecureRandom()).setBit(128);
    private static final int INDEX_DIGITS = 6;

    /** A mark or a stand-in, or the beginning of one that a message cut off. */
    private static final Pattern REMAINS = Pattern.compile("-?" + PREFIX + "[0-9]*+[a-z]?+-?+|" + NUMBER.substring(0, 8) + "[0-9]*+");

    private static final String HIDDEN = SecretRedactionFilter.REDACTED;

    /** What Qute reads as an expression or section, or EDDI as a reference. */
    private static final Pattern EXPRESSION = Pattern.compile("\\$?\\{[A-Za-z_#/!][^{}]*+}");

    private final String template;
    private final List<String> numbers;
    private final boolean located;
    /** The marks in the template, each kind of text mark as often as its pair. */
    private final int literals;
    private final int runtimeValues;

    private ConfiguredBodyMask(String template, List<String> numbers, boolean located, int literals, int runtimeValues) {
        this.template = template;
        this.numbers = numbers;
        this.located = located;
        this.literals = literals;
        this.runtimeValues = runtimeValues;
    }

    private static String mark(char kind) {
        return "-" + PREFIX + NONCE + kind + "-";
    }

    /** For a configured body; {@code null} is a body without anything to mark. */
    public static ConfiguredBodyMask of(String body) {
        List<Value> values = body == null ? List.of() : configuredValues(body);
        if (values == null || body != null && isAnyInALoop(values, body)) {
            return new ConfiguredBodyMask(body, List.of(), false, 0, 0);
        }
        StringBuilder marked = new StringBuilder(body == null ? 0 : body.length() + 64);
        List<String> numbers = new ArrayList<>();
        int literals = 0;
        int runtimeValues = 0;
        boolean located = true;
        int copied = 0;
        for (Value value : values) {
            String text = body.substring(value.start(), value.end());
            if (!value.quoted() && text.indexOf('{') >= 0) {
                // {"pin": {properties.pin}}: no place for a mark in a JSON value.
                located = false;
                continue;
            }
            marked.append(body, copied, value.start());
            if (value.quoted()) {
                marked.append('"').append(value.literal() ? OPEN : RUNTIME_OPEN).append(text, 1, text.length() - 1)
                        .append(value.literal() ? CLOSE : RUNTIME_CLOSE).append('"');
                if (value.literal()) {
                    literals++;
                } else {
                    runtimeValues++;
                }
            } else {
                marked.append(standIn(numbers.size()));
                numbers.add(text);
            }
            copied = value.end();
        }
        return new ConfiguredBodyMask(body == null ? null : marked.append(body, copied, body.length()).toString(), numbers, located, literals,
                runtimeValues);
    }

    /**
     * The opening and closing tags of the sections that repeat their content: the
     * runtime engine has {@code if}, {@code with}, {@code let}/{@code set} and
     * {@code when}/{@code switch} besides, which render it once at most
     * ({@code RuntimeTemplateEngineFactory}).
     */
    private static final Pattern LOOP_TAG = Pattern.compile("\\{([#/])(?:for|each)(?![A-Za-z0-9_])");

    /**
     * Whether a loop may repeat one of the values. It would repeat the marks with
     * it, and {@link #sent} could not tell them from marks the data brought, so
     * such a body is not marked at all.
     * <p>
     * In doubt the loop counts as open: one closed by the short {@code {/}}, and
     * every one in a body with a comment or unparsed block, where a closing tag may
     * be text.
     */
    private static boolean isAnyInALoop(List<Value> values, String body) {
        boolean closingTagsCount = !body.contains("{!") && !body.contains("{|") && !body.contains("\\{");
        Matcher tags = LOOP_TAG.matcher(body);
        boolean more = tags.find();
        int open = 0;
        for (Value value : values) {
            while (more && tags.start() < value.start()) {
                if ("#".equals(tags.group(1))) {
                    open++;
                } else if (closingTagsCount && open > 0) {
                    open--;
                }
                more = tags.find();
            }
            if (open > 0) {
                return true;
            }
        }
        return false;
    }

    private static String standIn(int index) {
        return NUMBER + String.format("%0" + INDEX_DIGITS + "d", index);
    }

    /** The configured body, marked: what is rendered. */
    public String template() {
        return template;
    }

    /** Whether anything was marked. */
    public boolean holdsCredential() {
        return literals + runtimeValues + numbers.size() > 0;
    }

    /**
     * Whether the place of every value under a credential name is known and marked.
     * Not for a body that is no JSON even with its expressions read as values (a
     * section around a field, a form), nor for one with a bare expression as such a
     * value, or with such a value in a loop: its record is judged like an old one.
     */
    public boolean located() {
        return located;
    }

    /**
     * The rendered body as it is sent.
     *
     * @param what
     *            the call, for the message of a refusal
     * @throws IllegalArgumentException
     *             when it holds a mark more often than the template: something the
     *             call substituted brought it, to be replaced by a credential or
     *             taken for the end of one
     */
    public String sent(String rendered, String what) {
        if (rendered == null) {
            return null;
        }
        boolean foreign = count(rendered, OPEN) > literals || count(rendered, CLOSE) > literals || count(rendered, RUNTIME_OPEN) > runtimeValues
                || count(rendered, RUNTIME_CLOSE) > runtimeValues || count(rendered, NUMBER) > numbers.size();
        for (int i = 0; i < numbers.size() && !foreign; i++) {
            foreign = count(rendered, standIn(i)) > 1;
        }
        if (foreign) {
            throw new IllegalArgumentException(what + " was not sent: a value substituted into its request body contains text that EDDI reserves "
                    + "(docs/security.md, \"Nor in what is recorded about a call\").");
        }
        return replaceNumbers(withoutMarks(rendered), false);
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }

    /** The rendered body as it is recorded and logged. */
    public String shown(String rendered) {
        return rendered == null ? null : replaceNumbers(withoutMarks(hide(hide(rendered, OPEN, CLOSE), RUNTIME_OPEN, RUNTIME_CLOSE)), true);
    }

    /**
     * The rendered body as an approver sees it: without the configured literals,
     * but with what the call takes from its arguments.
     */
    public String shownToApprover(String rendered) {
        return rendered == null ? null : replaceNumbers(withoutMarks(hide(rendered, OPEN, CLOSE)), true);
    }

    /**
     * A section around a field can leave one mark of a pair: it goes all the same.
     */
    private static String withoutMarks(String text) {
        return text.replace(OPEN, "").replace(CLOSE, "").replace(RUNTIME_OPEN, "").replace(RUNTIME_CLOSE, "");
    }

    private String replaceNumbers(String text, boolean hide) {
        if (numbers.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        for (int at = text.indexOf(NUMBER); at >= 0; at = text.indexOf(NUMBER, copied)) {
            int end = Math.min(text.length(), at + NUMBER.length() + INDEX_DIGITS);
            String index = text.substring(at + NUMBER.length(), end);
            int number = DIGITS.matcher(index).matches() ? Integer.parseInt(index) : numbers.size();
            out.append(text, copied, at);
            // An index of no number is no stand-in of this body.
            out.append(hide || number >= numbers.size() ? "\"" + HIDDEN + "\"" : numbers.get(number));
            copied = end;
        }
        return out.append(text, copied, text.length()).toString();
    }

    private static final Pattern DIGITS = Pattern.compile("[0-9]{" + INDEX_DIGITS + "}");

    private static String hide(String text, String opening, String closing) {
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        for (int at = text.indexOf(opening); at >= 0; at = text.indexOf(opening, copied)) {
            int close = text.indexOf(closing, at);
            out.append(text, copied, at).append(HIDDEN);
            // A message may quote a marked template cut short: hidden to its end.
            copied = close < 0 ? text.length() : close + closing.length();
        }
        return out.append(text, copied, text.length()).toString();
    }

    /**
     * Any text that may quote a marked template, such as the message of a failed
     * render, with what was marked hidden and nothing of a mark left in it, also
     * where the message was cut inside one.
     */
    public static String clean(String text) {
        if (text == null || !REMAINS.matcher(text).find()) {
            return text;
        }
        return REMAINS.matcher(hide(hide(text, OPEN, CLOSE), RUNTIME_OPEN, RUNTIME_CLOSE)).replaceAll(HIDDEN);
    }

    /** A configured literal and the field (or the array) it stands under. */
    record Literal(String name, String value) {
    }

    /** The credential literals of a configured body, whatever their length. */
    static List<Literal> literalsOf(String body) {
        List<Value> values = configuredValues(body);
        return values == null
                ? List.of()
                : values.stream().filter(Value::literal).map(value -> new Literal(value.name(), value.text())).toList();
    }

    /**
     * A configured body with its credential literals replaced by {@code marker}, or
     * {@code null} when the places of its values cannot be told.
     */
    static String withoutLiterals(String body, String marker) {
        List<Value> values = configuredValues(body);
        return values == null ? null : replaced(body, values, marker);
    }

    private static String replaced(String json, List<Value> values, String marker) {
        StringBuilder out = new StringBuilder(json.length());
        int copied = 0;
        for (Value value : values) {
            if (value.literal()) {
                out.append(json, copied, value.start()).append('"').append(marker).append('"');
                copied = value.end();
            }
        }
        return out.append(json, copied, json.length()).toString();
    }

    /** {@link #credentialValues} of a body template, or {@code null}. */
    private static List<Value> configuredValues(String body) {
        // An expression in the place of a value ({"n": {properties.n}}) is no JSON; a
        // number of the same length is, and leaves every other position as it is.
        String json = EXPRESSION.matcher(body).replaceAll(expression -> "1".repeat(expression.group().length()));
        return ConfigSecretRedactor.isJsonBody(json) ? credentialValues(json, body) : null;
    }

    /**
     * {@code json}, a valid JSON object or array, with every credential value
     * replaced in its place: each one, also where a key repeats.
     */
    static String maskCredentialValues(String json) {
        return replaced(json, credentialValues(json, json), HIDDEN);
    }

    /**
     * One scalar under a credential name, its quotes included.
     *
     * @param literal
     *            whether the configuration read hides it; otherwise it is only
     *            references, templates and the words around them
     */
    private record Value(int start, int end, boolean quoted, String name, String text, boolean literal) {
    }

    private static final class Container {
        private final boolean object;
        /** The current field of an object; for an array, the name it sits under. */
        private String name;

        private Container(boolean object, String name) {
            this.object = object;
            this.name = name;
        }
    }

    /**
     * Every value under a credential name, by the rules of the configuration read.
     * One pass over a document that is known to be valid.
     *
     * @param original
     *            the text the values are judged in, position for position
     */
    private static List<Value> credentialValues(String json, String original) {
        List<Value> found = new ArrayList<>();
        Deque<Container> open = new ArrayDeque<>();
        int at = 0;
        while (at < json.length()) {
            char c = json.charAt(at);
            Container in = open.peek();
            if (c == '{' || c == '[') {
                open.push(new Container(c == '{', c == '{' || in == null ? null : in.name));
                at++;
            } else if (c == '}' || c == ']') {
                open.pop();
                at++;
            } else if (c == ',') {
                if (in.object) {
                    in.name = null;
                }
                at++;
            } else if (c == ':' || Character.isWhitespace(c)) {
                at++;
            } else {
                int end = c == '"' ? endOfString(json, at) : endOfBare(json, at);
                String text = c == '"' ? ConfigSecretRedactor.decoded(original.substring(at + 1, end - 1)) : original.substring(at, end);
                if (in.object && in.name == null) {
                    in.name = text;
                } else if ((c == '"' || !"null".equals(text)) && !text.isBlank() && ConfigSecretRedactor.isCredentialName(in.name)) {
                    found.add(new Value(at, end, c == '"', in.name, text, ConfigSecretRedactor.isMaskableCredential(in.name, text)));
                }
                at = end;
            }
        }
        return found;
    }

    private static int endOfString(String json, int quote) {
        int at = quote + 1;
        while (json.charAt(at) != '"') {
            at += json.charAt(at) == '\\' ? 2 : 1;
        }
        return at + 1;
    }

    private static int endOfBare(String json, int start) {
        int at = start;
        while (at < json.length() && ",:]}".indexOf(json.charAt(at)) < 0 && !Character.isWhitespace(json.charAt(at))) {
            at++;
        }
        return at;
    }
}
