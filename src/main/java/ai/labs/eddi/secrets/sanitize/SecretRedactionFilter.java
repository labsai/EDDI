/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import ai.labs.eddi.secrets.model.SecretReference;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pre-compiled regex filter for redacting secrets from log messages. Applied in
 * the log capture pipeline ({@code LogRecordRedactor}) to prevent API keys and
 * tokens from appearing in logs, ring buffer, and database.
 */
public final class SecretRedactionFilter {

    /** The placeholder every redaction writes in place of secret material. */
    public static final String REDACTED = "<REDACTED>";

    /** Shared, thread-safe, and used only to answer "is this a JSON document". */
    private static final JsonFactory JSON = new JsonFactory();

    /**
     * Above this length a message is assumed to be a JSON carrier rather than
     * parsed to find out — the safe assumption, and it keeps an unbounded parse off
     * the logging path.
     */
    private static final int MAXIMUM_CARRIER_CHECK_LENGTH = 1 << 20;

    /**
     * Do not re-redact a value an earlier rule has already replaced.
     * <p>
     * Those rules say WHAT KIND of credential was found —
     * {@code sk-ant-<REDACTED>}, {@code Bearer <REDACTED>} — and an approver uses
     * that. Without this guard the name-based rules below strip the prefix straight
     * back off, which is what the rule they replace did to every named field.
     * <p>
     * The redacted form has to be the WHOLE value, which is why the caller supplies
     * the lookahead that ends it. Both looser readings leak:
     * <ul>
     * <li>"the marker appears anywhere in the value" skips
     * {@code "secret":"the key sk-ant-<REDACTED> is here"}, leaving the text around
     * the marker unredacted under a key that says it is a secret — and it hands
     * anyone who knows the marker a bypass via
     * {@code "password":"my<REDACTED>pass"};
     * <li>"the value begins with a redacted form" skips
     * {@code "apiKey":"sk-ant-<REDACTED>,SECRET-TAIL"}. Not hypothetical: the
     * {@code sk-ant-} rule's own class stops at a delimiter, so it produces exactly
     * that shape from {@code sk-ant-abcdefghijklmnopqrst,SECRET-TAIL} — and the
     * tail is real secret material.
     * </ul>
     * A value only PARTLY redacted is therefore taken over by the rules below and
     * replaced whole, which loses the {@code sk-ant-} hint. That is the intended
     * trade: the hint is worth having, and it is not worth a leak.
     * <p>
     * The optional prefix is the one non-possessive quantifier in this file — it
     * has to be free to try {@code sk-ant-}, then {@code sk-}, then nothing — and
     * it is bounded by three short literal alternatives, so it is no ReDoS surface.
     *
     * @param endOfValue
     *            zero-width lookahead matching where the calling rule's value ends
     */
    private static String notAlreadyRedacted(String endOfValue) {
        return "(?!(?:sk-ant-|sk-|Bearer\\s)?" + REDACTED + endOfValue + ")";
    }

    /**
     * Ordered list of redaction patterns. Each pattern has a compiled regex and a
     * replacement strategy.
     */
    // ADDING A PATTERN: every pattern a pass searches free text with is also listed
    // in PATTERNS (end of this class) and needs an anchor in ANCHORS. Without the
    // anchor the fast path in redact() skips it; SecretRedactionFilterFastPathTest
    // fails if a listed pattern matches a string the gate leaves closed.
    //
    // Quantifiers below are POSSESSIVE (++, *+, {n,}+) to eliminate ReDoS
    // backtracking. This is behavior-preserving here: every quantified class is
    // followed by a literal that is NOT a member of the class (a '.', '}', a quote,
    // or the string end), so a correct match never needs to give characters back —
    // the possessive form yields identical results while running in linear time on
    // adversarial inputs (e.g. long repetitions of "${vault:").
    //
    // The one exception is the optional prefix inside notAlreadyRedacted(),
    // documented there.
    //
    // Nothing here quantifies a GROUP. Java matches `(?:A|B){n,}` by recursion —
    // one stack frame per repetition — so a group quantifier over a value-length
    // run overflows the stack on input a user can send. An earlier draft of the
    // quoted-value rule did exactly that and died on a 200 000-character value
    // with no escapes in it at all. That rule is now a linear scan; see
    // redactQuotedValues.
    private static final List<RedactionRule> SHAPE_RULES = List.of(
            // Anthropic API keys: sk-ant-... — underscores INCLUDED. Real keys carry
            // them, and a class without '_' stopped matching at the first one: a full
            // key inside a gated tool call's arguments sailed through "redacted" and
            // rendered clear-text on the approval card. Ordered before the generic
            // sk- rule so the replacement keeps the sk-ant- prefix.
            new RedactionRule(Pattern.compile("(?<![A-Za-z0-9_])sk-ant-[a-zA-Z0-9_\\-]{20,}+"), "sk-ant-" + REDACTED),

            // OpenAI API keys: sk-... (at least 20 chars). Underscores and hyphens
            // included — sk-proj-... keys carry both. Both sk- rules start at a word
            // boundary: without one, "risk-assessment-workflow-handler" lost everything
            // after "ri" once these rules ran over prose (export, instance sync).
            new RedactionRule(Pattern.compile("(?<![A-Za-z0-9_])sk-[a-zA-Z0-9_\\-]{20,}+"), "sk-" + REDACTED),

            // Bearer tokens — JWTs AND opaque tokens. A single possessive character
            // class (no mandatory '.') so 'Bearer <opaque>' is redacted too, not only
            // dotted JWTs; min length 20 avoids redacting short benign words. The
            // scheme name is case-insensitive (RFC 9110), so 'bearer' and 'BEARER'
            // match too, from a word boundary like the sk- rules: "forbearer" is a
            // word, not a scheme. A word character that is the second half of an
            // escape (the 'n' of a serialized \n line break) does not count: the
            // canonical rule, which had no boundary, matched there, and serialized
            // text is most of what this filter sees. The replacement is always
            // 'Bearer ', the spelling notAlreadyRedacted() and FULLY_REDACTED_VALUE
            // recognise.
            new RedactionRule(Pattern.compile("(?i)(?<!(?<!\\\\)[A-Za-z0-9_])bearer\\s++[A-Za-z0-9\\-_.+/=]{20,}+"),
                    "Bearer " + REDACTED),

            // Provider key shapes the rules above did not know (L6 of the 2026-10-17
            // security review). Each is a fixed prefix followed by ONE possessive,
            // bounded-below character class, so each scans linearly; none of the
            // classes admits a quote, a backslash or a brace, so a match can never
            // run across a JSON string boundary or into a ${vault:…} reference. The
            // replacement is the bare marker: the shape-specific hints above are
            // what notAlreadyRedacted() recognises, and a new hint would need it to.
            //
            // Google API keys (Gemini, Maps): AIza + 35.
            new RedactionRule(Pattern.compile("AIza[0-9A-Za-z_\\-]{35,}+"), REDACTED),
            // xAI.
            new RedactionRule(Pattern.compile("xai-[A-Za-z0-9_\\-]{20,}+"), REDACTED),
            // Groq.
            new RedactionRule(Pattern.compile("gsk_[A-Za-z0-9]{20,}+"), REDACTED),
            // GitHub classic and fine-grained tokens.
            new RedactionRule(Pattern.compile("gh[pousr]_[A-Za-z0-9]{30,}+"), REDACTED),
            new RedactionRule(Pattern.compile("github_pat_[A-Za-z0-9_]{20,}+"), REDACTED),
            // Slack bot, user, app, refresh and config tokens.
            new RedactionRule(Pattern.compile("xox[baprse]-[A-Za-z0-9\\-]{10,}+"), REDACTED),
            // AWS access key ids: exactly 16 after the prefix, not inside a longer run.
            new RedactionRule(Pattern.compile("(?<![A-Z0-9])(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Z0-9])"), REDACTED),
            // A bare JWT (header.payload.signature) outside a Bearer header. Unlike the
            // rules above, this one can FAIL after consuming a long run (no second
            // dot), so the lookbehind admits a start only where a run begins: without
            // it "eyJ" repeated would be rescanned from every occurrence, which is
            // quadratic.
            new RedactionRule(Pattern.compile("(?<![A-Za-z0-9_\\-])eyJ[A-Za-z0-9_\\-]{8,}+\\.eyJ[A-Za-z0-9_\\-]{8,}+\\.[A-Za-z0-9_\\-]*+"),
                    REDACTED),
            // Authorization: Basic|Bearer|Token|Digest <credential>. The name-bound
            // rules below stop the value at the space after the scheme, which left
            // the credential itself legible.
            // No length floor: after an explicit scheme word the next token IS the
            // credential, and "Basic YTpi" (a:b) is as real as a long one — as is a
            // short opaque bearer token, which the bearer rule's floor lets through.
            new RedactionRule(
                    Pattern.compile("(?i)(authorization[\"']?+\\s*+[:=]\\s*+[\"']?+)(basic|bearer|token|digest)\\s++[A-Za-z0-9+/=._~\\-]++"),
                    "$1$2 " + REDACTED),
            // Azure API Management's subscription key header (api-key and x-api-key
            // are already matched by the name-bound rules below).
            new RedactionRule(Pattern.compile("(?i)(subscription-key[\"']?+\\s*+[:=]\\s*+[\"']?+)[^\\s,;\"'\\\\{}\\[\\]]{8,}+"),
                    "$1" + REDACTED));
    // The password of a database connection string is not a rule above: see
    // redactConnectionStringPasswords.

    /**
     * Rules applied after {@link #redactQuotedValues}, for values that are not a
     * quoted string. Each pattern is the key, separator and guards only — the value
     * behind it is found by {@link #redactUnquotedValues}, which explains why.
     */
    private static final List<RedactionRule> RULES = List.of(
            // A JSON value that carries no quotes of its own — a
            // number, or a bare literal. The marker is a string, so it is given the
            // key's own quote style (group 2 and 3, escaped or not) to keep the
            // document parseable: `{"token":12345678}` → `{"token":"<REDACTED>"}`.
            //
            // Group 2 is the key quote's ESCAPING and is mirrored onto the marker's
            // quotes, so it admits only a genuine escaping depth — none, one, three
            // or seven backslashes. Four backslashes in front of a quote are two
            // escaped backslashes of content plus a bare quote; mirroring those
            // onto the marker put content backslashes inside the new value, which a
            // second pass then read as unredacted and redacted again. A fuzzer found
            // that as an idempotency failure. A key quote with any other count is
            // not a JSON key at all, and the loose rule below still sees the value.
            new RedactionRule(Pattern.compile(
                    "(?i)(api[_-]?key|token|secret|password|authorization)((?:\\\\{7}|\\\\{3}|\\\\)?+)([\"'])(\\s*+:\\s*+)"
                            + "(?!\\\\*+[\"'])" + notAlreadyRedacted("(?=[\\s,;}{\\]\"']|$)")),
                    "$1$2$3$4$2$3" + REDACTED + "$2$3"),

            // Everything that is not JSON: query strings (?api_key=…), log lines
            // ("password: …"). No quotes to preserve, so the separator is put back
            // and the value replaced.
            //
            // The value is NOT allowed to open with a quote. Every quoted value has
            // already been decided by redactQuotedValues before this rule runs —
            // redacted (the guard sees the marker), exempt (the possessive vault
            // prefix and the guard see those), or under the floor — so an optional
            // opening quote here could only ever misread something else as one. A
            // fuzzer found the something else: a key NAMED `token:`, colon and all,
            // in valid JSON. `"token:":12378901` read as name `token`, separator
            // `:`, opening quote `"` — the key's CLOSING quote — and a value of
            // `:12378901`, and left a bare marker where the pair had been.
            new RedactionRule(Pattern.compile(
                    "(?i)(api[_-]?key|token|secret|password|authorization)((?:\\\\*+[\"'])?+\\s*+[=:]\\s*+)"
                            + notAlreadyRedacted("(?=['\"\\\\\\s,;}{\\]]|$)")),
                    "$1$2" + REDACTED));

    // A `${vault:...}` reference is DELIBERATELY NOT redacted. It is a pointer to
    // a secret — the correct, encouraged alternative to writing one down — and the
    // key NAME it carries is ordinary configuration an admin reads in the agent
    // document anyway. Masking it cost real information and bought nothing:
    //
    // - on an approval card it hid WHICH credential a request uses, which is
    // exactly what an approver needs to judge it ("is this agent about to use
    // the production key?");
    // - it made every correct, vault-referencing request display a `<REDACTED>`
    // marker, training approvers to read that marker as normal — and the marker
    // is precisely the signal the Manager uses to warn that a request embedded a
    // secret LITERAL. A control that fires on the safe case is a control people
    // learn to ignore.
    //
    // A resolved secret does not look like a vault reference (it is the raw value,
    // caught by the rules above), so nothing is weakened by leaving the pointer
    // legible.
    //
    // Every exemption for it is a WHOLE-REFERENCE match, never a prefix check. A
    // prefix check is a bypass — `${vault:key}SECRET-TAIL` is a secret wearing a
    // pointer as a hat — and AgentSetupService moved off the contains-style
    // isVaultReference for the same reason. shouldRedact() uses the repository's
    // canonical SecretReference pattern, and the two unquoted rules let their value
    // begin with a whole reference (see redactUnquotedValues) so that
    // reference-plus-tail is redacted as a whole while a bare reference still falls
    // short of the length floor and survives.

    /**
     * A credential named by its key, up to and including its value's opening quote.
     * <p>
     * Everything after that is found by {@link #redactQuotedValues} rather than by
     * the regex, so nothing here is quantified over a value-length run.
     * <p>
     * The backslash-tolerant quote groups are what see an ESCAPED JSON body
     * ({@code "apiKey\": \"…"}), which is what a tool call whose requestBody
     * argument is itself a JSON document looks like; without them the separator
     * never matches inside one. Group 2 — the backslashes in front of the value's
     * opening quote — is how deep that nesting goes, and the scan needs it.
     */
    private static final Pattern QUOTED_VALUE_START = Pattern.compile(
            "(?i)(api[_-]?key|token|secret|password|authorization)"
                    + "((?:\\\\*+[\"'])?+)\\s*+[=:]\\s*+(\\\\*+)([\"'])");

    /**
     * A separator, after optional whitespace — what follows a key's CLOSING quote.
     */
    private static final Pattern SEPARATOR_AHEAD = Pattern.compile("\\s*+[=:]");

    /**
     * Below this many characters a value is left legible — benign values, mostly.
     */
    private static final int MINIMUM_SECRET_LENGTH = 8;

    /**
     * Exactly what an earlier rule leaves behind when it redacted a WHOLE value.
     */
    private static final Pattern FULLY_REDACTED_VALUE = Pattern.compile(
            "(?:sk-ant-|sk-|Bearer\\s)?" + Pattern.quote(REDACTED));

    private SecretRedactionFilter() {
        // Utility class
    }

    /**
     * Replace the VALUE of every quoted credential field, keeping both quotes.
     * <p>
     * The rule this replaces matched the key's closing quote, the colon and the
     * value's opening quote and threw all three away, so {@code {"apiKey":"sk-…"}}
     * came back as {@code {"apiKey=<REDACTED>"}} — a bare string where a key/value
     * pair was, and not parseable JSON. Both readers of a redacted body then failed
     * silently on it: the Manager's approval diff fell back to comparing raw text
     * and reported the whole stored document as deleted, and its capability-grant
     * checks sit behind a {@code JSON.parse}, so a request that embedded a
     * credential AND granted dynamic agent creation warned about the credential
     * alone.
     * <p>
     * Written as a scan rather than a pattern because the value cannot safely be
     * expressed as one. It has to run to the closing quote (stopping at the first
     * delimiter left the tail of any secret containing one in the output), that
     * quote has to be the one that opened it (accepting either let an apostrophe
     * close a double-quoted value and publish the rest), and an escaped quote
     * inside the value must not end it. Every regex for that quantifies a GROUP,
     * and Java matches those by recursion — the draft that did overflowed the stack
     * on a 200 000-character value with no escapes in it at all. A scan has none of
     * that.
     * <p>
     * Where each value ends — its matching quote, a double quote for an apostrophe
     * value, or the end of a truncated input — is {@link #endOfValue}'s business.
     */
    private static String redactQuotedValues(String message) {
        Matcher matcher = QUOTED_VALUE_START.matcher(message);
        boolean freeApostropheValues = apostropheValuesMayContainDoubleQuotes(message);
        StringBuilder out = new StringBuilder(message.length());
        int copiedUpTo = 0;
        int searchFrom = 0;

        while (searchFrom <= message.length() && matcher.find(searchFrom)) {
            // The opening quote's DEPTH is its own escaping, not the raw count of
            // backslashes in front of it: four backslashes are two escaped
            // backslashes of content and a bare quote, depth zero — a fuzzer found
            // the raw count read as a nonsense depth five.
            int openingEscaping = escapingOf(matcher.group(3).length());
            char quote = matcher.group(4).charAt(0);
            int valueStart = matcher.end();

            if (isKeyNameEndingInASeparator(message, matcher.start(), matcher.group(2), valueStart)) {
                searchFrom = matcher.start() + 1;
                continue;
            }

            // Inside a JSON document an apostrophe value cannot cross the string
            // it sits in; outside one — a Python repr, a shell export — it is free
            // to contain double quotes. See apostropheValuesMayContainDoubleQuotes.
            boolean boundByDoubleQuote = quote == '\'' && !freeApostropheValues;
            int valueEnd = endOfValue(message, valueStart, quote, openingEscaping, boundByDoubleQuote);

            String value = message.substring(valueStart, valueEnd);
            if (isExempt(value)) {
                // A reference or an already-redacted form: a token, left whole.
                // Nothing inside it is a field, so resume after it — see isExempt.
                searchFrom = valueEnd;
                continue;
            }
            if (value.isBlank() || value.length() < MINIMUM_SECRET_LENGTH) {
                // Too short to be a secret, or blank. Whitespace is never a secret
                // and redacting it can only destroy structure — a fuzzer found the
                // shape that needs saying out loud: a JSON string ENDING in a
                // credential word, `"…token:"`, whose closing quote reads as a
                // value's opening quote and whose "value" is the whitespace after
                // it. isKeyNameEndingInASeparator cannot see that one — it looks
                // for a separator AHEAD of the quote and there is none — but a
                // blank value settles it whatever the shape around it.
                //
                // Either way the value is left legible — and its text is still live: a
                // credential field can START inside it. `SECRET:'SECRET:'<long>'`
                // reads first as a 7-character value of `SECRET:`, whose closing
                // apostrophe is the second field's opening one; resuming past that
                // close skipped the second field entirely, and a fuzzer caught a
                // second pass redacting what the first had missed. Resume just
                // inside the opening quote. Each untouched value is read at most
                // once more, so this stays linear.
                searchFrom = valueStart;
                continue;
            }
            out.append(message, copiedUpTo, valueStart).append(REDACTED);
            copiedUpTo = valueEnd;
            // Resume AT the value's end, not past the closing token: for an
            // apostrophe value that stopped at a double quote, that quote may be
            // the opening of the next field. Re-reading a closing token is harmless
            // — the pattern needs a credential name in front of a quote to match.
            searchFrom = valueEnd;
        }

        return copiedUpTo == 0
                ? message
                : out.append(message, copiedUpTo, message.length()).toString();
    }

    /**
     * How far back the key-name walk below will look. A JSON key is short; a longer
     * run of identifier characters in front of a credential word is not a key name,
     * and treating it as a real field (so its value IS redacted) is the safe
     * direction. The walk is already linear overall — each run is walked at most
     * once, because no credential name is a suffix of another — but a bound costs
     * nothing and needs no such argument.
     */
    private static final int MAXIMUM_KEY_NAME_PREFIX = 256;

    /**
     * Whether what {@link #QUOTED_VALUE_START} just matched is really a quoted JSON
     * key whose NAME ends in a separator — {@code "token:"} — rather than a
     * credential followed by a quoted value.
     * <p>
     * A fuzzer found the misread in valid JSON: {@code {"token:":12378901}} was
     * parsed as name {@code token}, separator {@code :} (the one inside the key
     * name), opening quote {@code "} (the key's CLOSING quote) and a value of
     * {@code :12378901} — and the redaction left a bare marker where the pair had
     * been. Three things are true of that shape together and of nothing legitimate:
     * the optional key-closing-quote group matched EMPTY (the separator came before
     * any quote), the name sits directly inside a quoted key (a quote precedes it
     * through identifier characters), and the supposed opening quote is followed by
     * a separator. A value that merely starts with a colon,
     * {@code "password": ":x"}, has a non-empty key-close group; a credential
     * embedded at the start of a string value, {@code "error":"password:\"x\""},
     * has no separator after its quote. Both still redact.
     * <p>
     * The value under such a key is not redacted by name — {@code token:} is not a
     * credential key any rule recognises — but the document stays JSON, which is
     * the promise.
     */
    private static boolean isKeyNameEndingInASeparator(String text, int nameStart, String keyClose, int valueStart) {
        if (!keyClose.isEmpty()) {
            return false;
        }
        int stopAt = Math.max(0, nameStart - MAXIMUM_KEY_NAME_PREFIX);
        int i = nameStart - 1;
        while (i >= stopAt && isIdentifierChar(text.charAt(i))) {
            i--;
        }
        boolean insideQuotedKey = i >= 0 && (text.charAt(i) == '"' || text.charAt(i) == '\'');
        return insideQuotedKey && SEPARATOR_AHEAD.matcher(text).region(valueStart, text.length()).lookingAt();
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    /**
     * Where a value ends — the index just past its last character, exclusive of the
     * closing token — for a value opened by {@code quote} at a given escaping
     * depth. Three outcomes, in priority order as the scan moves forward:
     * <ul>
     * <li><b>The matching quote at the same depth.</b> The depth is the opening
     * quote's own escaping (see {@link #escapingOf}): none for a plain document,
     * one for a JSON body carried inside a string field, three for one carried
     * inside THAT — each level of nesting escapes every backslash and quote once
     * more. A quote with {@code b} backslashes in front of it is the terminator
     * when {@code (b + 1) / (escaping + 1)} is a whole ODD number (at depth 0 an
     * even count of backslashes; at depth 1 one, five, nine, …); an escaped quote
     * INSIDE the value when that quotient is a whole EVEN number ({@code \"} at
     * depth 0, {@code \\\"} at depth 1), skipped whatever follows it; and a quote
     * from a SHALLOWER level when it does not divide — the enclosing string closed
     * before this value did, so the value ends here.
     * <li><b>For an apostrophe value in a JSON document, any double quote.</b> It
     * is text inside a double-quoted string and cannot cross that string's end; a
     * fuzzer showed one opening in one JSON string and closing in another at a
     * different nesting level, eating the brace between. In a message that is NOT a
     * JSON document — a Python repr, a shell export — an apostrophe value is free
     * to its matching apostrophe, so {@code {'password': 'pa"ss'}} is redacted
     * whole. Which applies is {@link #apostropheValuesMayContainDoubleQuotes}'s
     * answer, per message.
     * <li><b>End of input.</b> A value that never closes — a body cut short by the
     * preview cap — is redacted to the end. Everything after its opening quote IS
     * the secret, and a truncated body is exactly where a leak goes unnoticed.
     * </ul>
     * Deciding by escaping rather than by what FOLLOWS a quote is what closes three
     * leaks at once: an escaped quote followed by a comma
     * ({@code "ab\",cd-SECRET"}) no longer ends the value early; a free-text value
     * closes at its own quote rather than eating the rest of the line up to some
     * later one ({@code apiKey: "x" to host "y"}); and a pretty-printed nested body
     * closes at its {@code \"} even though what follows is {@code \r\n} rather than
     * a brace. Three further drafts qualified the apostrophe stop by what followed
     * the quote and a fuzzer broke each the same way: redaction changes what
     * follows a quote, so a bound that reads ahead lands elsewhere on a second
     * pass.
     * <p>
     * In every outcome the returned end excludes the closing token's own escaping,
     * read off THAT quote — not assumed equal to the opening's. A value opened
     * three backslashes deep can legitimately close on the enclosing string's bare
     * quote, and stripping three from in front of that turned a run of escaped
     * backslashes odd and the bare quote into an escaped one.
     */
    private static int endOfValue(String text, int from, char quote, int openingEscaping, boolean boundByDoubleQuote) {
        int depthUnit = openingEscaping + 1;
        int backslashes = 0;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == quote) {
                boolean sameDepth = (backslashes + 1) % depthUnit == 0;
                boolean escapedAtThisDepth = sameDepth && ((backslashes + 1) / depthUnit) % 2 == 0;
                if (!escapedAtThisDepth) {
                    return i - escapingOf(backslashes);
                }
            } else if (c == '"' && boundByDoubleQuote) {
                return i - escapingOf(backslashes);
            }
            backslashes = 0;
        }
        return text.length();
    }

    /**
     * Whether apostrophe-quoted values in this message may contain double quotes.
     * <p>
     * They may exactly when the message is not a JSON document — a Python repr, a
     * shell {@code export}, a bare log line. Then {@code {'password': 'pa"ss'}} is
     * redacted whole, which is what it must be: that is a carrier real logs hold
     * and the double quote is content.
     * <p>
     * Inside a JSON document they may not. JSON has no apostrophe quoting, so an
     * apostrophe value there is text inside a double-quoted string and cannot cross
     * that string's end; a fuzzer showed one opening in one string and closing in
     * another at a different nesting level, eating the brace between and leaving
     * the carrier unparseable — and the Manager's escalation checks skip a body
     * that does not parse, the failure this whole filter exists to prevent.
     * <p>
     * The decision is per MESSAGE, and JSON-ness is the discriminator precisely
     * because redaction preserves it: a JSON document redacts to a JSON document,
     * so a second pass decides the same way and the filter stays idempotent. A
     * per-POSITION decision — "is this apostrophe inside a double-quoted string" —
     * reads as more precise and is not stable: a free apostrophe value may CONTAIN
     * double quotes, redaction deletes them, and the next pass counts differently.
     * A fuzzer found that within seconds.
     * <p>
     * Cost is gated to nearly nothing on the logging path: a message with no
     * apostrophe cannot have an apostrophe value, and one that does not begin like
     * a JSON document needs no parse. Anything that would need one and is longer
     * than {@link #MAXIMUM_CARRIER_CHECK_LENGTH} is assumed to BE a carrier, which
     * is the safe default — bounding never tears a document, it only leaves an
     * embedded double quote in a Python-style secret.
     */
    private static boolean apostropheValuesMayContainDoubleQuotes(String message) {
        if (message.indexOf('\'') < 0) {
            return false;
        }
        String trimmed = message.stripLeading();
        if (trimmed.isEmpty()) {
            return true;
        }
        char first = trimmed.charAt(0);
        if (first != '{' && first != '[' && first != '"') {
            // Known not to be a JSON document without parsing anything, so the size
            // bound below does not apply: assuming a carrier here let an embedded
            // double quote end a long Python-style password early and publish the rest.
            return true;
        }
        if (message.length() > MAXIMUM_CARRIER_CHECK_LENGTH) {
            return false;
        }
        return !isJsonDocument(message);
    }

    /**
     * Whether the whole message is ONE JSON document — what {@code JSON.parse}
     * means by it, and so what the Manager means.
     * <p>
     * Exactly one root value, deliberately. Jackson's streaming parser accepts a
     * root value SEQUENCE, so simply reading to the end calls {@code {"a":1}"junk"
     * 222} a document; a fuzzer found that reading, and the trailing text is
     * precisely the not-a-carrier case this has to exclude.
     */
    private static boolean isJsonDocument(String message) {
        try (JsonParser parser = JSON.createParser(message)) {
            if (parser.nextToken() == null) {
                return false;
            }
            parser.skipChildren();
            return parser.nextToken() == null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * How many of the {@code b} backslashes in front of a quote are the quote's own
     * escaping, as opposed to escaped-backslash content before it.
     * <p>
     * A quote at depth {@code d} wears {@code 2^d - 1} backslashes of its own; each
     * escaped backslash of content in front of it adds {@code 2^d} more. So
     * {@code b + 1 = (content + 1) * 2^d}, and {@code 2^d} is the largest power of
     * two dividing {@code b + 1} — its lowest set bit. Zero for a bare quote or one
     * behind an even run, one for {@code \"} or {@code \\\\\"}, three for
     * {@code \\\"}, and so on.
     */
    private static int escapingOf(int backslashes) {
        return Integer.lowestOneBit(backslashes + 1) - 1;
    }

    /**
     * Whether a quoted value is, IN FULL, something that is not a secret and is
     * left exactly as it is: a vault reference, or a value an earlier rule has
     * already redacted.
     * <p>
     * Both exemptions ask that same question and both have to be whole-value
     * matches, because a prefix check is a bypass:
     * <ul>
     * <li>A {@code ${vault:…}} reference is a POINTER to a secret and stays legible
     * on purpose — see the note above. But {@code ${vault:key}SECRET-TAIL} is a
     * secret wearing a pointer as a hat, and {@code startsWith} would have waved it
     * through. {@link SecretReference#compiledPattern()} is the repository's
     * canonical whole-reference match, adopted for exactly this reason in
     * {@code AgentSetupService} over the contains-style {@code isVaultReference}.
     * <li>A value an earlier rule has ALREADY redacted is left alone so its
     * {@code sk-ant-} / {@code Bearer } prefix survives — but only when that rule
     * consumed the WHOLE value. {@code sk-ant-}'s own class stops at a delimiter,
     * so {@code sk-ant-<REDACTED>,SECRET-TAIL} is a half-finished job this has to
     * complete, losing the prefix. That is the right trade against publishing the
     * tail; treating a redacted PREFIX as a redacted value is how the tail got
     * published in the first place.
     * </ul>
     * An exempt value is a TOKEN, not live text: nothing inside a vault reference
     * is a credential field, so the search resumes after it — never inside it. A
     * fuzzer found what resuming inside does: a reference whose key name happened
     * to contain {@code token:'} had its interior redacted, closing brace and all,
     * and a second pass then saw no reference and redacted the rest.
     */
    private static boolean isExempt(String value) {
        return SecretReference.compiledPattern().matcher(value).matches()
                || FULLY_REDACTED_VALUE.matcher(value).matches();
    }

    /**
     * Only the rules that recognise a credential by its SHAPE alone (an {@code sk-}
     * key, a long bearer token, ...), never the name-bound rules
     * ({@code password: ...}, {@code token=...}). For text that is prose rather
     * than request material — a system prompt, an output text — where the
     * name-bound rules would rewrite ordinary sentences.
     */
    public static String redactCredentialShapes(String text) {
        if (text == null || text.isEmpty() || !containsAnchor(text)) {
            // Its passes are a subset of redact()'s, so the argument at ANCHORS
            // holds for them unchanged.
            return text;
        }
        return redactCredentialShapesFull(text);
    }

    /**
     * {@link #redactCredentialShapes} without the anchor pre-scan — the reference
     * the equivalence test compares the fast path against.
     */
    static String redactCredentialShapesFull(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (RedactionRule rule : SHAPE_RULES) {
            result = rule.pattern.matcher(result).replaceAll(rule.replacement);
        }
        return redactConnectionStringPasswords(result);
    }

    /**
     * {@code scheme://user:} of a database connection string — where the password
     * begins. The password is then walked by hand to the LAST {@code @} before the
     * authority ends: a raw {@code @} inside a password is malformed (it should be
     * percent-encoded), but a log line carries it anyway, and a pattern that
     * stopped at the first one left {@code tail:pw@host} legible. A greedy class
     * would find the last {@code @} too, but by backtracking — quadratic on a run
     * of {@code mongodb://u:} prefixes; the walk is one pass. No ceiling on either
     * run: a 257-character password is still a password.
     */
    private static final Pattern CONNECTION_STRING_PASSWORD = Pattern.compile(
            "(?i)(?:mongodb(?:\\+srv)?+|postgres(?:ql)?+|mysql|rediss?+|amqps?+)://[^:/@\\s\"'\\\\,{}\\[\\]]*+:");

    private static String redactConnectionStringPasswords(String text) {
        Matcher matcher = CONNECTION_STRING_PASSWORD.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        int from = 0;
        while (from <= text.length() && matcher.find(from)) {
            int start = matcher.end();
            int end = start;
            int lastAt = -1;
            while (end < text.length() && isAuthorityChar(text.charAt(end))) {
                if (text.charAt(end) == '@') {
                    lastAt = end;
                }
                end++;
            }
            if (lastAt >= 0) {
                // Everything up to the last '@' is the password; the host after it stays.
                out.append(text, copied, start).append(REDACTED);
                copied = lastAt;
            }
            // Resume right after this match's own prefix, not at the end of the walk: the
            // walk can run
            // through the scheme of the NEXT connection string in a comma-joined list (it
            // stops at the
            // '/' of its "://"), and a search starting beyond that scheme would never see
            // it, leaving
            // that string's password legible. The walk stops at the next "://", so this
            // stays linear.
            from = start;
        }
        if (copied == 0) {
            return text;
        }
        out.append(text, copied, text.length());
        return out.toString();
    }

    /**
     * A character the userinfo or host of a connection string may carry: anything
     * up to the path, whitespace, a quote, or a JSON delimiter — so a carrier's
     * closing quote, the next field, and a {@code ${vault:…}} reference (its brace)
     * all end the walk.
     * <p>
     * A comma does not: it is legal in a password, and a MongoDB host list is
     * comma-separated ({@code u:p@h1,h2}). Stopping there truncated a password with
     * a comma in it and left its tail legible. The next field of a JSON carrier is
     * still beyond the closing quote, and of a log line beyond whitespace.
     */
    private static boolean isAuthorityChar(char c) {
        return c != '/' && !Character.isWhitespace(c) && c != '"' && c != '\'' && c != '\\' && c != '{' && c != '}' && c != '['
                && c != ']';
    }

    /**
     * What at least one pass of {@link #redactFull} needs in order to match
     * anything: a literal, and for the credential WORDS also what must follow it.
     * {@link #redact} runs every pass when ANY anchor occurs, and returns its input
     * unchanged when none does.
     * <p>
     * Why that is exact and not an approximation: every pass returns its input
     * unchanged (an equal string) when its pattern finds no match, so when no pass
     * matches the original, each pass hands the next one the original again, and by
     * induction the pipeline is the identity. It is therefore enough that every
     * possible match of each pass, read on the ORIGINAL input, contains an anchor
     * occurrence — the literal at some position, with its follow condition true
     * just after it. Each follow condition below is implied by the pattern text
     * that follows the word in every pattern that uses it, so it can only open the
     * gate more often than a match would, never less. One line per pass:
     * <ul>
     * <li>{@code redactDigestCredentials} — {@code DIGEST_SCHEME}:
     * {@code authorization["']?+\s*+[:=]}, which satisfies
     * {@link Follow#SEPARATOR};
     * <li>{@code sk-ant-} and {@code sk-} rules — both contain {@code sk-};
     * <li>bearer rule — {@code bearer\s++[A-Za-z0-9\-_.+/=]{20,}+}:
     * {@link Follow#BEARER_VALUE};
     * <li>Google key — {@code AIza}; xAI — {@code xai-}; Groq — {@code gsk_};
     * <li>GitHub classic — {@code gh[pousr]_}, spelled out as its five literals;
     * GitHub fine-grained — {@code github_pat_};
     * <li>Slack — {@code xox}; AWS — {@code AKIA} or {@code ASIA}; bare JWT —
     * {@code eyJ};
     * <li>scheme rule — {@code authorization["']?+\s*+[:=]}, then the scheme word,
     * so {@code authorization} with {@link Follow#SEPARATOR} (its {@code basic},
     * {@code bearer} and {@code token} come after that and need no anchor of their
     * own);
     * <li>APIM rule — {@code subscription-key["']?+\s*+[:=]}:
     * {@link Follow#SEPARATOR};
     * <li>{@code redactConnectionStringPasswords} —
     * {@code (?:mongodb(?:\+srv)?+|postgres(?:ql)?+|mysql|rediss?+|amqps?+)://}:
     * the scheme word, then {@code ://} directly or after its optional suffix
     * ({@link Follow#SCHEME});
     * <li>{@code redactQuotedValues} — {@code QUOTED_VALUE_START}: the name
     * alternation {@code api[_-]?key|token|secret|password|authorization} (spelled
     * out as seven literals), then {@code (?:\\*+["'])?+\s*+[=:]} —
     * {@link Follow#SEPARATOR}. It computes nothing it returns before its first
     * match, and returns the message itself when there is none;
     * <li>first {@link #RULES} rule — the same names, then
     * {@code (?:\\{7}|\\{3}|\\)?+["']\s*+:} — {@link Follow#SEPARATOR};
     * <li>second {@link #RULES} rule — the same names, then
     * {@code (?:\\*+["'])?+\s*+[=:]} — {@link Follow#SEPARATOR};
     * <li>{@code redactCookieValues} — {@code COOKIE_HEADER}:
     * {@code (set-)?+cookie(?:\\*+["'])?+\s*+[:=]} — {@code cookie} with
     * {@link Follow#SEPARATOR} (the optional {@code set-} only precedes it);
     * <li>{@code redactBareBasicCredentials} — {@code BARE_BASIC}:
     * {@code basic\s++[A-Za-z0-9+/]{8,}+} — {@link Follow#BASIC_VALUE}.
     * </ul>
     * No other use of these words reaches free text: {@code CREDENTIAL_FIELD_NAME}
     * backs {@link #isCredentialFieldName} only, {@link #maskCredentialValue} scans
     * nothing, and the {@code Bearer\s} of {@code notAlreadyRedacted} and
     * {@code FULLY_REDACTED_VALUE} only ever narrows a match that already exists.
     * <p>
     * Whitespace is what {@code \s} means in these patterns, which compile without
     * {@code UNICODE_CHARACTER_CLASS}: space, tab, line feed, vertical tab, form
     * feed, carriage return — {@link #isRegexSpace}.
     * <p>
     * Case: the {@code (?i)} patterns compile without {@code UNICODE_CASE}, and
     * Java then folds ASCII letters only — no non-ASCII character (the Kelvin sign,
     * a dotted or dotless I, a long s) matches an ASCII letter. Their anchors are
     * written lower-case and compared with A–Z folded to a–z and nothing else
     * folded; {@code '_'} and {@code '-'} are compared as they are. The anchors of
     * patterns without {@code (?i)} are compared exactly. Folding more would only
     * open the gate more often, never miss.
     * <p>
     * Cost stays linear: a follow check reads a run of backslashes, quotes and
     * whitespace (which no anchor starts with, so the next anchor's own check
     * begins after it) or a bounded count of value characters (20 or 8).
     */
    private static final List<Anchor> ANCHORS = List.of(
            // case-insensitive: the (?i) patterns
            new Anchor("authorization", true, Follow.SEPARATOR),
            new Anchor("token", true, Follow.SEPARATOR),
            new Anchor("secret", true, Follow.SEPARATOR),
            new Anchor("password", true, Follow.SEPARATOR),
            new Anchor("apikey", true, Follow.SEPARATOR),
            new Anchor("api_key", true, Follow.SEPARATOR),
            new Anchor("api-key", true, Follow.SEPARATOR),
            new Anchor("bearer", true, Follow.BEARER_VALUE),
            new Anchor("basic", true, Follow.BASIC_VALUE),
            new Anchor("cookie", true, Follow.SEPARATOR),
            new Anchor("subscription-key", true, Follow.SEPARATOR),
            new Anchor("mongodb", true, Follow.SCHEME, "+srv"),
            new Anchor("postgres", true, Follow.SCHEME, "ql"),
            new Anchor("mysql", true, Follow.SCHEME, ""),
            new Anchor("redis", true, Follow.SCHEME, "s"),
            new Anchor("amqp", true, Follow.SCHEME, "s"),
            // case-sensitive: the shape rules without (?i)
            new Anchor("sk-", false),
            new Anchor("AIza", false),
            new Anchor("xai-", false),
            new Anchor("gsk_", false),
            new Anchor("ghp_", false),
            new Anchor("gho_", false),
            new Anchor("ghu_", false),
            new Anchor("ghs_", false),
            new Anchor("ghr_", false),
            new Anchor("github_pat_", false),
            new Anchor("xox", false),
            new Anchor("AKIA", false),
            new Anchor("ASIA", false),
            new Anchor("eyJ", false));

    /**
     * {@link #ANCHORS} indexed by the ASCII character an occurrence can start with:
     * a case-insensitive anchor under both cases of its first letter.
     */
    private static final Anchor[][] ANCHORS_BY_FIRST_CHAR = indexAnchors();

    private static Anchor[][] indexAnchors() {
        Anchor[][] index = new Anchor[128][0];
        for (Anchor anchor : ANCHORS) {
            char first = anchor.literal().charAt(0);
            add(index, first, anchor);
            if (anchor.ignoreCase() && first >= 'a' && first <= 'z') {
                add(index, (char) (first - ('a' - 'A')), anchor);
            }
        }
        return index;
    }

    private static void add(Anchor[][] index, char c, Anchor anchor) {
        Anchor[] old = index[c];
        Anchor[] grown = Arrays.copyOf(old, old.length + 1);
        grown[old.length] = anchor;
        index[c] = grown;
    }

    /**
     * Whether any of {@link #ANCHORS} occurs in the text. One forward pass that
     * allocates nothing: at each ASCII position only the anchors starting with that
     * character are compared, each at most its own (short, fixed) length.
     */
    static boolean containsAnchor(String text) {
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c >= 128) {
                continue;
            }
            for (Anchor anchor : ANCHORS_BY_FIRST_CHAR[c]) {
                if (anchor.occursAt(text, i)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What must follow an anchor's literal for any pass to be able to match. */
    private enum Follow {
        /** Nothing: the literal alone. */
        NONE,
        /**
         * Any backslashes, at most one quote, any whitespace, then {@code =} or
         * {@code :} — implied by {@code (?:\\*+["'])?+\s*+[=:]}, by
         * {@code (?:\\{7}|\\{3}|\\)?+["']\s*+:} and by {@code ["']?+\s*+[:=]}. The
         * quote is taken when present, as each of those possessive groups takes it.
         */
        SEPARATOR,
        /** {@code \s++} then 20 of {@code [A-Za-z0-9\-_.+/=]}. */
        BEARER_VALUE,
        /** {@code \s++} then 8 of {@code [A-Za-z0-9+/]}. */
        BASIC_VALUE,
        /** {@code ://}, directly or after the anchor's optional suffix. */
        SCHEME
    }

    private record Anchor(String literal, boolean ignoreCase, Follow follow, String suffix) {

        Anchor(String literal, boolean ignoreCase) {
            this(literal, ignoreCase, Follow.NONE, "");
        }

        Anchor(String literal, boolean ignoreCase, Follow follow) {
            this(literal, ignoreCase, follow, "");
        }

        /** The first character is already known to match. */
        boolean occursAt(String text, int at) {
            int length = literal.length();
            if (!regionMatches(text, at + 1, literal, 1, ignoreCase)) {
                return false;
            }
            int after = at + length;
            return switch (follow) {
                case NONE -> true;
                case SEPARATOR -> separatorFollows(text, after);
                case BEARER_VALUE -> valueFollows(text, after, 20, true);
                case BASIC_VALUE -> valueFollows(text, after, 8, false);
                case SCHEME -> regionMatches(text, after, "://", 0, false)
                        || (!suffix.isEmpty() && regionMatches(text, after, suffix, 0, true)
                                && regionMatches(text, after + suffix.length(), "://", 0, false));
            };
        }
    }

    /**
     * Whether {@code literal} from {@code from} on occurs at {@code at}; with
     * {@code ignoreCase} the text's A–Z are folded (the literal is lower-case).
     */
    private static boolean regionMatches(String text, int at, String literal, int from, boolean ignoreCase) {
        int count = literal.length() - from;
        if (at + count > text.length()) {
            return false;
        }
        for (int k = 0; k < count; k++) {
            char c = text.charAt(at + k);
            if (ignoreCase && c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            if (c != literal.charAt(from + k)) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@link Follow#SEPARATOR}: backslashes, an optional quote, whitespace, [=:].
     */
    private static boolean separatorFollows(String text, int at) {
        int length = text.length();
        int i = at;
        while (i < length && text.charAt(i) == '\\') {
            i++;
        }
        if (i < length && (text.charAt(i) == '"' || text.charAt(i) == '\'')) {
            i++;
        }
        while (i < length && isRegexSpace(text.charAt(i))) {
            i++;
        }
        return i < length && (text.charAt(i) == '=' || text.charAt(i) == ':');
    }

    /**
     * At least one whitespace, then {@code count} value characters: the bearer
     * class ({@code [A-Za-z0-9\-_.+/=]}) or the Basic class
     * ({@code [A-Za-z0-9+/]}).
     */
    private static boolean valueFollows(String text, int at, int count, boolean bearerClass) {
        int length = text.length();
        int i = at;
        while (i < length && isRegexSpace(text.charAt(i))) {
            i++;
        }
        if (i == at) {
            return false;
        }
        for (int k = 0; k < count; k++, i++) {
            if (i >= length) {
                return false;
            }
            char c = text.charAt(i);
            boolean base = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '/';
            if (!base && !(bearerClass && (c == '-' || c == '_' || c == '.' || c == '='))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Regex {@code \s} without {@code UNICODE_CHARACTER_CLASS}: space, tab, line
     * feed, vertical tab, form feed, carriage return.
     */
    static boolean isRegexSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
    }

    /**
     * Redact potential secret values from a log message.
     *
     * @param message
     *            the raw log message
     * @return the message with secrets replaced by {@code <REDACTED>}
     */
    public static String redact(String message) {
        if (message == null || message.isEmpty() || !containsAnchor(message)) {
            // No pass can match without one of its anchors: see ANCHORS.
            return message;
        }
        return redactFull(message);
    }

    /**
     * Every pass of {@link #redact}, without the anchor pre-scan. The slow path,
     * and the reference the equivalence test compares the fast path against.
     */
    static String redactFull(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }

        String result = redactDigestCredentials(message);
        for (RedactionRule rule : SHAPE_RULES) {
            result = rule.pattern.matcher(result).replaceAll(rule.replacement);
        }
        result = redactConnectionStringPasswords(result);
        result = redactQuotedValues(result);
        result = redactUnquotedValues(result);
        result = redactCookieValues(result);
        return redactBareBasicCredentials(result);
    }

    /** The {@link #RULES} pass of {@link #redact}, in order. */
    static String redactUnquotedValues(String text) {
        String result = text;
        for (RedactionRule rule : RULES) {
            result = redactUnquotedValues(rule, result);
        }
        return result;
    }

    /** Shortest unquoted value the {@link #RULES} redact. */
    private static final int UNQUOTED_VALUE_FLOOR = 8;

    /**
     * One of {@link #RULES}: every match of its key pattern whose value is long
     * enough is replaced, as {@code replaceAll} would.
     * <p>
     * The value is an optional whole vault reference followed by at least
     * {@link #UNQUOTED_VALUE_FLOOR} {@linkplain #isUnquotedValueChar value
     * characters}. The unquoted rules stop their value at <code>{</code>, which is
     * what keeps them off a reference — and is also a bypass:
     * <code>password: ${vault:key}SECRET</code> matched nothing, because the value
     * was one character long at the brace. Letting the value BEGIN with a reference
     * means reference-plus-tail is replaced as a whole, while a bare reference
     * still falls short of the floor and survives. A reference, once found, is
     * never given back to be re-read as value material.
     * <p>
     * That used to be the regex prefix
     * <code>(?:\$\{(?:vault|eddivault):[^}]*+\})?+</code>, which means the same —
     * and searched for the closing brace afresh at every key. A message of repeated
     * <code>token:${vault:</code> with no brace after them scanned the rest of the
     * message once per key: quadratic work on conversation text. Here the closing
     * brace is found by a forward-only search whose result is reused by every later
     * key it still lies ahead of, so the whole pass is linear.
     */
    private static String redactUnquotedValues(RedactionRule rule, String text) {
        Matcher key = rule.pattern().matcher(text);
        StringBuilder out = null;
        int copied = 0;
        int searchFrom = 0;
        // the next '}' at or after braceSearchedFrom, or -1 when there is none
        int braceSearchedFrom = -1;
        int braceAt = -1;
        while (searchFrom <= text.length() && key.find(searchFrom)) {
            int valueStart = key.end();
            int tailStart = valueStart;
            if (opensVaultReference(text, valueStart)) {
                if (braceSearchedFrom < 0 || valueStart < braceSearchedFrom || (braceAt >= 0 && braceAt < valueStart)) {
                    braceSearchedFrom = valueStart;
                    braceAt = text.indexOf('}', valueStart);
                }
                if (braceAt >= 0) {
                    tailStart = braceAt + 1;
                }
            }
            int tailEnd = tailStart;
            while (tailEnd < text.length() && isUnquotedValueChar(text.charAt(tailEnd))) {
                tailEnd++;
            }
            if (tailEnd - tailStart < UNQUOTED_VALUE_FLOOR) {
                searchFrom = key.start() + 1;
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length());
            }
            out.append(text, copied, key.start());
            appendReplacement(out, rule.replacement(), key);
            copied = tailEnd;
            searchFrom = tailEnd;
        }
        if (out == null) {
            return text;
        }
        return out.append(text, copied, text.length()).toString();
    }

    /**
     * Whether <code>${vault:</code> or <code>${eddivault:</code> starts at
     * {@code at}, case folded the way the rules' {@code (?i)} folds: ASCII only.
     */
    private static boolean opensVaultReference(String text, int at) {
        return startsWithAsciiIgnoreCase(text, at, "${vault:") || startsWithAsciiIgnoreCase(text, at, "${eddivault:");
    }

    private static boolean startsWithAsciiIgnoreCase(String text, int at, String prefix) {
        if (at + prefix.length() > text.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            char c = text.charAt(at + i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            if (c != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A character an unquoted value may carry: not regex {@code \s} (ASCII
     * whitespace), a quote, a backslash, or a separator or bracket that ends it.
     */
    private static boolean isUnquotedValueChar(char c) {
        return switch (c) {
            case ' ', '\t', '\n', '\u000B', '\f', '\r', ',', ';', '}', '{', ']', '"', '\'', '\\' -> false;
            default -> true;
        };
    }

    /** The rule's replacement with each {@code $n} expanded from the key match. */
    private static void appendReplacement(StringBuilder out, String replacement, Matcher key) {
        for (int i = 0; i < replacement.length(); i++) {
            char c = replacement.charAt(i);
            if (c == '$' && i + 1 < replacement.length() && Character.isDigit(replacement.charAt(i + 1))) {
                String group = key.group(replacement.charAt(++i) - '0');
                if (group != null) {
                    out.append(group);
                }
            } else {
                out.append(c);
            }
        }
    }

    /**
     * {@code Cookie:} or {@code Set-Cookie:} up to the start of its value — the
     * name, an optional (possibly backslash-escaped) quote, the separator, and an
     * optional opening quote. The value is then walked by hand in
     * {@link #redactCookieValues}. Possessive throughout, so a run of
     * {@code cookie:} prefixes stays linear.
     */
    private static final Pattern COOKIE_HEADER = Pattern
            .compile("(?i)(?<![A-Za-z0-9_])(set-)?+cookie(?:\\\\*+[\"'])?+\\s*+[:=]\\s*+(?:\\\\*+[\"'])?+");

    /**
     * {@code Set-Cookie} attributes: they describe the cookie, carry nothing
     * secret, and keeping them keeps the line useful.
     */
    private static final Set<String> COOKIE_ATTRIBUTES = Set.of("path", "domain", "expires", "max-age", "samesite", "priority",
            "partitioned", "secure", "httponly");

    /**
     * A {@code Cookie} or {@code Set-Cookie} header's values, with the cookie names
     * kept: {@code Cookie: sid=abc; theme=dark} becomes
     * {@code Cookie: sid=<REDACTED>; theme=<REDACTED>}. A session cookie is a
     * bearer credential, and the name-bound rules only catch the ones whose name
     * happens to say {@code token} or {@code secret}.
     * <p>
     * The value is a list of {@code name=value} pairs separated by {@code ;} or
     * {@code ,}; the walk ends at a quote, a backslash (an escaped carrier's
     * quote), a line break, or the first item that is not a pair, so prose after
     * the header is left alone. A value already {@link #REDACTED} is kept as it is,
     * which is what makes a second pass a no-op.
     */
    private static String redactCookieValues(String text) {
        Matcher matcher = COOKIE_HEADER.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        int length = text.length();
        int resumeAt;
        do {
            int pos = matcher.end();
            // Attributes (Path, Expires, ...) belong to Set-Cookie only: in a Cookie
            // request header "Path" is a cookie's name and its value is a credential.
            boolean setCookie = matcher.group(1) != null;
            // The first name=value pair of a Set-Cookie is the cookie itself, whatever its
            // name:
            // "Set-Cookie: Path=<secret>" sets a cookie called Path. Only the pairs after
            // it are attributes.
            boolean firstPair = true;
            while (pos < length) {
                int nameStart = pos;
                while (nameStart < length && (text.charAt(nameStart) == ' ' || text.charAt(nameStart) == '\t')) {
                    nameStart++;
                }
                int nameEnd = nameStart;
                while (nameEnd < length && isCookieNameChar(text.charAt(nameEnd))) {
                    nameEnd++;
                }
                String name = text.substring(nameStart, nameEnd).toLowerCase(Locale.ROOT);
                if (nameEnd == nameStart || nameEnd >= length || text.charAt(nameEnd) != '=') {
                    // A bare flag (Secure; HttpOnly) is stepped over whichever header the walk
                    // was matched as, so a pair after it is still reached; anything else that is
                    // not a pair ends the header.
                    if (COOKIE_ATTRIBUTES.contains(name) && nameEnd < length
                            && (text.charAt(nameEnd) == ';' || text.charAt(nameEnd) == ',')) {
                        pos = nameEnd + 1;
                        continue;
                    }
                    pos = nameEnd;
                    break;
                }
                int valueStart = nameEnd + 1;
                int closeLength = 0;
                int open = 0;
                if (valueStart < length && text.charAt(valueStart) == '"') {
                    open = 1;
                } else if (valueStart + 1 < length && text.charAt(valueStart) == '\\' && text.charAt(valueStart + 1) == '"') {
                    open = 2; // a JSON carrier's own escaping: sid=\"abc\"
                }
                if (open > 0) {
                    // RFC 6265 allows sid="abc": mask the contents, keep the quotes. Only when a
                    // closing quote follows a run of plain value characters, so a JSON carrier's
                    // own closing quote (Cookie: sid=" ...) is never read as an opening one; a
                    // run that starts with ':' is a JSON key's closing quote before its value.
                    int close = valueStart + open;
                    while (close < length && isQuotedCookieValueChar(text.charAt(close))) {
                        close++;
                    }
                    boolean closed = open == 1
                            ? close < length && text.charAt(close) == '"'
                            : close + 1 < length && text.charAt(close) == '\\' && text.charAt(close + 1) == '"';
                    if (closed && close > valueStart + open && !isJsonKeyBoundary(text, valueStart + open, close)) {
                        closeLength = open;
                        valueStart += open;
                    }
                }
                boolean quoted = closeLength > 0;
                int valueEnd = valueStart;
                while (valueEnd < length && (quoted ? isQuotedCookieValueChar(text.charAt(valueEnd)) : isCookieValueChar(text.charAt(valueEnd)))) {
                    valueEnd++;
                }
                boolean exemptAttributes = setCookie && !firstPair;
                firstPair = false;
                boolean attribute = exemptAttributes && COOKIE_ATTRIBUTES.contains(name);
                if (quoted) {
                    // valueEnd is the closing quote; step over it below.
                    if (!attribute && !REDACTED.equals(text.substring(valueStart, valueEnd))) {
                        out.append(text, copied, valueStart).append(REDACTED);
                        copied = valueEnd;
                    }
                    valueEnd += closeLength;
                } else if (name.equals("expires")) {
                    // An HTTP date carries a comma and spaces ("Wed, 21 Oct 2015 …"): step to
                    // the next ';' rather than read the rest as further pairs. On a Set-Cookie
                    // it is an attribute and stays; in a Cookie request header it is a cookie
                    // whose value is a credential, so the whole span is masked.
                    while (valueEnd < length && text.charAt(valueEnd) != ';' && isCookieSpanChar(text.charAt(valueEnd))) {
                        valueEnd++;
                    }
                    if (!exemptAttributes && valueEnd > valueStart && !REDACTED.equals(text.substring(valueStart, valueEnd))) {
                        out.append(text, copied, valueStart).append(REDACTED);
                        copied = valueEnd;
                    }
                } else if (valueEnd > valueStart && !REDACTED.equals(text.substring(valueStart, valueEnd)) && !attribute) {
                    out.append(text, copied, valueStart).append(REDACTED);
                    copied = valueEnd;
                }
                pos = valueEnd;
                if (valueEnd >= length || (text.charAt(valueEnd) != ';' && text.charAt(valueEnd) != ',')) {
                    break;
                }
                pos = valueEnd + 1;
            }
            resumeAt = Math.max(pos, matcher.end());
        } while (resumeAt < length && matcher.find(resumeAt));
        out.append(text, copied, length);
        return out.toString();
    }

    private static boolean isCookieNameChar(char c) {
        return c > ' ' && c < 0x7f && c != '=' && c != ';' && c != ',' && c != '"' && c != '\'' && c != '\\' && c != '{' && c != '}'
                && c != '[' && c != ']';
    }

    /**
     * Whether the run between a quote pair is what follows a JSON key's closing
     * quote rather than a cookie value: the key/value colon alone (before the
     * value's own opening quote), or the colon right before an object or array
     * value. A value that merely starts with a colon, {@code ":abc123"}, is a
     * cookie and is redacted.
     */
    private static boolean isJsonKeyBoundary(String text, int runStart, int runEnd) {
        if (text.charAt(runStart) != ':') {
            return false;
        }
        return runEnd == runStart + 1 || text.charAt(runStart + 1) == '{' || text.charAt(runStart + 1) == '[';
    }

    /** Inside a double-quoted value RFC 6265 also allows an apostrophe. */
    private static boolean isQuotedCookieValueChar(char c) {
        return isCookieValueChar(c) || c == '\'';
    }

    private static boolean isCookieValueChar(char c) {
        return c != ';' && c != ',' && c != ' ' && c != '\t' && isCookieSpanChar(c);
    }

    /**
     * What may sit inside a header value at all: not a carrier's end or a line
     * break.
     */
    private static boolean isCookieSpanChar(char c) {
        return c != '"' && c != '\'' && c != '\\' && c != '\r' && c != '\n';
    }

    /**
     * {@code Authorization: Digest} with its directive list behind it. The scheme
     * rule in {@link #SHAPE_RULES} takes one unquoted token after the scheme word,
     * which on a Digest header is {@code username=} — and left {@code response=},
     * the credential proper, legible. Only the scheme is found by pattern; the
     * directives are walked by hand in {@link #endOfDigestDirectives}, because a
     * pattern would have to quantify a group once per directive and a directive
     * list is caller-sized (see the note above {@link #SHAPE_RULES}).
     */
    private static final Pattern DIGEST_SCHEME = Pattern.compile("(?i)authorization[\"']?+\\s*+[:=]\\s*+[\"']?+digest\\s++");

    private static String redactDigestCredentials(String text) {
        Matcher matcher = DIGEST_SCHEME.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        int from = 0;
        while (from <= text.length() && matcher.find(from)) {
            int start = matcher.end();
            int end = endOfDigestDirectives(text, start);
            if (end > start) {
                out.append(text, copied, start).append(REDACTED);
                copied = end;
            }
            // A bare token after the scheme word (no directive list) is the scheme
            // rule's job; move on either way.
            from = Math.max(end, start);
        }
        if (copied == 0) {
            return text;
        }
        out.append(text, copied, text.length());
        return out.toString();
    }

    /**
     * The end of the directive list starting at {@code from}, or {@code from} when
     * none starts there. A directive is a name, {@code =} and a value — quoted as
     * {@code "…"} in plain text or as {@code \"…\"} when the carrier is itself a
     * JSON string, or an unquoted token — and directives are separated by a comma
     * with optional whitespace. The walk stops before anything else, so a JSON
     * carrier's closing quote and the fields after it stay where they were. One
     * forward pass, linear in the input.
     */
    private static int endOfDigestDirectives(String text, int from) {
        int length = text.length();
        int end = from;
        int pos = from;
        while (true) {
            int nameEnd = pos;
            while (nameEnd < length && isDirectiveNameChar(text.charAt(nameEnd))) {
                nameEnd++;
            }
            // Optional whitespace around '=' (RFC 7235 "BWS"): username = "x" is a
            // directive, and stopping at the space left response= legible.
            int equals = nameEnd;
            while (equals < length && (text.charAt(equals) == ' ' || text.charAt(equals) == '\t')) {
                equals++;
            }
            if (nameEnd == pos || equals >= length || text.charAt(equals) != '=') {
                break;
            }
            int valueStart = equals + 1;
            while (valueStart < length && (text.charAt(valueStart) == ' ' || text.charAt(valueStart) == '\t')) {
                valueStart++;
            }
            int valueEnd = endOfDirectiveValue(text, valueStart);
            if (valueEnd < 0) {
                break;
            }
            end = valueEnd;
            int next = valueEnd;
            while (next < length && Character.isWhitespace(text.charAt(next))) {
                next++;
            }
            if (next >= length || text.charAt(next) != ',') {
                break;
            }
            next++;
            while (next < length && Character.isWhitespace(text.charAt(next))) {
                next++;
            }
            pos = next;
        }
        return end;
    }

    /**
     * The index after the directive value starting at {@code from}, or -1 when
     * there is none.
     */
    private static int endOfDirectiveValue(String text, int from) {
        int length = text.length();
        if (from >= length) {
            return -1;
        }
        char first = text.charAt(from);
        if (first == '"') {
            int i = from + 1;
            while (i < length) {
                char c = text.charAt(i);
                if (c == '\\') {
                    i += 2;
                } else if (c == '"') {
                    return i + 1;
                } else if (c == '\r' || c == '\n') {
                    // A header value has no line break: an unclosed quote ends with its line.
                    return i;
                } else {
                    i++;
                }
            }
            return -1;
        }
        if (first == '\\' && from + 1 < length && text.charAt(from + 1) == '"') {
            // The directive's quotes as a JSON string carries them: every raw character
            // the header had is a JSON escape pair here, so \" is a raw quote and \\ a
            // raw backslash. A raw backslash escapes the raw character after it (RFC
            // 7230 quoted-pair), so \\\" is a quote INSIDE the value, and only an
            // unescaped raw quote closes it.
            int i = from + 2;
            boolean rawEscaped = false;
            while (i < length) {
                boolean pair = text.charAt(i) == '\\' && i + 1 < length;
                char raw = pair ? text.charAt(i + 1) : text.charAt(i);
                int step = pair ? 2 : 1;
                if (!pair && raw == '"') {
                    // Inside a JSON string every quote is escaped, so a bare one ends the
                    // string that carries the header. What follows is another field.
                    return i;
                }
                if (rawEscaped) {
                    rawEscaped = false;
                } else if (pair && raw == '\\') {
                    rawEscaped = true;
                } else if (pair && raw == '"') {
                    return i + 2;
                }
                i += step;
            }
            return -1;
        }
        int i = from;
        while (i < length && isDirectiveTokenChar(text.charAt(i))) {
            i++;
        }
        return i == from ? -1 : i;
    }

    private static boolean isDirectiveNameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    private static boolean isDirectiveTokenChar(char c) {
        return isDirectiveNameChar(c) || c == '+' || c == '/' || c == '.' || c == '~' || c == '=';
    }

    /**
     * {@code Basic <base64>} with no {@code Authorization} name in front of it — a
     * header value logged on its own, or an argument whose key was lost. The word
     * is ordinary English and {@code configuration} is base64 alphabet too, so the
     * shape alone is not enough: the token is decoded, and taken for a credential
     * only when it reads as {@code user:password} — printable text around a colon,
     * which is what RFC 7617 puts there and prose never is.
     */
    private static final Pattern BARE_BASIC = Pattern.compile("(?i)(?<![A-Za-z0-9])(basic)\\s++([A-Za-z0-9+/]{8,}+={0,2}+)(?![A-Za-z0-9+/=])");

    private static String redactBareBasicCredentials(String text) {
        Matcher matcher = BARE_BASIC.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        do {
            String replacement = decodesToUserinfo(matcher.group(2)) ? matcher.group(1) + " " + REDACTED : matcher.group();
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        } while (matcher.find());
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean decodesToUserinfo(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        if (decoded.indexOf(':') <= 0) {
            return false;
        }
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            // control characters, DEL, or the replacement character of an invalid byte
            if (c < ' ' || c == 0x7f || c == 0xFFFD) {
                return false;
            }
        }
        return true;
    }

    /**
     * The credential field names the name-bound rules above recognise, as a
     * standalone test for a structured key. Those rules only fire when the name and
     * the value sit next to each other in one string; a caller that walks a Map
     * sees them apart, so it asks here whether the key names a credential and masks
     * the value with {@link #maskCredentialValue}.
     */
    private static final Pattern CREDENTIAL_FIELD_NAME = Pattern.compile("(?i)api[_-]?key|token|secret|password|authorization");

    /** The same floor the name-bound rules apply to a value. */
    private static final int MIN_CREDENTIAL_VALUE_LENGTH = 8;

    /**
     * Whether a structured key (a Map key, a JSON field name) names a credential,
     * by the same name set the name-bound text rules use.
     */
    public static boolean isCredentialFieldName(String name) {
        return name != null && CREDENTIAL_FIELD_NAME.matcher(name).find();
    }

    /**
     * Masks a value that sits under a credential-named key, with the same
     * exemptions the name-bound text rules apply: a value under the 8-character
     * floor, a secret reference, and an already-redacted value are returned
     * unchanged. Unlike {@link #redact}, no credential <em>shape</em> is required —
     * the key already says what the value is.
     */
    public static String maskCredentialValue(String value) {
        if (value == null || value.strip().length() < MIN_CREDENTIAL_VALUE_LENGTH || isExempt(value.strip())) {
            return value;
        }
        return REDACTED;
    }

    /**
     * Every pattern a pass of {@link #redactFull} or
     * {@link #redactCredentialShapesFull} searches free text with. A new pattern
     * must be added here AND be given an anchor in {@link #ANCHORS}: the
     * equivalence test asserts that no pattern in this list finds a match in a
     * string for which {@link #containsAnchor} is false, which is what catches a
     * pattern added without one.
     * <p>
     * Not listed, because each is applied only to a span a listed pattern has
     * already matched: {@code SEPARATOR_AHEAD}, {@code FULLY_REDACTED_VALUE} and
     * the {@code SecretReference} pattern behind {@link #isExempt}. Nor is
     * {@code CREDENTIAL_FIELD_NAME}, which only {@link #isCredentialFieldName}
     * uses. Declared last so every pattern it lists is initialised before it.
     */
    static final List<Pattern> PATTERNS = listPatterns();

    private static List<Pattern> listPatterns() {
        List<Pattern> patterns = new ArrayList<>();
        SHAPE_RULES.forEach(rule -> patterns.add(rule.pattern()));
        RULES.forEach(rule -> patterns.add(rule.pattern()));
        patterns.addAll(List.of(QUOTED_VALUE_START, CONNECTION_STRING_PASSWORD, COOKIE_HEADER, DIGEST_SCHEME, BARE_BASIC));
        return List.copyOf(patterns);
    }

    private record RedactionRule(Pattern pattern, String replacement) {
    }
}
