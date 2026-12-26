/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The charset an XML body is read in, decided before anything is read from it:
 * by its byte-order mark, else as the server declares it, else by the XML
 * declaration, else UTF-8.
 *
 * @param start
 *            how many bytes the byte-order mark takes
 * @param charset
 *            the charset
 * @param byteWise
 *            whether each byte below 128 is the ASCII character of that number,
 *            wherever it stands: so in UTF-8 and the single-byte charsets, not
 *            in Shift_JIS or UTF-16, where such a byte may be half a character
 */
record XmlCharset(int start, Charset charset, boolean byteWise) {

    /** The characters that make up the structure of an XML body. */
    private static final String MARKUP = "<>/=\"'!?-[] \t\r\n\fABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789:._";

    /** How much of a body is searched for its XML declaration. */
    private static final int DECLARATION_BYTES = 1024;
    private static final Pattern DECLARED_ENCODING = Pattern.compile("^\\s*<\\?xml\\s[^>]*?\\sencoding\\s*=\\s*[\"']([A-Za-z0-9._:-]{1,64})[\"']");

    /**
     * @throws IOException
     *             when the charset writes markup in other bytes than ASCII does and
     *             is not UTF-16 or UTF-32, as EBCDIC: such a body is not read
     */
    static XmlCharset of(byte[] body, String declaredCharset) throws IOException {
        XmlCharset marked = marked(body);
        if (marked != null) {
            return marked;
        }
        Charset charset = known(declaredCharset);
        if (charset == null) {
            String head = new String(body, 0, Math.min(body.length, DECLARATION_BYTES), StandardCharsets.ISO_8859_1);
            Matcher declaration = DECLARED_ENCODING.matcher(head);
            charset = declaration.find() ? known(declaration.group(1)) : null;
            // A declaration that could be read here is not written in 16 or 32 bits.
            charset = charset == null || isWide(charset) ? StandardCharsets.UTF_8 : charset;
        }
        if (isWide(charset)) {
            return new XmlCharset(0, charset, false);
        }
        if (!writesMarkupAsAscii(charset)) {
            throw new IOException("the XML is in " + charset.name() + ", which is not compatible with ASCII; publish it in UTF-8");
        }
        return new XmlCharset(0, charset, StandardCharsets.UTF_8.equals(charset) || isSingleByte(charset));
    }

    /** The charset a byte-order mark names; null without one. */
    static XmlCharset marked(byte[] body) {
        if (startsWith(body, 0xEF, 0xBB, 0xBF)) {
            return new XmlCharset(3, StandardCharsets.UTF_8, true);
        }
        if (startsWith(body, 0xFF, 0xFE, 0, 0)) {
            return new XmlCharset(4, StandardCharsets.UTF_32LE, false);
        }
        if (startsWith(body, 0, 0, 0xFE, 0xFF)) {
            return new XmlCharset(4, StandardCharsets.UTF_32BE, false);
        }
        if (startsWith(body, 0xFE, 0xFF)) {
            return new XmlCharset(2, StandardCharsets.UTF_16BE, false);
        }
        return startsWith(body, 0xFF, 0xFE) ? new XmlCharset(2, StandardCharsets.UTF_16LE, false) : null;
    }

    private static boolean startsWith(byte[] body, int... mark) {
        if (body.length < mark.length) {
            return false;
        }
        for (int i = 0; i < mark.length; i++) {
            if ((body[i] & 0xFF) != mark[i]) {
                return false;
            }
        }
        return true;
    }

    /** The charset of that name; null for none or an unknown one. */
    private static Charset known(String name) {
        try {
            return name == null || name.isBlank() ? null : Charset.forName(name.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isWide(Charset charset) {
        return charset.name().startsWith("UTF-16") || charset.name().startsWith("UTF-32");
    }

    /** Markup is the same byte as in ASCII, and no other byte is markup. */
    private static boolean writesMarkupAsAscii(Charset charset) {
        for (int value = 0; value < 256; value++) {
            String character = new String(new byte[]{(byte) value}, charset);
            boolean markup = value < 128 && MARKUP.indexOf(value) >= 0;
            if (markup ? !character.equals(String.valueOf((char) value)) : character.chars().anyMatch(c -> MARKUP.indexOf(c) >= 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSingleByte(Charset charset) {
        return charset.canEncode() && charset.newEncoder().maxBytesPerChar() <= 1;
    }
}
