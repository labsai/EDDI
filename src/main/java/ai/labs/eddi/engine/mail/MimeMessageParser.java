/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import ai.labs.eddi.engine.runtime.RedactedThrowable;
import ai.labs.eddi.modules.ingestion.HiddenContentUndecidedException;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import ai.labs.eddi.modules.ingestion.HtmlWork;
import jakarta.activation.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentDisposition;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetHeaders;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimePartDataSource;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.internet.ParseException;
import jakarta.mail.internet.SharedInputStream;
import jakarta.mail.util.ByteArrayDataSource;
import jakarta.mail.util.SharedByteArrayInputStream;
import org.eclipse.angus.mail.util.LineInputStream;
import org.jboss.logging.Logger;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Raw RFC 5322 bytes → {@link InboundMail}, within {@link MailLimits}.
 * <p>
 * The one parser of the mail core (email plan §6): every transport hands it the
 * same raw bytes, so there is one place where hostile MIME is bounded. It uses
 * Angus Mail (Jakarta Mail) for the grammar and keeps the walk — and so every
 * limit — in its own hands:
 * <ul>
 * <li><b>Size first.</b> The raw size and the header block are checked before
 * Jakarta Mail sees a byte, and each part's header block (the same limit)
 * before any of its headers is read.</li>
 * <li><b>Structure before materialisation.</b> A multipart's delimiters are
 * counted in the raw bytes before Jakarta Mail builds a part object for each.
 * Depth is checked on the way down. A multipart with a transfer encoding
 * (forbidden by RFC 2045, and the one way to hide delimiters from that count)
 * is skipped.</li>
 * <li><b>Nothing is expanded.</b> {@code message/rfc822} parts and archives are
 * attachments, never walked into.</li>
 * <li><b>{@code text/plain} preferred</b>; HTML only as a fallback, converted
 * by {@link HtmlToMarkdownConverter#convertMail} with its hidden-content
 * pass.</li>
 * <li><b>Never throws for bad text.</b> Unknown charsets, broken encoded words,
 * unparseable dates and invalid addresses become {@link MailAnomaly anomalies},
 * not exceptions. Only a breached limit or bytes that are not a message at all
 * refuse the message.</li>
 * </ul>
 * Thread-safe and stateless: one instance serves every mailbox.
 */
@ApplicationScoped
public class MimeMessageParser {

    /** Bytes of a delivery-status part read for bounce parsing. */
    private static final int MAX_DELIVERY_STATUS_BYTES = 64 * 1024;

    private static final int MAX_HEADER_VALUE_LENGTH = 2000;
    private static final int MAX_SUBJECT_LENGTH = 1000;
    private static final int MAX_FILENAME_LENGTH = 255;

    /**
     * Characters of a file name read at all. Decoding never lengthens text, so this
     * keeps every name that can survive the cap, and the encoded-word decoder never
     * sees more.
     */
    static final int MAX_RAW_FILENAME_LENGTH = MAX_FILENAME_LENGTH * 8;

    /**
     * A {@code Content-Type} longer than this refuses the message instead of being
     * cut: a cut header is not the header the mail library reads, and the two
     * readings could name different boundaries.
     */
    static final int MAX_CONTENT_TYPE_LENGTH = MAX_HEADER_VALUE_LENGTH * 8;

    /**
     * Headers whose second instance makes the message ambiguous: a client may show
     * one while a signature covers the other ({@link SenderAuthenticator} refuses
     * to authenticate such a message). To and Cc are not here — they legitimately
     * repeat in the wild, and the authenticator ignores their unsigned instances
     * instead.
     */
    static final List<String> SINGLETON_HEADERS = List.of("Message-ID", "Subject", "Date", "In-Reply-To", "References", "Reply-To",
            "Content-Type", "Content-Transfer-Encoding", "MIME-Version");

    /**
     * {@code allowutf8} reads RFC 6532 headers as UTF-8. These two are all the
     * library reads from a session while it parses. Its other lenient settings
     * ({@code mail.mime.parameters.strict}, {@code base64.ignoreerrors},
     * {@code ignoreunknownencoding}, …) are system properties, which would change
     * every user of the library in this JVM, so the walk handles those cases
     * itself: {@link Walk#contentType}, {@link Walk#contentDisposition} and
     * {@link Walk#decodedStream}.
     */
    private static final Session SESSION = Session.getInstance(sessionProperties());

    private static final Logger LOGGER = Logger.getLogger(MimeMessageParser.class);

    /** Stack frames logged of an unexpected failure. */
    static final int LOGGED_FRAMES = 60;

    private final HtmlToMarkdownConverter htmlConverter;

    @Inject
    public MimeMessageParser(HtmlToMarkdownConverter htmlConverter) {
        this.htmlConverter = htmlConverter;
    }

    private static Properties sessionProperties() {
        Properties properties = new Properties();
        properties.setProperty("mail.mime.allowutf8", "true");
        properties.setProperty("mail.mime.address.strict", "false");
        return properties;
    }

    /**
     * Parses one message.
     *
     * @param raw
     *            the RFC 5322 bytes, as the transport delivered them
     * @param limits
     *            what the parse may spend
     * @param stripQuotedHistory
     *            whether to remove recognised quoted history from the text
     *            ({@link QuoteStripper})
     * @throws MailParseException
     *             when a limit is breached or the bytes are not a message
     */
    public InboundMail parse(byte[] raw, MailLimits limits, boolean stripQuotedHistory) throws MailParseException {
        return parse(raw, limits, stripQuotedHistory, true);
    }

    /**
     * As {@link #parse(byte[], MailLimits, boolean)}.
     *
     * @param forwardSubjectKeepsHistory
     *            whether a forward's Subject ({@code Fwd:}) keeps the quoted
     *            history as the content passed on. {@code false} for a mail whose
     *            Subject the signature does not cover: an unsigned Subject must not
     *            decide what reaches the agent.
     */
    public InboundMail parse(byte[] raw, MailLimits limits, boolean stripQuotedHistory, boolean forwardSubjectKeepsHistory)
            throws MailParseException {
        return parse(raw, limits, stripQuotedHistory, forwardSubjectKeepsHistory, false);
    }

    private InboundMail parse(byte[] raw, MailLimits limits, boolean stripQuotedHistory, boolean forwardSubjectKeepsHistory, boolean headersOnly)
            throws MailParseException {
        MailLimits bounds = limits == null ? MailLimits.defaults() : limits;
        if (raw == null || raw.length == 0) {
            throw new MailParseException(MailParseException.Reason.MALFORMED, "The message is empty.");
        }
        if (raw.length > bounds.maxRawBytes()) {
            throw new MailParseException(MailParseException.Reason.TOO_LARGE,
                    "The message is " + raw.length + " bytes, over the limit of " + bounds.maxRawBytes() + ".");
        }
        requireHeaderBlockWithinLimit(raw, bounds.maxHeaderBytes());
        try {
            return parseWithinLimits(raw, bounds, stripQuotedHistory, forwardSubjectKeepsHistory, headersOnly);
        } catch (HiddenContentUndecidedException e) {
            throw new MailParseException(MailParseException.Reason.TOO_COMPLEX, e.getMessage(), e);
        } catch (RuntimeException | StackOverflowError e) {
            // Whatever the message holds, the caller gets a refusal it records, never an
            // exception type it does not expect from a parser. The error is the last resort
            // behind the depth limits: callers catch exceptions, not errors.
            // Running out of memory is not caught: it says nothing about this message.
            // Callers record the refusal without its cause, so it is logged here, once.
            LOGGER.warn("The mail parser failed unexpectedly, and the mail is refused as malformed. The exception's messages are left out, "
                    + "because they can quote the mail.", RedactedThrowable.withoutMessages(e, LOGGED_FRAMES));
            throw new MailParseException(MailParseException.Reason.MALFORMED, "The message structure cannot be read.", e);
        }
    }

    /**
     * Reads the header fields only: enough for {@link SenderAuthenticator}, and
     * cheap however large the body is. The body is empty and has no attachments.
     */
    public InboundMail parseHeaders(byte[] raw, MailLimits limits) throws MailParseException {
        return parse(raw, limits, false, false, true);
    }

    private InboundMail parseWithinLimits(byte[] raw, MailLimits bounds, boolean stripQuotedHistory, boolean forwardSubjectKeepsHistory,
                                          boolean headersOnly)
            throws MailParseException {
        MimeMessage message;
        try {
            message = new MimeMessage(SESSION, new SharedByteArrayInputStream(raw));
        } catch (MessagingException e) {
            throw new MailParseException(MailParseException.Reason.MALFORMED, "The message headers cannot be parsed.", e);
        }

        Set<MailAnomaly> anomalies = EnumSet.noneOf(MailAnomaly.class);
        for (String singleton : SINGLETON_HEADERS) {
            String[] values = headers(message, singleton);
            if (values != null && values.length > 1) {
                anomalies.add(MailAnomaly.DUPLICATE_SINGLETON_HEADER);
            }
        }

        String messageId = firstHeader(message, "Message-ID");
        boolean synthetic = false;
        String id = messageId == null ? null : MessageIds.parseFirst(messageId).orElse(null);
        if (id == null) {
            anomalies.add(messageId == null ? MailAnomaly.MISSING_MESSAGE_ID : MailAnomaly.INVALID_MESSAGE_ID);
            id = "sha256:" + sha256(raw);
            synthetic = true;
        }
        String inReplyTo = MessageIds.parseFirst(firstHeader(message, "In-Reply-To")).orElse(null);
        List<String> references = MessageIds.parseAll(firstHeader(message, "References"), MessageIds.MAX_PARSED_REFERENCES);

        MailAddress from = parseFrom(message, anomalies);
        List<MailAddress> replyTo = parseAddressList(message, "Reply-To", AddressNormalizer.MAX_REPLY_TO, anomalies);
        List<MailAddress> to = parseAddressList(message, "To", AddressNormalizer.MAX_RECIPIENTS, anomalies);
        List<MailAddress> cc = parseAddressList(message, "Cc", AddressNormalizer.MAX_RECIPIENTS, anomalies);
        String subject = cleanSubject(firstHeader(message, "Subject"));
        Instant date = parseDate(message, anomalies);

        Walk walk = new Walk(bounds, anomalies, htmlConverter);
        if (!headersOnly) {
            walk.visit(message, 0, walk.root);
        }

        LoopSignals signals = new LoopSignals(signal(message, "Auto-Submitted"), signal(message, "X-Autoreply"),
                signal(message, "X-Autorespond"), signal(message, "Precedence"), signal(message, "List-Id"),
                signal(message, "List-Unsubscribe"), signal(message, "Return-Path"), walk.reportType);

        // A forward's "history" is the content being passed on, and Outlook marks it
        // exactly as it marks a reply's — so a forward is never stripped.
        Body body = body(walk.root, bounds,
                stripQuotedHistory && !(forwardSubjectKeepsHistory && QuoteStripper.isForwardSubject(subject)), walk.htmlWork);
        DeliveryReport report = walk.reportType == null || walk.deliveryRecipients == null
                ? null
                : new DeliveryReport(walk.reportType, walk.reportingMta, walk.originalMessageId, walk.deliveryRecipients);

        return new InboundMail(id, synthetic, inReplyTo, references, from, replyTo, to, cc, subject, date, body.text(), body.source(),
                body.quotedRemoved(), body.truncated(), walk.root.attachments, signals, report, MailAuthentication.notEvaluated(), anomalies,
                raw.length);
    }

    // ------------------------------------------------------------- headers

    /**
     * Refuses a header block over the limit before Jakarta Mail reads it into
     * memory as a list of header objects.
     */
    private static void requireHeaderBlockWithinLimit(byte[] raw, int maxHeaderBytes) throws MailParseException {
        int scanLimit = (int) Math.min(raw.length, (long) maxHeaderBytes + 4);
        for (int i = 0; i < scanLimit - 1; i++) {
            if (raw[i] == '\n' && (raw[i + 1] == '\n' || (raw[i + 1] == '\r' && i + 2 < raw.length && raw[i + 2] == '\n'))) {
                if (i > maxHeaderBytes) {
                    break;
                }
                return;
            }
        }
        if (raw.length > maxHeaderBytes) {
            throw new MailParseException(MailParseException.Reason.HEADERS_TOO_LARGE,
                    "The message's header block is larger than " + maxHeaderBytes + " bytes.");
        }
    }

    private static String[] headers(Part part, String name) {
        try {
            return part.getHeader(name);
        } catch (MessagingException e) {
            return null;
        }
    }

    private static String firstHeader(Part part, String name) {
        String[] values = headers(part, name);
        return values == null || values.length == 0 ? null : unfoldedValue(values[0]);
    }

    /** A header value unfolded, without surrounding blanks, cut; or null. */
    private static String unfoldedValue(String value) {
        if (value == null) {
            return null;
        }
        String unfolded = HeaderFolding.unfold(value).strip();
        return unfolded.length() > MAX_HEADER_VALUE_LENGTH * 8 ? unfolded.substring(0, MAX_HEADER_VALUE_LENGTH * 8) : unfolded;
    }

    private static String signal(Part part, String name) {
        String value = firstHeader(part, name);
        if (value == null) {
            return null;
        }
        String cleaned = stripControls(value).strip();
        return cleaned.length() > MAX_HEADER_VALUE_LENGTH ? cleaned.substring(0, MAX_HEADER_VALUE_LENGTH) : cleaned;
    }

    private static MailAddress parseFrom(MimeMessage message, Set<MailAnomaly> anomalies) {
        String[] values = headers(message, "From");
        if (values == null || values.length == 0) {
            anomalies.add(MailAnomaly.MISSING_FROM);
            return null;
        }
        if (values.length > 1) {
            anomalies.add(MailAnomaly.MULTIPLE_FROM);
            return null;
        }
        String value = HeaderFolding.toSingleLine(values[0]).strip();
        if (value.length() > AddressNormalizer.MAX_LIBRARY_LENGTH) {
            // Longer than one mailbox can be. A list of recipients is read entry by entry
            // then; a sender is not picked out of the pieces.
            anomalies.add(MailAnomaly.MISSING_FROM);
            return null;
        }
        AddressNormalizer.Parsed parsed = AddressNormalizer.parseList(value);
        if (parsed.addresses().size() > 1 || (parsed.invalid() > 0 && !parsed.addresses().isEmpty())) {
            // RFC 5322 allows several authors (with a Sender), DMARC does not: whose
            // domain would be authenticated? Ambiguity is not an identity — and an
            // unparseable entry beside a valid one is still a second author a mail
            // client may show.
            anomalies.add(MailAnomaly.MULTIPLE_FROM);
            return null;
        }
        if (parsed.addresses().isEmpty()) {
            anomalies.add(MailAnomaly.MISSING_FROM);
            return null;
        }
        return parsed.addresses().get(0);
    }

    /**
     * The mailboxes of all headers called {@code name}, at most {@code max}. The
     * limit is their own: no other header can use it up.
     */
    private static List<MailAddress> parseAddressList(MimeMessage message, String name, int max, Set<MailAnomaly> anomalies) {
        String[] values = headers(message, name);
        if (values == null) {
            return List.of();
        }
        AddressNormalizer.Budget budget = new AddressNormalizer.Budget(max);
        List<MailAddress> addresses = new ArrayList<>();
        for (String value : values) {
            AddressNormalizer.Parsed parsed = AddressNormalizer.parseList(value, budget);
            addresses.addAll(parsed.addresses());
            if (parsed.invalid() > 0 || parsed.addresses().stream().anyMatch(MimeMessageParser::isNamedLikeAList)) {
                anomalies.add(MailAnomaly.INVALID_ADDRESS_SKIPPED);
            }
        }
        if (budget.exceeded()) {
            anomalies.add(MailAnomaly.ADDRESS_LIST_TRUNCATED);
        }
        return addresses;
    }

    /**
     * Whether the display name holds several addresses: a list without separators
     * reads as one mailbox with all but its last entry as the name. One address in
     * a name is ordinary; many programs send the address itself as the name.
     */
    private static boolean isNamedLikeAList(MailAddress mailbox) {
        String name = mailbox.displayName();
        return name != null && name.indexOf('@') != name.lastIndexOf('@');
    }

    private static String cleanSubject(String raw) {
        if (raw == null) {
            return "";
        }
        String decoded = stripControls(EncodedWords.decode(raw)).replaceAll("\\s{2,}", " ").strip();
        return decoded.length() > MAX_SUBJECT_LENGTH ? truncate(decoded, MAX_SUBJECT_LENGTH) : decoded;
    }

    private static Instant parseDate(MimeMessage message, Set<MailAnomaly> anomalies) {
        if (firstHeader(message, "Date") == null) {
            return null;
        }
        try {
            Date sent = message.getSentDate();
            if (sent == null) {
                anomalies.add(MailAnomaly.UNPARSEABLE_DATE);
                return null;
            }
            return sent.toInstant();
        } catch (MessagingException | RuntimeException e) {
            anomalies.add(MailAnomaly.UNPARSEABLE_DATE);
            return null;
        }
    }

    // ---------------------------------------------------------------- walk

    /** What one subtree contributed. */
    private static final class Collected {
        final List<String> plain = new ArrayList<>();
        final List<String> html = new ArrayList<>();
        final List<MailAttachment> attachments = new ArrayList<>();
        /** Some of {@link #html} is missing: over the HTML budget, or damaged. */
        boolean htmlTruncated;
        /**
         * Some of {@link #plain} is missing: over the plain-text budget, or damaged.
         */
        boolean plainTruncated;

        void addAll(Collected other) {
            plain.addAll(other.plain);
            html.addAll(other.html);
            attachments.addAll(other.attachments);
            htmlTruncated |= other.htmlTruncated;
            plainTruncated |= other.plainTruncated;
        }

        boolean hasPlainText() {
            return plain.stream().anyMatch(text -> !text.isBlank());
        }
    }

    /** One parse's walk over the MIME tree, with the counters every limit reads. */
    private static final class Walk {
        final MailLimits limits;
        final Set<MailAnomaly> anomalies;
        final Collected root = new Collected();
        int parts;
        /**
         * Body-part objects the mail library has built, in every multipart of the
         * message together. Bounded by {@link MailLimits#maxParts()} as each one is
         * built ({@link BudgetedMultipart}), whatever the delimiter count said.
         */
        int materialized;
        /** Bytes of the parts' header blocks so far, see {@link MailLimits}. */
        int partHeaderBytes;
        int htmlCharacters;
        int plainCharacters;
        /** Whether the part {@link #readBounded} read last is damaged. */
        boolean damaged;
        int attachmentCount;
        String reportType;
        String reportingMta;
        String originalMessageId;
        List<DeliveryReport.Recipient> deliveryRecipients;

        final HtmlToMarkdownConverter htmlConverter;
        final HtmlWork htmlWork = new HtmlWork();

        Walk(MailLimits limits, Set<MailAnomaly> anomalies, HtmlToMarkdownConverter htmlConverter) {
            this.limits = limits;
            this.anomalies = anomalies;
            this.htmlConverter = htmlConverter;
        }

        void visit(MimePart part, int depth, Collected into) throws MailParseException {
            if (depth > limits.maxMimeDepth()) {
                throw new MailParseException(MailParseException.Reason.TOO_DEEP,
                        "The message nests MIME parts deeper than " + limits.maxMimeDepth() + " levels.");
            }
            if (++parts > limits.maxParts()) {
                throw tooManyParts();
            }
            String rawType = rawContentType(part);
            ContentType type = contentType(rawType, part instanceof MimeMessage);
            String baseType = type.getBaseType().toLowerCase(Locale.ROOT);
            if (baseType.startsWith("multipart/")) {
                visitMultipart(part, rawType, type, baseType, depth, into);
            } else {
                visitLeaf(part, type, baseType, into);
            }
        }

        private MailParseException tooManyParts() {
            return new MailParseException(MailParseException.Reason.TOO_MANY_PARTS,
                    "The message has more than " + limits.maxParts() + " MIME parts.");
        }

        /**
         * One more body part is about to be built by the mail library.
         *
         * @throws PartRefused
         *             when that would exceed {@link MailLimits#maxParts()}
         */
        void reservePart() throws PartRefused {
            if (++materialized > limits.maxParts()) {
                throw new PartRefused(tooManyParts());
            }
        }

        /**
         * Checks the header block at the start of {@code part}, before the mail library
         * builds an object for each line of it.
         *
         * @throws PartRefused
         *             when it is over {@link MailLimits#maxHeaderBytes()}, or together
         *             with those before it over
         *             {@link MailLimits#maxPartHeaderBytes()}. The message is refused,
         *             as for its own header block, and the block is not cut: the
         *             library reads some part headers itself, so a cut one would let
         *             EDDI and the library read different headers
         */
        void requireHeadersWithinLimit(SharedInputStream part) throws PartRefused {
            int left = limits.maxPartHeaderBytes() - partHeaderBytes;
            int max = Math.min(limits.maxHeaderBytes(), left);
            try (InputStream in = part.newStream(0, -1)) {
                byte[] start = in.readNBytes(max + 1);
                ByteArrayInputStream unread = new ByteArrayInputStream(start);
                // The library's own line reader, so both see the same end of the block.
                LineInputStream lines = new LineInputStream(unread);
                String line = lines.readLine();
                while (line != null && !line.isEmpty()) {
                    line = lines.readLine();
                }
                if (line == null && start.length > max) {
                    throw new PartRefused(new MailParseException(MailParseException.Reason.HEADERS_TOO_LARGE, max == left
                            ? "The header blocks of the MIME parts are together larger than " + limits.maxPartHeaderBytes() + " bytes."
                            : "The header block of a MIME part is larger than " + max + " bytes."));
                }
                partHeaderBytes += Math.min(max, start.length - unread.available());
            } catch (IOException e) {
                // In memory: there is nothing to fail. The library reads the same bytes next
                // and reports what it finds.
            }
        }

        /**
         * The part's first {@code Content-Type}, unfolded and whole — the one the mail
         * library reads too — or null when it has none.
         *
         * @throws MailParseException
         *             when it is longer than {@link #MAX_CONTENT_TYPE_LENGTH}: cutting
         *             it would make EDDI and the library read different headers
         */
        private static String rawContentType(MimePart part) throws MailParseException {
            String[] values = headers(part, "Content-Type");
            if (values == null || values.length == 0 || values[0] == null) {
                return null;
            }
            String unfolded = HeaderFolding.unfold(values[0]).strip();
            if (unfolded.length() > MAX_CONTENT_TYPE_LENGTH) {
                throw new MailParseException(MailParseException.Reason.MALFORMED,
                        "A Content-Type header is longer than " + MAX_CONTENT_TYPE_LENGTH + " characters.");
            }
            return unfolded;
        }

        /**
         * The type a part declares; {@code text/plain} when it declares none or one
         * that cannot be read. A parameter without the quotes it needs
         * ({@code application/pdf; name=My File.pdf}) is read all the same.
         * <p>
         * Not for a multipart, which the library would refuse to split. Nor for a whole
         * message that declares itself an enclosed one:
         * {@link SenderAuthenticator#contentHeadersRefusal} takes an unsigned type the
         * library cannot read for text, and the two must agree.
         */
        private ContentType contentType(String raw, boolean wholeMessage) {
            if (raw == null) {
                return new ContentType("text", "plain", null);
            }
            try {
                return new ContentType(raw);
            } catch (ParseException e) {
                ContentType repaired = repairedContentType(raw);
                if (repaired != null && !repaired.match("multipart/*") && !(wholeMessage && repaired.match("message/*"))) {
                    return repaired;
                }
                anomalies.add(MailAnomaly.MALFORMED_CONTENT_TYPE);
                return new ContentType("text", "plain", null);
            }
        }

        private static ContentType repairedContentType(String raw) {
            try {
                return new ContentType(HeaderParameters.quoteValues(HeaderFolding.toSingleLine(raw)));
            } catch (ParseException | RuntimeException e) {
                return null;
            }
        }

        private void visitMultipart(MimePart part, String rawType, ContentType type, String baseType, int depth, Collected into)
                throws MailParseException {
            String encoding = transferEncoding(part);
            if (encoding != null && !encoding.equals("7bit") && !encoding.equals("8bit") && !encoding.equals("binary")) {
                // RFC 2045 §6.4 forbids it, and a base64 multipart would hide its
                // delimiters from the count below.
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return;
            }
            // The boundary comes from the very header text the library is handed below
            // (rawType), so the count and the library's split use the same one.
            String boundary = type.getParameter("boundary");
            if (boundary == null || boundary.isEmpty() || boundary.length() > 200 || boundary.indexOf('\r') >= 0
                    || boundary.indexOf('\n') >= 0) {
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return;
            }
            int remaining = limits.maxParts() - parts;
            try (InputStream rawContent = rawStream(part)) {
                // Delimiters include the closing one, so N parts show N + 1.
                if (countDelimiters(rawContent, boundary, remaining + 2) - 1 > remaining) {
                    // Worded apart from the walk's own refusal so a test can tell
                    // that this bound fired before any part object existed.
                    throw new MailParseException(MailParseException.Reason.TOO_MANY_PARTS,
                            "The message declares more than " + limits.maxParts() + " MIME parts.");
                }
            } catch (IOException | MessagingException e) {
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return;
            }
            MimeMultipart multipart;
            int count;
            try {
                // The pre-count above is a fast path, not the bound: whatever delimiter
                // syntax the library accepts that the count does not, it cannot build
                // more part objects than the budget allows.
                multipart = new BudgetedMultipart(new FixedTypeDataSource(part, rawType), this);
                count = multipart.getCount();
            } catch (MessagingException | RuntimeException e) {
                MailParseException refusal = refusal(e);
                if (refusal != null) {
                    throw refusal;
                }
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return;
            }
            if ("multipart/report".equals(baseType)) {
                String report = type.getParameter("report-type");
                reportType = report == null ? "unknown" : report.strip().toLowerCase(Locale.ROOT);
            }
            if ("multipart/alternative".equals(baseType)) {
                visitAlternative(multipart, count, depth, into);
                return;
            }
            for (int i = 0; i < count; i++) {
                MimePart child = bodyPart(multipart, i);
                if (child != null) {
                    visit(child, depth + 1, into);
                }
            }
        }

        /**
         * One rendering of the content is read, not all of them: the plain-text one
         * when it says anything, else the first with HTML. Attachments of the other
         * renderings (inline images of the HTML) go with them.
         */
        private void visitAlternative(MimeMultipart multipart, int count, int depth, Collected into) throws MailParseException {
            List<Collected> alternatives = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                MimePart child = bodyPart(multipart, i);
                if (child == null) {
                    continue;
                }
                Collected alternative = new Collected();
                visit(child, depth + 1, alternative);
                alternatives.add(alternative);
            }
            Collected chosen = alternatives.stream().filter(Collected::hasPlainText).findFirst()
                    .orElse(alternatives.stream().filter(a -> !a.html.isEmpty()).findFirst()
                            .orElse(alternatives.isEmpty() ? null : alternatives.get(0)));
            Collected plainSide = alternatives.stream().filter(Collected::hasPlainText).findFirst().orElse(null);
            Collected htmlSide = alternatives.stream().filter(a -> !a.html.isEmpty()).findFirst().orElse(null);
            // A truncated HTML side is a prefix of what the sender wrote: compared with the
            // full plain text it would read as different renderings when they agree. The
            // truncation is reported (HTML_TRUNCATED), the divergence is not claimed.
            if (plainSide != null && htmlSide != null && plainSide != htmlSide && !htmlSide.htmlTruncated) {
                // The agent reads the plain part; a person checking the mail sees the
                // HTML. Compare what each audience gets — the HTML as rendered, hidden
                // content removed.
                String visible = htmlConverter.convertMail(document(htmlSide.html, htmlWork), markdownCap(limits), htmlWork);
                String plain = String.join("\n\n", plainSide.plain);
                if (plainSide.plainTruncated ? AlternativeComparison.plainAdds(plain, visible) : AlternativeComparison.diverge(plain, visible)) {
                    anomalies.add(MailAnomaly.ALTERNATIVES_DIVERGE);
                }
            }
            if (chosen != null) {
                into.addAll(chosen);
            }
        }

        private MimePart bodyPart(MimeMultipart multipart, int index) {
            try {
                return (MimePart) multipart.getBodyPart(index);
            } catch (MessagingException | RuntimeException e) {
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return null;
            }
        }

        private void visitLeaf(MimePart part, ContentType type, String baseType, Collected into) throws MailParseException {
            ContentDisposition declared = contentDisposition(part);
            String disposition = declared == null || declared.getDisposition() == null
                    ? null
                    : declared.getDisposition().strip().toLowerCase(Locale.ROOT);
            String rawFilename = rawFilename(declared, type);
            String filename = cleanFilename(rawFilename);
            boolean isBodyType = "text/plain".equals(baseType) || "text/html".equals(baseType);
            if (isBodyType && !"attachment".equals(disposition) && filename == null) {
                byte[] bytes = readBounded(part, baseType, limits.maxRawBytes());
                if (bytes == null) {
                    anomalies.add(MailAnomaly.MALFORMED_PART);
                    return;
                }
                MailCharsets.Decoded decoded = MailCharsets.decode(bytes, type.getParameter("charset"));
                if (decoded.charsetUnknown()) {
                    anomalies.add(MailAnomaly.UNKNOWN_CHARSET);
                }
                if ("text/plain".equals(baseType)) {
                    String text = boundedPlain(decoded.text());
                    if (text.length() < decoded.text().length()) {
                        into.plainTruncated = true;
                    }
                    if ("flowed".equalsIgnoreCase(type.getParameter("format"))) {
                        text = FormatFlowed.decode(text, "yes".equalsIgnoreCase(type.getParameter("delsp")));
                    }
                    into.plain.add(text);
                } else {
                    String bounded = boundedHtml(decoded.text());
                    if (bounded.length() < decoded.text().length()) {
                        into.htmlTruncated = true;
                    }
                    into.html.add(bounded);
                }
                if (damaged) {
                    // What follows the damage is missing, as after a cut at a limit.
                    if ("text/plain".equals(baseType)) {
                        into.plainTruncated = true;
                        anomalies.add(MailAnomaly.TEXT_TRUNCATED);
                    } else {
                        into.htmlTruncated = true;
                        anomalies.add(MailAnomaly.HTML_TRUNCATED);
                    }
                }
                return;
            }
            if ("message/delivery-status".equals(baseType) || "message/global-delivery-status".equals(baseType)) {
                readDeliveryStatus(part, baseType);
                return;
            }
            if (reportType != null && ("message/rfc822".equals(baseType) || "text/rfc822-headers".equals(baseType)
                    || "message/global".equals(baseType) || "message/global-headers".equals(baseType))) {
                readOriginalMessageId(part, baseType);
            }
            // A name too long to be read in full could hide its extension past the cap:
            // it is treated as an executable, never stored.
            boolean overlongName = rawFilename != null && rawFilename.length() > MAX_RAW_FILENAME_LENGTH;
            attachment(part, baseType, disposition, filename, overlongName, into);
        }

        /**
         * The HTML within what is left of {@link MailLimits#maxHtmlCharacters()} for
         * the whole message: the HTML parser builds a tree of it, and the quote
         * stripper copies that tree.
         */
        private String boundedHtml(String html) {
            int left = Math.max(0, limits.maxHtmlCharacters() - htmlCharacters);
            if (html.length() <= left) {
                htmlCharacters += html.length();
                return html;
            }
            anomalies.add(MailAnomaly.HTML_TRUNCATED);
            htmlCharacters = limits.maxHtmlCharacters();
            return left == 0 ? "" : truncate(html, left);
        }

        /**
         * The plain text within what is left of {@link MailLimits#maxPlainCharacters()}
         * for the whole message. Cut here, first of all: decoding
         * {@code format=flowed}, comparing alternatives and finding the quoted history
         * each split it into lines or words.
         */
        private String boundedPlain(String text) {
            int left = Math.max(0, limits.maxPlainCharacters() - plainCharacters);
            if (text.length() <= left) {
                plainCharacters += text.length();
                return text;
            }
            anomalies.add(MailAnomaly.TEXT_TRUNCATED);
            plainCharacters = limits.maxPlainCharacters();
            return left == 0 ? "" : truncate(text, left);
        }

        private void attachment(MimePart part, String baseType, String disposition, String filename, boolean overlongName, Collected into)
                throws MailParseException {
            if (++attachmentCount > limits.maxAttachments()) {
                throw new MailParseException(MailParseException.Reason.TOO_MANY_ATTACHMENTS,
                        "The message has more than " + limits.maxAttachments() + " attachments.");
            }
            byte[] bytes = readBounded(part, baseType, limits.maxAttachmentBytes());
            String contentId = contentId(part);
            boolean inline = "inline".equals(disposition);
            boolean archive = AttachmentClassifier.isArchive(filename, baseType);
            if (bytes == null) {
                boolean executable = overlongName || AttachmentClassifier.isExecutable(filename, baseType, null);
                into.attachments.add(new MailAttachment(filename, baseType, -1, contentId, inline, executable, archive,
                        MailAttachment.SkipReason.TOO_LARGE, null));
                return;
            }
            boolean executable = overlongName
                    || AttachmentClassifier.isExecutable(filename, baseType, Arrays.copyOf(bytes, Math.min(bytes.length, 8)));
            if (executable) {
                into.attachments.add(new MailAttachment(filename, baseType, bytes.length, contentId, inline, true, archive,
                        MailAttachment.SkipReason.EXECUTABLE, null));
                return;
            }
            into.attachments.add(new MailAttachment(filename, baseType, bytes.length, contentId, inline, false, archive, null,
                    new AttachmentContent(bytes)));
        }

        private void readDeliveryStatus(MimePart part, String baseType) {
            byte[] bytes = readBounded(part, baseType, MAX_DELIVERY_STATUS_BYTES);
            if (bytes == null) {
                anomalies.add(MailAnomaly.MALFORMED_PART);
                return;
            }
            List<List<String[]>> blocks = DeliveryStatusFields.parse(new String(bytes, StandardCharsets.UTF_8));
            List<DeliveryReport.Recipient> recipients = new ArrayList<>();
            for (int i = 0; i < blocks.size(); i++) {
                List<String[]> fields = blocks.get(i);
                if (i == 0) {
                    String mta = DeliveryStatusFields.value(fields, "reporting-mta");
                    reportingMta = mta == null ? null : DeliveryStatusFields.afterType(mta);
                    if (DeliveryStatusFields.value(fields, "final-recipient") == null) {
                        continue;
                    }
                }
                String finalRecipient = DeliveryStatusFields.value(fields, "final-recipient");
                if (finalRecipient == null) {
                    continue;
                }
                String address = DeliveryStatusFields.afterType(finalRecipient);
                recipients.add(new DeliveryReport.Recipient(AddressNormalizer.tryNormalize(address).orElse(capped(address, 254)),
                        lower(DeliveryStatusFields.value(fields, "action")), firstToken(DeliveryStatusFields.value(fields, "status")),
                        capped(DeliveryStatusFields.value(fields, "diagnostic-code"), 500)));
            }
            deliveryRecipients = recipients;
        }

        private void readOriginalMessageId(MimePart part, String baseType) {
            if (originalMessageId != null) {
                return;
            }
            try (InputStream in = decodedStream(part, baseType)) {
                // As much of it as a mail's own header block may have: the rest of a longer
                // one is not worth an object for each line.
                byte[] start = in.readNBytes(limits.maxHeaderBytes());
                InternetHeaders headers = new InternetHeaders(new ByteArrayInputStream(start), true);
                originalMessageId = MessageIds.parseFirst(unfoldedValue(headers.getHeader("Message-ID", null))).orElse(null);
            } catch (IOException | MessagingException | RuntimeException e) {
                anomalies.add(MailAnomaly.MALFORMED_PART);
            }
        }

        /**
         * The part's {@code Content-Disposition}, or null when it has none or it cannot
         * be read. As for {@link #contentType}, a file name without the quotes it needs
         * is read all the same.
         */
        private static ContentDisposition contentDisposition(MimePart part) {
            String[] values = headers(part, "Content-Disposition");
            if (values == null || values.length == 0 || values[0] == null) {
                return null;
            }
            try {
                return new ContentDisposition(values[0]);
            } catch (ParseException | RuntimeException e) {
                try {
                    return new ContentDisposition(HeaderParameters.quoteValues(HeaderFolding.toSingleLine(values[0])));
                } catch (ParseException | RuntimeException stillMalformed) {
                    return null;
                }
            }
        }

        /** The file name as the part declares it (not decoded here), or null. */
        private static String rawFilename(ContentDisposition disposition, ContentType type) {
            String filename = disposition == null ? null : disposition.getParameter("filename");
            return filename != null ? filename : type.getParameter("name");
        }

        private static String contentId(MimePart part) {
            String value = firstHeader(part, "Content-ID");
            if (value == null) {
                return null;
            }
            String id = stripControls(value).strip();
            if (id.startsWith("<") && id.endsWith(">")) {
                id = id.substring(1, id.length() - 1);
            }
            return id.isEmpty() ? null : capped(id, MessageIds.MAX_ID_LENGTH);
        }

        /**
         * The decoded content, or null when it is over {@code max} bytes or unreadable.
         */
        private byte[] readBounded(MimePart part, String baseType, long max) {
            damaged = false;
            try (InputStream in = decodedStream(part, baseType)) {
                return readAtMost(in, max);
            } catch (IOException | MessagingException | RuntimeException e) {
                return null;
            }
        }

        /**
         * The part's content, its transfer encoding undone. As the library does it, but
         * of damaged base64 the intact part is read ({@link Base64PartStream}), and
         * under an encoding nobody knows the content is taken as it is. The encoding of
         * a {@code message/*} part is ignored, as the library ignores it: RFC 2045 §6.4
         * allows none.
         */
        private InputStream decodedStream(MimePart part, String baseType) throws IOException, MessagingException {
            String encoding = baseType.startsWith("message/") ? null : part.getEncoding();
            if ("base64".equalsIgnoreCase(encoding)) {
                return new Base64PartStream(() -> rawStream(part), () -> {
                    damaged = true;
                    anomalies.add(MailAnomaly.DAMAGED_BASE64);
                });
            }
            InputStream raw = rawStream(part);
            if (encoding == null) {
                return raw;
            }
            try {
                return MimeUtility.decode(raw, encoding);
            } catch (MessagingException e) {
                anomalies.add(MailAnomaly.UNKNOWN_TRANSFER_ENCODING);
                return raw;
            }
        }
    }

    /**
     * Carries a refusal out of the mail library while it is building parts.
     */
    private static final class PartRefused extends MessagingException {
        private final transient MailParseException refusal;

        PartRefused(MailParseException refusal) {
            super(refusal.getMessage());
            this.refusal = refusal;
        }
    }

    /**
     * Builds the parts of one multipart body under the part budget, without the
     * delimiter pre-count — so a test can show the budget holds on its own.
     *
     * @return how many parts the library built
     */
    static int buildPartsUnderBudget(byte[] content, String contentType, MailLimits limits) throws MailParseException {
        Walk walk = new Walk(limits, EnumSet.noneOf(MailAnomaly.class), null);
        // A shared stream, as a parsed message's content is: the library then builds
        // each part from a sub-stream rather than a copied byte array.
        DataSource source = new ByteArrayDataSource(content, contentType) {
            @Override
            public InputStream getInputStream() {
                return new SharedByteArrayInputStream(content);
            }
        };
        try {
            return new BudgetedMultipart(source, walk).getCount();
        } catch (MessagingException | RuntimeException e) {
            MailParseException refusal = refusal(e);
            if (refusal != null) {
                throw refusal;
            }
            throw new MailParseException(MailParseException.Reason.MALFORMED, "The multipart cannot be read.", e);
        }
    }

    /** The refusal that made the library give up, or null when it failed itself. */
    private static MailParseException refusal(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof PartRefused refused) {
                return refused.refusal;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    /**
     * A multipart that asks the walk before each body part it builds, so the size
     * of a part's header block and the number of part objects are bounded by
     * construction: the library accepts delimiter forms (a bare CR around a
     * boundary line, among others) that a byte count may miss. Every multipart of a
     * message shares one walk, so nesting shares the budget.
     */
    private static final class BudgetedMultipart extends MimeMultipart {
        private final Walk walk;

        BudgetedMultipart(DataSource source, Walk walk) throws MessagingException {
            super(source);
            this.walk = walk;
        }

        @Override
        protected MimeBodyPart createMimeBodyPart(InternetHeaders headers, byte[] content) throws MessagingException {
            walk.reservePart();
            return super.createMimeBodyPart(headers, content);
        }

        @Override
        protected MimeBodyPart createMimeBodyPart(InputStream is) throws MessagingException {
            walk.reservePart();
            if (is instanceof SharedInputStream shared) {
                walk.requireHeadersWithinLimit(shared);
            }
            return super.createMimeBodyPart(is);
        }
    }

    /**
     * The part's content with the {@code Content-Type} EDDI parsed, so the library
     * splits on exactly the boundary EDDI counted.
     */
    private static final class FixedTypeDataSource extends MimePartDataSource {
        private final String contentType;

        FixedTypeDataSource(MimePart part, String contentType) {
            super(part);
            this.contentType = contentType;
        }

        @Override
        public String getContentType() {
            return contentType;
        }
    }

    private static String transferEncoding(MimePart part) {
        String value = firstHeader(part, "Content-Transfer-Encoding");
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    private static InputStream rawStream(MimePart part) throws MessagingException {
        if (part instanceof MimeMessage message) {
            return message.getRawInputStream();
        }
        return ((MimeBodyPart) part).getRawInputStream();
    }

    /**
     * Counts multipart delimiter lines ({@code --boundary} at the start of a line)
     * in a part's raw content, stopping once {@code stopAfter} is reached. A bare
     * CR starts a line as LF does, because the mail library's line reader treats it
     * so.
     * <p>
     * A line counts only when it is a delimiter as RFC 2046 and the library read
     * it: {@code --boundary}, optionally {@code --} (the closing one), then only
     * spaces and tabs up to the line end. {@code --b-extra} or {@code --b10} for
     * boundary {@code b} is body text, not a delimiter. A small state machine after
     * each match, no backtracking.
     */
    static int countDelimiters(InputStream in, String boundary, int stopAfter) throws IOException {
        byte[] pattern = ("\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int[] failure = failureFunction(pattern);
        int count = 0;
        // Start as if a newline preceded the content, so a delimiter on the first
        // line counts.
        int matched = 1;
        int state = DELIMITER_NONE;
        // The delimiter on this line is the closing one ("--boundary--"): Jakarta Mail
        // ignores the epilogue after it, so counting stops there.
        boolean closing = false;
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            for (int i = 0; i < read; i++) {
                byte b = buffer[i];
                if (state != DELIMITER_NONE) {
                    boolean lineEnd = b == '\r' || b == '\n';
                    boolean blank = b == ' ' || b == '\t';
                    if (lineEnd) {
                        boolean counts = state != DELIMITER_DASH;
                        state = DELIMITER_NONE;
                        if (counts && (++count >= stopAfter || closing)) {
                            return count;
                        }
                        closing = false;
                    } else if (blank && state != DELIMITER_DASH) {
                        state = DELIMITER_TRAILING;
                    } else if (b == '-' && state == DELIMITER_AFTER) {
                        state = DELIMITER_DASH;
                    } else if (b == '-' && state == DELIMITER_DASH) {
                        state = DELIMITER_CLOSING;
                        closing = true;
                    } else {
                        // Anything else on the line: a near-match, not a delimiter.
                        state = DELIMITER_NONE;
                        closing = false;
                    }
                }
                byte c = b == '\r' ? (byte) '\n' : b;
                while (matched > 0 && pattern[matched] != c) {
                    matched = failure[matched - 1];
                }
                if (pattern[matched] == c) {
                    matched++;
                }
                if (matched == pattern.length) {
                    state = DELIMITER_AFTER;
                    matched = failure[matched - 1];
                }
            }
        }
        // A delimiter on the last line, without a line end, still counts.
        return state != DELIMITER_NONE && state != DELIMITER_DASH ? count + 1 : count;
    }

    /** {@link #countDelimiters} states, after {@code --boundary} has matched. */
    private static final int DELIMITER_NONE = 0;
    /** Right after the boundary. */
    private static final int DELIMITER_AFTER = 1;
    /** One {@code -} after it: needs a second to be the closing delimiter. */
    private static final int DELIMITER_DASH = 2;
    /** {@code --boundary--}: only blanks may follow. */
    private static final int DELIMITER_CLOSING = 3;
    /** Trailing blanks: only more blanks or the line end may follow. */
    private static final int DELIMITER_TRAILING = 4;

    private static int[] failureFunction(byte[] pattern) {
        int[] failure = new int[pattern.length];
        int k = 0;
        for (int i = 1; i < pattern.length; i++) {
            while (k > 0 && pattern[k] != pattern[i]) {
                k = failure[k - 1];
            }
            if (pattern[k] == pattern[i]) {
                k++;
            }
            failure[i] = k;
        }
        return failure;
    }

    /** Reads at most {@code max} bytes; null when there are more. */
    static byte[] readAtMost(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            total += read;
            if (total > max) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- body

    private record Body(String text, InboundMail.BodySource source, boolean quotedRemoved, boolean truncated) {
    }

    private Body body(Collected collected, MailLimits limits, boolean stripQuotedHistory, HtmlWork work) {
        String text;
        InboundMail.BodySource source;
        boolean quotedRemoved = false;
        boolean cut = false;
        if (collected.hasPlainText()) {
            cut = collected.plainTruncated;
            text = normalizeText(String.join("\n\n", collected.plain.stream().filter(t -> !t.isBlank()).toList()));
            source = InboundMail.BodySource.TEXT_PLAIN;
            if (stripQuotedHistory) {
                QuoteStripper.Result stripped = QuoteStripper.stripText(text);
                text = stripped.content();
                quotedRemoved = stripped.removed();
            }
        } else if (!collected.html.isEmpty()) {
            Document doc = document(collected.html, work);
            if (stripQuotedHistory) {
                quotedRemoved = QuoteStripper.stripHtml(doc);
            }
            // The converter's own cap would append a notice; the cut is made below,
            // once, the same way for both sources.
            // A damaged or cut plain text that left nothing still cut the mail.
            cut = collected.htmlTruncated || collected.plainTruncated;
            text = normalizeText(htmlConverter.convertMail(doc, markdownCap(limits), work));
            source = InboundMail.BodySource.HTML;
        } else {
            return new Body("", InboundMail.BodySource.NONE, false, collected.plainTruncated);
        }
        boolean tooLong = text.length() > limits.maxOutputCharacters();
        return new Body(tooLong ? truncate(text, limits.maxOutputCharacters()) : text, source, quotedRemoved, tooLong || cut);
    }

    /** Read again for each alternative around it, so its length is charged. */
    private static Document document(List<String> html, HtmlWork work) {
        String joined = String.join("\n", html);
        work.spend(joined.length());
        return Jsoup.parse(joined);
    }

    /**
     * Characters of Markdown made of the HTML: more than the HTML itself can hold,
     * and enough that a cut is always made, and reported, by {@link #body}.
     */
    private static int markdownCap(MailLimits limits) {
        return Math.max(limits.maxHtmlCharacters(), 2 * Math.min(limits.maxOutputCharacters(), Integer.MAX_VALUE / 8));
    }

    /**
     * Line breaks to {@code \n}; C0 controls (but tab and newline), DEL and the
     * bidirectional override characters removed — the last can make text read
     * differently from what it says.
     */
    static String normalizeText(String text) {
        String unified = text.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(unified.length());
        for (int i = 0; i < unified.length(); i++) {
            char c = unified.charAt(i);
            boolean control = (c < 0x20 && c != '\n' && c != '\t') || c == 0x7F;
            boolean bidiOverride = (c >= (char) 0x202A && c <= (char) 0x202E) || (c >= (char) 0x2066 && c <= (char) 0x2069);
            if (!control && !bidiOverride) {
                out.append(c);
            }
        }
        return out.toString().strip();
    }

    private static String stripControls(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\t' || c == '\r' || c == '\n' || c == (char) 0x2028 || c == (char) 0x2029) {
                out.append(' ');
            } else if (!Character.isISOControl(c) && !(c >= (char) 0x202A && c <= (char) 0x202E) && !(c >= (char) 0x2066 && c <= (char) 0x2069)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Characters of an extension kept when a long file name is cut. */
    private static final int MAX_KEPT_EXTENSION = 32;

    /**
     * A file name with no path, no controls, decoded, capped; null when nothing is
     * left. What survives the caps is the <em>end</em> of the name — the last path
     * segment and its extension, which the executable check reads — never the
     * start. (A name over {@link #MAX_RAW_FILENAME_LENGTH} is also withheld as
     * executable by the walk, whatever is left of it.)
     */
    static String cleanFilename(String name) {
        if (name == null) {
            return null;
        }
        // Capped before decoding, so the encoded-word decoder's work is bounded by its
        // input; the tail is kept, since the basename and extension are at the end.
        String bounded = name.length() > MAX_RAW_FILENAME_LENGTH ? name.substring(name.length() - MAX_RAW_FILENAME_LENGTH) : name;
        String decoded = stripControls(EncodedWords.decode(bounded)).strip();
        int slash = Math.max(decoded.lastIndexOf('/'), decoded.lastIndexOf('\\'));
        String base = slash >= 0 ? decoded.substring(slash + 1) : decoded;
        base = base.strip();
        if (base.isEmpty() || base.equals(".") || base.equals("..")) {
            return null;
        }
        if (base.length() <= MAX_FILENAME_LENGTH) {
            return base;
        }
        // The extension as Windows sees it: trailing dots and spaces are dropped when a
        // file is saved, so "x.exe." keeps ".exe." whole.
        int end = base.length();
        while (end > 0 && (base.charAt(end - 1) == '.' || base.charAt(end - 1) == ' ')) {
            end--;
        }
        int dot = base.lastIndexOf('.', end - 1);
        String extension = dot > 0 && base.length() - dot <= MAX_KEPT_EXTENSION ? base.substring(dot) : "";
        return truncate(base, MAX_FILENAME_LENGTH - extension.length()) + extension;
    }

    private static String truncate(String text, int length) {
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end);
    }

    private static String capped(String value, int max) {
        if (value == null) {
            return null;
        }
        String cleaned = stripControls(value).strip();
        return cleaned.length() > max ? truncate(cleaned, max) : cleaned;
    }

    private static String lower(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    private static String firstToken(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        int space = stripped.indexOf(' ');
        return capped(space < 0 ? stripped : stripped.substring(0, space), 32);
    }

    private static String sha256(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory on every JVM", e);
        }
    }
}
