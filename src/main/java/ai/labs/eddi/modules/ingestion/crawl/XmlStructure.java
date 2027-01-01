/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

/**
 * How many tags and attributes an XML body holds, counted on its bytes before
 * anything is built from it. Text is not structure: what stands in a comment, a
 * CDATA section or a quoted attribute value is not counted.
 * <p>
 * It follows the lenient parser the body goes to afterwards, and where the two
 * could disagree it counts more, never less. A body with control bytes, or in a
 * charset where a byte may be half a character (UTF-16, Shift_JIS), is not read
 * that closely: every separator counts there. Linear in the length.
 *
 * @param length
 *            how many bytes stay within both limits: all, or those before the
 *            tag that goes past one
 * @param tags
 *            the tags, comments and sections counted
 * @param attributes
 *            the attributes counted
 */
record XmlStructure(int length, int tags, int attributes) {

    static XmlStructure count(byte[] bytes, XmlCharset charset, int maxTags, int maxAttributes) {
        return new Counter(bytes, charset.byteWise(), maxTags, maxAttributes).count();
    }

    private static final class Counter {
        private final byte[] bytes;
        private final boolean byteWise;
        private final int maxTags;
        private final int maxAttributes;
        private int tags;
        private int attributes;
        private int at;

        private Counter(byte[] bytes, boolean byteWise, int maxTags, int maxAttributes) {
            this.bytes = bytes;
            this.byteWise = byteWise;
            this.maxTags = maxTags;
            this.maxAttributes = maxAttributes;
        }

        private XmlStructure count() {
            if (!byteWise || hasControlBytes()) {
                return roughly();
            }
            while (at < bytes.length) {
                if (bytes[at] != '<') {
                    at++;
                    continue;
                }
                int start = at;
                tags++;
                if (follows("<!--")) {
                    skipComment();
                } else if (follows("<![CDATA[")) {
                    at += 9;
                    while (at < bytes.length && !follows("]]>")) {
                        at++;
                    }
                } else {
                    int name = at + 1 < bytes.length && bytes[at + 1] == '/' ? at + 2 : at + 1;
                    if (name < bytes.length && bytes[name] < 0) {
                        // Whether this opens a tag depends on the character these bytes are.
                        return roughly();
                    }
                    if (name < bytes.length && isLetter(bytes[name])) {
                        at = name;
                        tag();
                    } else if (name < bytes.length && (name > at + 1 || bytes[name] == '!' || bytes[name] == '?')) {
                        if (!declaration()) {
                            at = start;
                            return roughly();
                        }
                    } else {
                        // "a < b": text.
                        at++;
                    }
                }
                if (tags > maxTags || attributes > maxAttributes) {
                    return new XmlStructure(start, tags, attributes);
                }
            }
            return new XmlStructure(bytes.length, tags, attributes);
        }

        /** From a tag's name to behind the {@code >} that ends it. */
        private void tag() {
            while (at < bytes.length && !isSpace(bytes[at]) && bytes[at] != '/' && bytes[at] != '>') {
                countTag();
            }
            while (at < bytes.length && bytes[at] != '>') {
                if (isSpace(bytes[at]) || bytes[at] == '/') {
                    at++;
                    continue;
                }
                attributes++;
                // The first character belongs to the name, even if it is a '='.
                countTag();
                while (at < bytes.length && !isSpace(bytes[at]) && bytes[at] != '/' && bytes[at] != '>' && bytes[at] != '=') {
                    countTag();
                }
                skipSpace();
                if (at < bytes.length && bytes[at] == '=') {
                    at++;
                    value();
                }
            }
        }

        private void value() {
            skipSpace();
            if (at < bytes.length && (bytes[at] == '"' || bytes[at] == '\'')) {
                byte quote = bytes[at++];
                while (at < bytes.length && bytes[at] != quote) {
                    at++;
                }
                at++;
                return;
            }
            while (at < bytes.length && !isSpace(bytes[at]) && bytes[at] != '>') {
                countTag();
            }
        }

        /**
         * Moves on one byte. A {@code <} has no place here; the parser may start a tag
         * or an attribute at it.
         */
        private void countTag() {
            if (bytes[at++] == '<') {
                tags++;
                attributes++;
            }
        }

        /**
         * A processing instruction, a doctype or anything malformed: read like a tag,
         * and the parser keeps up to two attributes more of it.
         *
         * @return whether it ends at its first {@code >}; where it does not, the parser
         *         may see another end than this
         */
        private boolean declaration() {
            int end = ++at;
            while (end < bytes.length && bytes[end] != '>') {
                end++;
            }
            attributes += 2;
            tag();
            return Math.min(at, bytes.length) == end;
        }

        /** Also ends a comment where only a lenient parser does. */
        private void skipComment() {
            at += 4;
            if (follows(">")) {
                return;
            }
            if (follows("->")) {
                return;
            }
            while (at < bytes.length && !follows("-->") && !follows("--!>")) {
                at++;
            }
        }

        /** From here to the end by separators alone. */
        private XmlStructure roughly() {
            int start = at;
            for (; at < bytes.length; at++) {
                if (bytes[at] == '<') {
                    start = at;
                }
                roughly(bytes[at]);
                if (tags > maxTags || attributes > maxAttributes) {
                    return new XmlStructure(start, tags, attributes);
                }
            }
            return new XmlStructure(bytes.length, tags, attributes);
        }

        private void roughly(byte value) {
            if (value == '<') {
                tags++;
                // For a declaration, whose content the parser keeps as one.
                attributes++;
            } else if (value == '=' || value == '/' || value == '"' || value == '\'' || isSpace(value)) {
                attributes++;
            }
        }

        private void skipSpace() {
            while (at < bytes.length && isSpace(bytes[at])) {
                at++;
            }
        }

        private boolean follows(String text) {
            if (at + text.length() > bytes.length) {
                return false;
            }
            for (int i = 0; i < text.length(); i++) {
                if (bytes[at + i] != text.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        private boolean hasControlBytes() {
            for (byte value : bytes) {
                if (value >= 0 && value < ' ' && !isSpace(value)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isLetter(byte value) {
            return value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z';
        }

        /** All the bytes the parser separates attributes at, besides {@code /}. */
        private static boolean isSpace(byte value) {
            return value == ' ' || value == '\t' || value == '\r' || value == '\n' || value == '\f';
        }
    }
}
