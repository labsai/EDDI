/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import ai.labs.eddi.engine.mail.DkimResult.Outcome;
import ai.labs.eddi.engine.mail.MailAuthentication.Verdict;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MailDateFormat;
import jakarta.mail.internet.ParseException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Who sent this mail, as far as DNS and cryptography can say: EDDI's own DKIM
 * verification plus DMARC alignment (email plan §8), in one call.
 * <p>
 * A transport hands over the raw bytes it received and the {@link InboundMail}
 * the parser made of them; {@link #authenticate(byte[], InboundMail)} answers
 * with the {@link MailAuthentication} to attach with
 * {@link InboundMail#withAuthentication}. The rules:
 * <ul>
 * <li><b>{@link Verdict#ALIGNED_PASS}</b> only when a signature passes
 * <em>and</em> its {@code d=} aligns with the {@code From} domain (relaxed or
 * strict as the domain's {@code _dmarc} record says) <em>and</em> the message
 * has exactly one {@code From} field with exactly one mailbox. A second
 * {@code From}, which many clients show although the signature covers only the
 * other one, can never ride on a valid signature; neither can a duplicated
 * {@code Subject}, {@code Date}, {@code Message-ID}, {@code In-Reply-To},
 * {@code References}, {@code Reply-To}, {@code Content-Type},
 * {@code Content-Transfer-Encoding} or {@code MIME-Version}
 * ({@link MailAnomaly#DUPLICATE_SINGLETON_HEADER}). Two more conditions bind
 * the pass to the mail as it was signed: an unsigned header that decides how
 * the body is read must not be able to change what is read
 * ({@link #contentHeadersRefusal},
 * {@code eddi.email.dkim.require-signed-content-headers} for the strict rule),
 * and the signature may be no older than
 * {@code eddi.email.dkim.max-signature-age} at delivery (a replay). The pass
 * then carries the {@link SignedHeaders} its signature covers, which
 * {@link InboundMail#signedView()} applies.</li>
 * <li><b>{@link Verdict#PASS_UNALIGNED}</b>: a signature passes, but for
 * another domain (a mailing list, a forwarder, a bulk sender signing as
 * itself). Signatures that could align are verified first; a temporary failure
 * of one that never could does not make the result temporary.</li>
 * <li><b>{@link Verdict#FAIL}</b>: signatures exist and none passes, the
 * message cannot be read, or {@code From} is missing or ambiguous.</li>
 * <li><b>{@link Verdict#NONE}</b>: no signature, or only signatures under a key
 * in testing mode (RFC 6376 §3.6.1: treat as unsigned).</li>
 * </ul>
 * What an aligned pass does <em>not</em> prove: that a particular person wrote
 * the mail (only that the domain's signing servers sent it), anything about
 * mail forwarded or rewritten by a list (which usually breaks the signature;
 * ARC is not evaluated), or anything SPF would say (EDDI never sees the
 * connecting IP, so SPF is not evaluated at all).
 * <p>
 * Bounded: one DNS budget per message ({@code
 * eddi.email.dns.max-lookups-per-message}) shared by every key and DMARC
 * lookup, at most {@link DkimVerifier#MAX_SIGNATURES} signatures, a header
 * block of {@link MailLimits#DEFAULT_MAX_HEADER_BYTES}, the body hashed at most
 * twice. Never throws: hostile or broken input is a {@code FAIL} or
 * {@code NONE} with a reason. Each verdict is counted as
 * {@code eddi.email.auth{result}}, and each signature whose published key was
 * read as {@code eddi.email.dkim.signatures{algorithm, key_bits, outcome}}: how
 * much mail rests on {@code ed25519-sha256} or on short RSA keys. Counted,
 * never refused (see {@code docs/cryptography.md}).
 * <p>
 * Thread-safe.
 */
@ApplicationScoped
public class SenderAuthenticator {

    private static final Logger LOGGER = Logger.getLogger(SenderAuthenticator.class);

    static final String METER_AUTH = "eddi.email.auth";
    static final String METER_DKIM_SIGNATURES = "eddi.email.dkim.signatures";

    private static final Set<MailAnomaly> AMBIGUOUS_FROM = Set.of(MailAnomaly.MULTIPLE_FROM, MailAnomaly.MISSING_FROM);

    private final DkimVerifier dkim;
    private final DmarcAlignment dmarc;
    private final MailDnsResolver dns;
    private final MeterRegistry meterRegistry;

    /** How far back a delivery instant may reach unless configured otherwise. */
    static final Duration DEFAULT_MAX_DELIVERY_AGE = Duration.ofDays(7);

    /** How old a signature may be, at delivery, unless configured otherwise. */
    static final Duration DEFAULT_MAX_SIGNATURE_AGE = Duration.ofDays(7);

    /**
     * How far ahead of the delivery instant a signed {@code Date} may be when it
     * stands in for {@code t=}: a sender's clock, so more than the 5 minutes a
     * signer's {@code t=} gets, but bounded — otherwise a far-future Date would
     * make the signature never too old.
     */
    static final Duration MAX_FUTURE_DATE = Duration.ofHours(1);

    /**
     * The headers that decide how the body is read. An unsigned instance of any of
     * them lets the holder of a signed mail make EDDI read the signed body
     * differently — a prepended {@code Content-Type} with a boundary of their own
     * picks out a part they quoted into the victim's reply.
     */
    static final List<String> CONTENT_HEADERS = List.of("content-type", "content-transfer-encoding", "mime-version");

    /**
     * A line shaped like a MIME boundary delimiter: {@code --} and boundary
     * characters (RFC 2046 §5.1.1), spaces left out, and not dashes alone. Mail
     * clients generate boundaries without spaces, and leaving them out keeps the
     * separator lines of a forwarded or quoted plain-text mail
     * ({@code ---------- Forwarded message ---------},
     * {@code -----Original Message-----}) from matching; a line of dashes alone
     * ({@code ---}, {@code ----------}) is such a separator too.
     * <p>
     * RFC 2046 caps a boundary at 70 characters, but parsers accept longer ones,
     * and this pattern is used to refuse: a cap at 70 would let a longer delimiter
     * through unchecked. The bound is therefore the longest line ever matched
     * against it ({@link DkimVerifier#MAX_FIRST_LINE}, which cuts every body line
     * it reads), so no line is too long to be recognised. The pattern has no nested
     * quantifier: matching is linear.
     */
    static final Pattern MIME_DELIMITER = Pattern.compile("--(?!-*$)[0-9A-Za-z'()+_,./:=?-]{1," + (DkimVerifier.MAX_FIRST_LINE - 2) + "}");

    /**
     * Why a multipart mail with a preamble is no aligned pass when its signer does
     * not cover {@code Content-Type}: the signed body holds MIME parts, but text
     * (usually "This is a multi-part message in MIME format.") stands before the
     * first delimiter, so the boundary the unsigned header names cannot be checked
     * against the body's first line. Usually a genuine mail from a client that
     * writes a preamble; a signed mail whose {@code Content-Type} was swapped looks
     * the same, which is why it is refused. It has its own reason so that the email
     * channel can record and count it apart from other authentication failures.
     */
    public static final String REFUSAL_MULTIPART_PREAMBLE = "the signature does not cover content-type, and the signed body has "
            + "text (a MIME preamble) before its first part";

    private final Clock clock;
    private final Duration maxDeliveryAge;
    private final Duration maxSignatureAge;
    private final boolean requireSignedContentHeaders;

    @Inject
    public SenderAuthenticator(DkimVerifier dkim, DmarcAlignment dmarc, MailDnsResolver dns, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.email.dkim.max-delivery-age", defaultValue = "7d") Duration maxDeliveryAge,
            @ConfigProperty(name = "eddi.email.dkim.max-signature-age", defaultValue = "7d") Duration maxSignatureAge,
            @ConfigProperty(name = "eddi.email.dkim.require-signed-content-headers",
                            defaultValue = "false") boolean requireSignedContentHeaders) {
        this(dkim, dmarc, dns, meterRegistry, maxDeliveryAge, maxSignatureAge, requireSignedContentHeaders, Clock.systemUTC());
    }

    /** Defaults: 7-day maximum delivery and signature ages, the system clock. */
    public SenderAuthenticator(DkimVerifier dkim, DmarcAlignment dmarc, MailDnsResolver dns, MeterRegistry meterRegistry) {
        this(dkim, dmarc, dns, meterRegistry, DEFAULT_MAX_DELIVERY_AGE, DEFAULT_MAX_SIGNATURE_AGE, false, Clock.systemUTC());
    }

    /** For tests: any maximum delivery age, any clock; the other defaults. */
    public SenderAuthenticator(DkimVerifier dkim, DmarcAlignment dmarc, MailDnsResolver dns, MeterRegistry meterRegistry,
            Duration maxDeliveryAge, Clock clock) {
        this(dkim, dmarc, dns, meterRegistry, maxDeliveryAge, DEFAULT_MAX_SIGNATURE_AGE, false, clock);
    }

    /**
     * Everything configurable.
     *
     * @param maxSignatureAge
     *            how old a signature may be when the mail is delivered, judged on
     *            {@code t=} or else the signed {@code Date}; zero disables the
     *            bound
     * @param requireSignedContentHeaders
     *            the strict rule: a multipart mail whose signature does not cover
     *            {@code Content-Type}, or a single-part one with an unsigned
     *            non-identity {@code Content-Transfer-Encoding}, is not an aligned
     *            pass; false (the default) applies the structural check instead
     *            (see {@link #contentHeadersRefusal})
     */
    public SenderAuthenticator(DkimVerifier dkim, DmarcAlignment dmarc, MailDnsResolver dns, MeterRegistry meterRegistry,
            Duration maxDeliveryAge, Duration maxSignatureAge, boolean requireSignedContentHeaders, Clock clock) {
        this.dkim = Objects.requireNonNull(dkim, "dkim");
        this.dmarc = Objects.requireNonNull(dmarc, "dmarc");
        this.dns = Objects.requireNonNull(dns, "dns");
        this.meterRegistry = meterRegistry;
        this.maxDeliveryAge = maxDeliveryAge == null || maxDeliveryAge.isNegative() ? DEFAULT_MAX_DELIVERY_AGE : maxDeliveryAge;
        this.maxSignatureAge = maxSignatureAge == null || maxSignatureAge.isNegative() ? DEFAULT_MAX_SIGNATURE_AGE : maxSignatureAge;
        this.requireSignedContentHeaders = requireSignedContentHeaders;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Authenticates a message with EDDI's own checks only.
     *
     * @param raw
     *            the RFC 5322 bytes exactly as the transport received them — the
     *            same bytes {@code parsed} was made from
     * @param parsed
     *            what {@link MimeMessageParser} made of {@code raw}
     */
    public MailAuthentication authenticate(byte[] raw, InboundMail parsed) {
        return authenticate(raw, parsed, null);
    }

    /**
     * Authenticates a message, with a provider's signed verdict to fall back on
     * when the local check cannot run ({@link SignedProviderVerdict}).
     *
     * @param raw
     *            the raw bytes, or null when the transport does not have them
     * @param parsed
     *            the parsed message
     * @param fallback
     *            a verified provider verdict, or null
     */
    public MailAuthentication authenticate(byte[] raw, InboundMail parsed, SignedProviderVerdict fallback) {
        return authenticate(raw, parsed, null, fallback);
    }

    /**
     * Authenticates a message whose signatures are judged as of its delivery: a
     * short {@code x=} that was valid when the mailbox server accepted the mail
     * does not expire while the mail waits to be polled or for a budget.
     * <p>
     * {@code deliveredAt} must come from the receiving side — the mailbox server's
     * INTERNALDATE, a provider's receive timestamp — never from a header the sender
     * wrote. It is still bounded, so a broken or forged value cannot revive an old
     * signature or postdate one: it is never later than now and never earlier than
     * now minus {@code eddi.email.dkim.max-delivery-age} (default 7 days); outside
     * that window the nearest edge is used.
     *
     * @param raw
     *            the raw bytes, or null when the transport does not have them
     * @param parsed
     *            the parsed message
     * @param deliveredAt
     *            when the receiving server accepted the message, or null to judge
     *            as of now
     * @param fallback
     *            a verified provider verdict, or null
     */
    public MailAuthentication authenticate(byte[] raw, InboundMail parsed, Instant deliveredAt, SignedProviderVerdict fallback) {
        MailAuthentication result;
        try {
            result = evaluate(raw, parsed, effectiveInstant(deliveredAt), fallback);
        } catch (RuntimeException e) {
            // Nothing in a message may turn into an exception for the caller.
            LOGGER.warnf("Sender authentication failed internally (%s); the message is treated as unauthenticated",
                    e.getClass().getSimpleName());
            result = new MailAuthentication(Verdict.FAIL, null, "internal error during verification", false, List.of());
        }
        count(result.verdict());
        countSignatures(result.signatures());
        return result;
    }

    /**
     * The instant timestamps are judged at: {@code deliveredAt} clamped to [now -
     * max age, now].
     */
    Instant effectiveInstant(Instant deliveredAt) {
        Instant now = clock.instant();
        if (deliveredAt == null || deliveredAt.isAfter(now)) {
            return now;
        }
        Instant earliest = now.minus(maxDeliveryAge);
        return deliveredAt.isBefore(earliest) ? earliest : deliveredAt;
    }

    private MailAuthentication evaluate(byte[] raw, InboundMail parsed, Instant evaluatedAt, SignedProviderVerdict fallback) {
        if (parsed == null) {
            return fail("no parsed message", false, List.of());
        }
        MailDnsResolver.Budget budget = dns.newBudget();
        if (raw == null || raw.length == 0) {
            // Without the bytes the From fields cannot be counted; the parser's
            // anomalies still catch a second From.
            return fallback != null
                    ? fromProvider(fallback, parsed, parsed.from() == null ? 0 : 1, budget, List.of())
                    : fail("the raw message is not available", false, List.of());
        }
        if (raw.length != parsed.rawSize()) {
            return fail("the raw bytes are not the message that was parsed", false, List.of());
        }
        // Alignment is judged first, without DNS (relaxed is the widest mode; the
        // DMARC record can only narrow it). Signatures that could align are verified
        // first, so the lookup budget goes to them; the others are still verified
        // (PASS_UNALIGNED stays a verdict) unless an alignable one already passed.
        // A temporary failure of a signature that can never align cannot make the
        // mail wait: no later answer of an attacker's DNS could authenticate it.
        String alignableFrom = parsed.from() == null ? null : parsed.from().domain();
        Predicate<String> alignable = domain -> alignableFrom != null && dmarc.aligned(domain, alignableFrom, DmarcAlignment.Mode.RELAXED);
        DkimVerifier.Verification verification = dkim.verify(raw, budget, evaluatedAt, alignable);
        if (verification.messageFailure() != null) {
            return fail(verification.messageFailure(), false, List.of());
        }
        List<DkimResult> results = verification.results();
        if (verification.unsigned()) {
            return new MailAuthentication(Verdict.NONE, null, "the message has no DKIM signature", false, results);
        }
        List<DkimResult> checked = results.stream().filter(r -> r.outcome() != Outcome.SKIPPED).toList();
        List<DkimResult> passing = checked.stream().filter(DkimResult::passed).toList();
        boolean anyTemporary = checked.stream()
                .anyMatch(r -> r.outcome() == Outcome.TEMPERROR && r.domain() != null && alignable.test(r.domain()));
        if (passing.isEmpty()) {
            if (checked.stream().allMatch(r -> r.outcome() == Outcome.TESTING)) {
                return new MailAuthentication(Verdict.NONE, null, "only signatures under a key in testing mode (t=y)", false, results);
            }
            if (fallback != null && checked.stream().allMatch(r -> r.outcome() == Outcome.TEMPERROR)) {
                return fromProvider(fallback, parsed, verification.fromFieldCount(), budget, results);
            }
            DkimResult first = checked.stream().filter(r -> r.outcome() == Outcome.FAIL).findFirst()
                    .orElseGet(() -> checked.stream().filter(r -> r.outcome() == Outcome.TEMPERROR).findFirst().orElse(checked.get(0)));
            return fail(first.reason(), anyTemporary, results);
        }
        String ambiguity = ambiguity(parsed, verification.fromFieldCount());
        if (ambiguity != null) {
            return fail(ambiguity, false, results);
        }
        String fromDomain = parsed.from().domain();
        DmarcAlignment.Policy policy = dmarc.policy(fromDomain, budget);
        String refusal = null;
        // Every verifying aligned signature is a replay key of this mail, so the key
        // does not depend on which of them comes first or on whether one was dropped.
        List<String> alignedDigests = passing.stream().filter(p -> dmarc.aligned(p.domain(), fromDomain, policy.mode()))
                .map(DkimResult::signatureDigest).toList();
        for (DkimResult pass : passing) {
            if (dmarc.aligned(pass.domain(), fromDomain, policy.mode())) {
                String why = policyRefusal(pass, verification, evaluatedAt);
                if (why == null) {
                    return new MailAuthentication(Verdict.ALIGNED_PASS, pass.domain(),
                            "a signature of the From domain verifies (" + mode(policy) + " alignment)", false, results,
                            signedHeaders(pass, verification, parsed, alignedDigests));
                }
                if (refusal == null) {
                    refusal = why;
                }
            }
        }
        if (refusal != null) {
            // An aligned signature whose key lookup failed temporarily could still pass on
            // a retry: the mail waits for it (bounded by the caller's deferral cap) rather
            // than being refused for good on the strength of the other signature. The same
            // holds for a verifying signature that only failed to align because the DMARC
            // lookup failed and strict alignment was assumed: a retry that reads the record
            // could align it. A refusal no DNS answer can change stays permanent.
            boolean alignsOnRetry = policy.temporaryFailure() && passing.stream()
                    .anyMatch(p -> alignable.test(p.domain()) && !dmarc.aligned(p.domain(), fromDomain, policy.mode()));
            return fail(refusal, anyTemporary || alignsOnRetry, results);
        }
        return new MailAuthentication(Verdict.PASS_UNALIGNED, passing.get(0).domain(),
                policy.temporaryFailure()
                        ? "a signature verifies, but the From domain's DMARC policy could not be read, so strict "
                                + "alignment was assumed and it does not align"
                        : "a signature verifies, but for a domain that does not align with From (" + mode(policy) + ")",
                policy.temporaryFailure() || anyTemporary, results);
    }

    /**
     * Why an aligned, verifying signature still does not authenticate this message,
     * or null when it does. A fixed sentence, never message text.
     */
    String policyRefusal(DkimResult pass, DkimVerifier.Verification verification, Instant evaluatedAt) {
        String content = contentHeadersRefusal(pass, verification, requireSignedContentHeaders);
        if (content != null) {
            return content;
        }
        if (!maxSignatureAge.isZero()) {
            // t= when the signer set it, else the Date — but only a signed Date: an
            // unsigned one is the replayer's to choose.
            Instant signedAt = pass.signedAt() != null
                    ? Instant.ofEpochSecond(pass.signedAt())
                    : covers(pass, verification, "date") ? signedDate(verification) : null;
            if (signedAt == null) {
                return "the signature's age cannot be judged: it has no t= and does not sign the Date";
            }
            // A future t= already fails in the verifier. A signed Date far ahead would
            // keep the age check below passing for as long as the signer chose — so it
            // is bounded too, more loosely, since a Date is a sender's clock.
            if (pass.signedAt() == null && signedAt.isAfter(evaluatedAt.plus(MAX_FUTURE_DATE))) {
                return "the signed Date is in the future, so the signature's age cannot be judged";
            }
            if (signedAt.plus(maxSignatureAge).isBefore(evaluatedAt)) {
                return "the signature is older than eddi.email.dkim.max-signature-age (a replayed mail?)";
            }
        }
        return null;
    }

    /**
     * Why the body cannot be read as the signer sent it, or null.
     * <p>
     * <b>Always:</b> no {@link #CONTENT_HEADERS} header may occur more often than
     * the signature's {@code h=} lists it. That refuses one added or prepended by
     * whoever holds the signed mail (the mail library reads the topmost
     * {@code Content-Type}), and, where the signer lists it, one replaced.
     * <p>
     * <b>A signer that does not list one at all</b> (Gmail leaves
     * {@code Content-Type} out of {@code h=}) leaves a single instance replaceable.
     * What the replacement could do decides:
     * <ul>
     * <li>{@code message/*}: refused — it would turn the signed body into an
     * enclosed message.</li>
     * <li>{@code multipart/*}, by default: accepted only when the body's first
     * non-blank line is exactly {@code --<boundary>} of that header (no preamble).
     * The body is covered by the body hash, so a header swapped for one with a
     * boundary of the attacker's choosing fails unless the signed body already
     * begins with their delimiter; a swap that keeps the boundary only re-labels
     * the signer's own parts.</li>
     * <li>anything else (an unparseable value counts as {@code text/plain}):
     * accepted (the body is the signed bytes, read as that single part), unless the
     * body's first non-blank line is shaped like a MIME delimiter
     * ({@link #MIME_DELIMITER}), or a delimiter-shaped line directly followed by a
     * {@code Content-} header line comes later (a multipart with a preamble) — then
     * a genuine multipart was relabelled as one part, which would hide its quote
     * structure, and it is refused.</li>
     * <li>With {@code strict}, any unsigned {@code Content-Type} is refused,
     * whatever its value.</li>
     * <li>{@code Content-Transfer-Encoding}: accepted by default (on a multipart it
     * makes the parser skip the body; on a single part it can only re-decode the
     * signed bytes); with {@code strict}, only an identity encoding ({@code 7bit},
     * {@code 8bit}, {@code binary}).</li>
     * <li>{@code MIME-Version}: accepted.</li>
     * </ul>
     *
     * @param strict
     *            {@code eddi.email.dkim.require-signed-content-headers}
     */
    static String contentHeadersRefusal(DkimResult pass, DkimVerifier.Verification verification, boolean strict) {
        for (String name : CONTENT_HEADERS) {
            int present = verification.headerCount(name);
            int signed = pass.timesSigned(name);
            if (present <= signed) {
                continue;
            }
            if (signed > 0 || present > 1) {
                return "an unsigned " + name + " header was added to the signed message";
            }
            String value = verification.headerValues(name).get(0).strip();
            if ("content-type".equals(name)) {
                String refusal = unsignedContentTypeRefusal(value, verification.firstBodyLine(), verification.bodyHasMimePart(), strict);
                if (refusal != null) {
                    return refusal;
                }
            }
            String lower = value.toLowerCase(Locale.ROOT);
            if (strict && "content-transfer-encoding".equals(name) && !(lower.equals("7bit") || lower.equals("8bit") || lower.equals("binary"))) {
                return "the signature does not cover content-transfer-encoding, and the body is encoded";
            }
        }
        return null;
    }

    private static String unsignedContentTypeRefusal(String value, String firstBodyLine, boolean bodyHasMimePart, boolean strict) {
        if (strict) {
            // The hardened rule trusts no unsigned Content-Type in either direction:
            // its value is the attacker's to choose, single part as much as multipart.
            return "the signature does not cover content-type";
        }
        ContentType type;
        try {
            type = new ContentType(value);
        } catch (ParseException e) {
            // The parser reads such a type as text/plain or, where only quotes are missing,
            // as what it names, but never as a multipart or an enclosed message: as one
            // part either way, and that is what is checked below.
            type = null;
        }
        String base = type == null ? "text/plain" : type.getBaseType().toLowerCase(Locale.ROOT);
        if (base.startsWith("message/")) {
            return "the signature does not cover content-type, and it makes the body an enclosed message";
        }
        if (!base.startsWith("multipart/")) {
            // A genuine multipart whose unsigned header was swapped for a single type
            // would be read as one part: quoted text loses its quote structure and a
            // quoted @mention reads as the sender's own. The signed body still begins
            // with its delimiter, which a single-part body does not — or, after a
            // preamble, still holds a delimiter line followed by a part's header.
            if (firstBodyLine != null && MIME_DELIMITER.matcher(firstBodyLine).matches()) {
                return "the signature does not cover content-type, and the signed body begins with a MIME delimiter";
            }
            if (bodyHasMimePart) {
                return "the signature does not cover content-type, and the signed body holds a MIME part";
            }
            return null;
        }
        String boundary = type.getParameter("boundary");
        if (boundary == null || boundary.isEmpty() || firstBodyLine == null || !firstBodyLine.equals("--" + boundary)) {
            // Still refused: with a preamble the first line says nothing about the
            // boundary. But a body that starts with plain text and holds MIME parts
            // further down is what a client writing a preamble sends, and is named so.
            if (boundary != null && !boundary.isEmpty() && firstBodyLine != null && !MIME_DELIMITER.matcher(firstBodyLine).matches()
                    && bodyHasMimePart) {
                return REFUSAL_MULTIPART_PREAMBLE;
            }
            return "the signature does not cover content-type, and the signed body does not begin with its boundary";
        }
        return null;
    }

    /**
     * The one {@code Date} of the header block, read from the bytes the signature
     * hashed, or null when there is not exactly one or it cannot be parsed.
     */
    private static Instant signedDate(DkimVerifier.Verification verification) {
        List<String> values = verification.headerValues("date");
        if (values.size() != 1) {
            return null;
        }
        try {
            Date date = new MailDateFormat().parse(values.get(0).strip(), new ParsePosition(0));
            return date == null ? null : date.toInstant();
        } catch (RuntimeException e) {
            // MailDateFormat is lenient and answers null rather than throwing for most
            // garbage; anything else is no date.
            return null;
        }
    }

    /**
     * Whether every instance of {@code name} in the message is signed by
     * {@code pass}.
     */
    static boolean covers(DkimResult pass, DkimVerifier.Verification verification, String name) {
        return verification.headerCount(name) <= pass.timesSigned(name);
    }

    /** What {@code pass} vouches for, for {@link InboundMail#signedView()}. */
    static SignedHeaders signedHeaders(DkimResult pass, DkimVerifier.Verification verification, InboundMail parsed, List<String> replayKeys) {
        Set<String> covered = new HashSet<>();
        for (String name : DkimVerifier.REPORTED_HEADERS) {
            if (covers(pass, verification, name)) {
                covered.add(name);
            }
        }
        List<MailAddress> to = covered.contains("to") ? parsed.to() : signedAddresses(pass, verification, "to");
        List<MailAddress> cc = covered.contains("cc") ? parsed.cc() : signedAddresses(pass, verification, "cc");
        return new SignedHeaders(true, covered, to, cc, replayKeys);
    }

    /**
     * The mailboxes of the signed instances of an address header: the bottom
     * {@code h=}-count of them (RFC 6376 §5.4.2). Unsigned instances above them — a
     * {@code To: alias+admin@…} prepended to someone's genuine mail — are ignored.
     */
    private static List<MailAddress> signedAddresses(DkimResult pass, DkimVerifier.Verification verification, String name) {
        AddressNormalizer.Budget budget = new AddressNormalizer.Budget(AddressNormalizer.MAX_RECIPIENTS);
        List<String> values = verification.headerValues(name);
        int signed = Math.min(pass.timesSigned(name), values.size());
        List<MailAddress> addresses = new ArrayList<>();
        for (String value : values.subList(values.size() - signed, values.size())) {
            // The verifier keeps the raw bytes as ISO-8859-1; the parser reads headers
            // as UTF-8.
            String text = new String(value.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            addresses.addAll(AddressNormalizer.parseList(text, budget).addresses());
        }
        return addresses;
    }

    private static String mode(DmarcAlignment.Policy policy) {
        return policy.mode().name().toLowerCase(Locale.ROOT);
    }

    /**
     * Why the message's sender is ambiguous whatever the signatures say, or null.
     */
    private static String ambiguity(InboundMail parsed, int fromFieldCount) {
        if (parsed.from() == null || fromFieldCount != 1 || parsed.anomalies().stream().anyMatch(AMBIGUOUS_FROM::contains)) {
            return "the From header is missing or ambiguous";
        }
        if (parsed.anomalies().contains(MailAnomaly.DUPLICATE_SINGLETON_HEADER)) {
            return "a header that must appear once appears more than once";
        }
        return null;
    }

    private MailAuthentication fromProvider(SignedProviderVerdict fallback, InboundMail parsed, int fromFieldCount,
                                            MailDnsResolver.Budget budget, List<DkimResult> local) {
        String provider = safeProvider(fallback.provider());
        if (!fallback.dkimPass()) {
            return fail("the local check could not run and " + provider + " reports no passing signature", !local.isEmpty(), local);
        }
        String domain = DkimVerifier.validDomain(fallback.signingDomain());
        if (domain == null) {
            return fail("the local check could not run and " + provider + " names no signing domain", !local.isEmpty(), local);
        }
        // Ambiguity is judged on what EDDI parsed, never on the provider's word.
        String ambiguity = ambiguity(parsed, fromFieldCount);
        if (ambiguity != null) {
            return fail(ambiguity, false, local);
        }
        String fromDomain = parsed.from().domain();
        DmarcAlignment.Policy policy = dmarc.policy(fromDomain, budget);
        if (dmarc.aligned(domain, fromDomain, policy.mode())) {
            // The provider does not say which headers its signature covered: none is
            // trusted beyond the From.
            return new MailAuthentication(Verdict.ALIGNED_PASS, domain,
                    "the local check could not run; " + provider + " reports a passing signature of the From domain", false, local,
                    new SignedHeaders(true, Set.of(), List.of(), List.of(), List.of()));
        }
        return new MailAuthentication(Verdict.PASS_UNALIGNED, domain,
                "the local check could not run; " + provider + " reports a passing signature that does not align with From",
                policy.temporaryFailure(), local);
    }

    private static String safeProvider(String provider) {
        if (provider == null || provider.isBlank() || provider.length() > 32 || !provider.matches("[A-Za-z0-9_.-]+")) {
            return "the provider";
        }
        return provider;
    }

    private static MailAuthentication fail(String reason, boolean temporary, List<DkimResult> results) {
        return new MailAuthentication(Verdict.FAIL, null, reason, temporary, results);
    }

    private void count(Verdict verdict) {
        if (meterRegistry != null) {
            meterRegistry.counter(METER_AUTH, "result", verdict.name().toLowerCase(Locale.ROOT)).increment();
        }
    }

    /**
     * One count per signature whose key was read. Every tag value comes from a
     * fixed set — the algorithm is EDDI's name for it, never the sender's
     * {@code a=} text — so a sender cannot grow the series.
     */
    private void countSignatures(List<DkimResult> signatures) {
        if (meterRegistry == null || signatures == null) {
            return;
        }
        for (DkimResult signature : signatures) {
            if (signature.keyAlgorithm() == null || signature.keyBits() == null) {
                continue;
            }
            meterRegistry.counter(METER_DKIM_SIGNATURES, "algorithm", signature.keyAlgorithm(), "key_bits",
                    keyBitsBucket(signature.keyAlgorithm(), signature.keyBits()), "outcome", signature.outcome().name().toLowerCase(Locale.ROOT))
                    .increment();
        }
    }

    /**
     * {@code 256} for Ed25519; for RSA {@code <1024} (refused, but counted),
     * {@code 1024-2047}, {@code 2048-3071}, {@code 3072-4095} or {@code 4096+}
     * (which includes the oversized keys that are refused). A fixed set, whatever
     * the key.
     */
    static String keyBitsBucket(String keyAlgorithm, int bits) {
        if (!"rsa-sha256".equals(keyAlgorithm)) {
            return "256";
        }
        if (bits < DkimVerifier.MIN_RSA_BITS) {
            return "<1024";
        }
        if (bits < 2048) {
            return "1024-2047";
        }
        if (bits < 3072) {
            return "2048-3071";
        }
        return bits < 4096 ? "3072-4095" : "4096+";
    }
}
