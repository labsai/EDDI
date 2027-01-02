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
 * hides it.</li>
 * <li>A bare number or boolean is replaced by a number that stands for it, so
 * that a marked JSON body is still JSON ({@code ToolArgumentBodyEscaper.Guard}
 * parses it).</li>
 * </ul>
 * The marks are random per process, letters and digits only, and the same for
 * every render of a body: the compiled-template cache keeps working. They never
 * leave the executor: an exception that quotes a marked template is cleaned
 * with {@link #clean}.
 */
public final class ConfiguredBodyMask {

    private static final String NONCE = new BigInteger(128, new SecureRandom()).setBit(128).toString();
    private static final String OPEN = "eddiMark" + NONCE + "o";
    private static final String CLOSE = "eddiMark" + NONCE + "c";
    /** Followed by {@link #INDEX_DIGITS} digits. */
    private static final String NUMBER = "7" + new BigInteger(128, new SecureRandom()).setBit(128);
    private static final int INDEX_DIGITS = 6;

    private static final String HIDDEN = SecretRedactionFilter.REDACTED;

    /** What Qute reads as an expression or section, or EDDI as a reference. */
    private static final Pattern EXPRESSION = Pattern.compile("\\$?\\{[A-Za-z_#/!][^{}]*+}");

    private final String template;
    private final List<String> numbers;
    private final boolean located;
    private final boolean holdsCredential;

    private ConfiguredBodyMask(String template, List<String> numbers, boolean located, boolean holdsCredential) {
        this.holdsCredential = holdsCredential;
        this.template = template;
        this.numbers = numbers;
        this.located = located;
    }

    /** For a configured body; {@code null} is a body without anything to mark. */
    public static ConfiguredBodyMask of(String body) {
        if (body == null) {
            return new ConfiguredBodyMask(null, List.of(), true, false);
        }
        // An expression in the place of a value ({"n": {properties.n}}) is no JSON; a
        // number of the same length is, and leaves every other position as it is.
        Matcher expressions = EXPRESSION.matcher(body);
        String json = expressions.replaceAll(expression -> "1".repeat(expression.group().length()));
        if (!ConfigSecretRedactor.isJsonBody(json)) {
            return new ConfiguredBodyMask(body, List.of(), false, false);
        }
        StringBuilder marked = new StringBuilder(body.length() + 64);
        List<String> numbers = new ArrayList<>();
        int copied = 0;
        for (Value value : credentialValues(json, body)) {
            marked.append(body, copied, value.start());
            String text = body.substring(value.start(), value.end());
            if (value.quoted()) {
                marked.append('"').append(OPEN).append(text, 1, text.length() - 1).append(CLOSE).append('"');
            } else if (text.indexOf('{') >= 0) {
                return new ConfiguredBodyMask(body, List.of(), false, false); // a number with a template in it
            } else {
                marked.append(NUMBER).append(String.format("%0" + INDEX_DIGITS + "d", numbers.size()));
                numbers.add(text);
            }
            copied = value.end();
        }
        return new ConfiguredBodyMask(marked.append(body, copied, body.length()).toString(), numbers, true, copied > 0);
    }

    /** The configured body, marked: what is rendered. */
    public String template() {
        return template;
    }

    /** Whether anything was marked. */
    public boolean holdsCredential() {
        return holdsCredential;
    }

    /**
     * Whether the place of every value is known. Not for a body that is no JSON
     * even with its expressions read as values (a section around a field, a form):
     * nothing is marked in it, and its record is judged like an old one.
     */
    public boolean located() {
        return located;
    }

    /** The rendered body as it is sent. */
    public String sent(String rendered) {
        return rendered == null ? null : replaceNumbers(rendered.replace(OPEN, "").replace(CLOSE, ""), false);
    }

    /** The rendered body as it is recorded and shown. */
    public String shown(String rendered) {
        return rendered == null ? null : replaceNumbers(hideText(rendered), true);
    }

    private String replaceNumbers(String text, boolean hide) {
        if (numbers.isEmpty() && !hide) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        for (int at = text.indexOf(NUMBER); at >= 0; at = text.indexOf(NUMBER, copied)) {
            int end = Math.min(text.length(), at + NUMBER.length() + INDEX_DIGITS);
            out.append(text, copied, at);
            out.append(hide ? "\"" + HIDDEN + "\"" : numbers.get(Integer.parseInt(text.substring(at + NUMBER.length(), end))));
            copied = end;
        }
        return out.append(text, copied, text.length()).toString();
    }

    private static String hideText(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        for (int at = text.indexOf(OPEN); at >= 0; at = text.indexOf(OPEN, copied)) {
            int close = text.indexOf(CLOSE, at);
            out.append(text, copied, at).append(HIDDEN);
            // A message may quote a marked template cut short: hidden to its end.
            copied = close < 0 ? text.length() : close + CLOSE.length();
        }
        return out.append(text, copied, text.length()).toString();
    }

    /**
     * Any text that may quote a marked template, such as the message of a failed
     * render, with what was marked hidden and no mark left in it.
     */
    public static String clean(String text) {
        if (text == null || !text.contains("eddiMark") && !text.contains(NUMBER)) {
            return text;
        }
        return new ConfiguredBodyMask(null, List.of(), true, false).shown(text).replace(CLOSE, "");
    }

    /**
     * {@code json}, a valid JSON object or array, with every credential value
     * replaced in its place: each one, also where a key repeats.
     */
    static String maskCredentialValues(String json) {
        StringBuilder out = new StringBuilder(json.length());
        int copied = 0;
        for (Value value : credentialValues(json, json)) {
            out.append(json, copied, value.start()).append('"').append(HIDDEN).append('"');
            copied = value.end();
        }
        return out.append(json, copied, json.length()).toString();
    }

    /** One scalar of a document, its quotes included. */
    private record Value(int start, int end, boolean quoted) {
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
     * Where the credential values are, by the rule of the configuration read
     * ({@link ConfigSecretRedactor#isMaskableCredential}). One pass over a document
     * that is known to be valid.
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
                } else if ((c == '"' || !"null".equals(text)) && ConfigSecretRedactor.isMaskableCredential(in.name, text)) {
                    found.add(new Value(at, end, c == '"'));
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
