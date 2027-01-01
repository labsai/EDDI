/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

/**
 * What {@link MimeMessageParser} may spend on one message.
 * <p>
 * The message is written by whoever can send to the mailbox, and MIME can
 * describe far more structure than it occupies. Every limit is enforced before
 * the work it bounds. A message over the size, header, depth, part or
 * attachment count limit is refused as a whole with a
 * {@link MailParseException}. The other limits leave something out, because the
 * rest of the message is still worth reading:
 * <ul>
 * <li>an attachment over {@link #maxAttachmentBytes} is kept as metadata
 * without content;</li>
 * <li>HTML over {@link #maxHtmlCharacters} and plain text over
 * {@link #maxPlainCharacters} is cut before it is read and flagged
 * ({@link MailAnomaly#HTML_TRUNCATED},
 * {@link MailAnomaly#TEXT_TRUNCATED});</li>
 * <li>text over {@link #maxOutputCharacters} is truncated and flagged
 * ({@link InboundMail#textTruncated()}).</li>
 * </ul>
 * How many entries of the address headers are read is not set here but fixed in
 * {@link AddressNormalizer} ({@link MailAnomaly#ADDRESS_LIST_TRUNCATED}).
 * <p>
 * A non-positive value falls back to the default.
 *
 * @param maxRawBytes
 *            size of the raw RFC 5322 message, checked before parsing
 * @param maxHeaderBytes
 *            size of the message's own header block, and of each MIME part's
 * @param maxMimeDepth
 *            how deep multiparts may nest
 * @param maxParts
 *            MIME parts in the whole message, counted before the parser
 *            materialises them and enforced again as each one is built
 * @param maxAttachments
 *            attachment parts (inline images included)
 * @param maxAttachmentBytes
 *            decoded size of one attachment
 * @param maxOutputCharacters
 *            characters of body text produced
 * @param maxHtmlCharacters
 *            characters of HTML (all HTML parts together) handed to the HTML
 *            parser
 * @param maxPlainCharacters
 *            characters of plain text (all plain-text parts together) that are
 *            read. More than is produced, so quoted history below a reply is
 *            still recognised
 * @param maxPartHeaderBytes
 *            size of the header blocks of all MIME parts together: the mail
 *            library keeps an object for each header line of each part
 */
public record MailLimits(long maxRawBytes, int maxHeaderBytes, int maxMimeDepth, int maxParts, int maxAttachments,
        long maxAttachmentBytes, int maxOutputCharacters, int maxHtmlCharacters, int maxPlainCharacters, int maxPartHeaderBytes) {

    public static final long DEFAULT_MAX_RAW_BYTES = 25L * 1024 * 1024;
    public static final int DEFAULT_MAX_HEADER_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_MIME_DEPTH = 12;
    public static final int DEFAULT_MAX_PARTS = 256;
    public static final int DEFAULT_MAX_ATTACHMENTS = 50;
    public static final long DEFAULT_MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024;
    public static final int DEFAULT_MAX_OUTPUT_CHARACTERS = 100_000;
    public static final int DEFAULT_MAX_HTML_CHARACTERS = 2 * 1024 * 1024;
    /** Ten times {@link #DEFAULT_MAX_OUTPUT_CHARACTERS}. */
    public static final int DEFAULT_MAX_PLAIN_CHARACTERS = 1_000_000;
    /** Four kilobytes for each of 256 parts; a few hundred bytes are usual. */
    public static final int DEFAULT_MAX_PART_HEADER_BYTES = 1024 * 1024;

    public MailLimits {
        maxRawBytes = maxRawBytes > 0 ? maxRawBytes : DEFAULT_MAX_RAW_BYTES;
        maxHeaderBytes = maxHeaderBytes > 0 ? maxHeaderBytes : DEFAULT_MAX_HEADER_BYTES;
        maxMimeDepth = maxMimeDepth > 0 ? maxMimeDepth : DEFAULT_MAX_MIME_DEPTH;
        maxParts = maxParts > 0 ? maxParts : DEFAULT_MAX_PARTS;
        maxAttachments = maxAttachments > 0 ? maxAttachments : DEFAULT_MAX_ATTACHMENTS;
        maxAttachmentBytes = maxAttachmentBytes > 0 ? maxAttachmentBytes : DEFAULT_MAX_ATTACHMENT_BYTES;
        maxOutputCharacters = maxOutputCharacters > 0 ? maxOutputCharacters : DEFAULT_MAX_OUTPUT_CHARACTERS;
        maxHtmlCharacters = maxHtmlCharacters > 0 ? maxHtmlCharacters : DEFAULT_MAX_HTML_CHARACTERS;
        maxPlainCharacters = maxPlainCharacters > 0 ? maxPlainCharacters : DEFAULT_MAX_PLAIN_CHARACTERS;
        maxPartHeaderBytes = maxPartHeaderBytes > 0 ? maxPartHeaderBytes : DEFAULT_MAX_PART_HEADER_BYTES;
    }

    /** The limits with the defaults for those not named here. */
    public MailLimits(long maxRawBytes, int maxHeaderBytes, int maxMimeDepth, int maxParts, int maxAttachments, long maxAttachmentBytes,
            int maxOutputCharacters) {
        this(maxRawBytes, maxHeaderBytes, maxMimeDepth, maxParts, maxAttachments, maxAttachmentBytes, maxOutputCharacters, 0, 0, 0);
    }

    /** The defaults: a 25 MB message, matching the channel's default cap. */
    public static MailLimits defaults() {
        return new MailLimits(0, 0, 0, 0, 0, 0, 0);
    }

    /**
     * The same limits with a different raw-size cap, as a channel's settings ask.
     */
    public MailLimits withMaxRawBytes(long bytes) {
        return new MailLimits(bytes, maxHeaderBytes, maxMimeDepth, maxParts, maxAttachments, maxAttachmentBytes, maxOutputCharacters,
                maxHtmlCharacters, maxPlainCharacters, maxPartHeaderBytes);
    }

    /** The same limits with a different output cap. */
    public MailLimits withMaxOutputCharacters(int characters) {
        return new MailLimits(maxRawBytes, maxHeaderBytes, maxMimeDepth, maxParts, maxAttachments, maxAttachmentBytes, characters,
                maxHtmlCharacters, maxPlainCharacters, maxPartHeaderBytes);
    }

    /** The same limits with a different HTML cap. */
    public MailLimits withMaxHtmlCharacters(int characters) {
        return new MailLimits(maxRawBytes, maxHeaderBytes, maxMimeDepth, maxParts, maxAttachments, maxAttachmentBytes, maxOutputCharacters,
                characters, maxPlainCharacters, maxPartHeaderBytes);
    }

    /** The same limits with a different cap on the plain text that is read. */
    public MailLimits withMaxPlainCharacters(int characters) {
        return new MailLimits(maxRawBytes, maxHeaderBytes, maxMimeDepth, maxParts, maxAttachments, maxAttachmentBytes, maxOutputCharacters,
                maxHtmlCharacters, characters, maxPartHeaderBytes);
    }
}
