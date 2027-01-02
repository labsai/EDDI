/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.parser.Parser;

import java.io.ByteArrayInputStream;
import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;

/**
 * Parses HTML into a tree no larger than {@link #MAX_TREE_BYTES}.
 *
 * <p>
 * How much a tree takes has little to do with how long the file is: 5 MB of
 * ordinary page take about 25 MB, 5 MB of {@code
 *
<p>
 * x} about 170, and a page with its pictures inlined hardly more than itself.
 * So neither the length nor a count of tags is the limit, but what the parser
 * has allocated, which is nearly all live. It is asked each time the parser
 * reads on, a thousand characters at a time, and so is the time.
 */
public final class BoundedHtml {

    /** What one parse may allocate. */
    public static final long MAX_TREE_BYTES = 128L * 1024 * 1024;

    /** Characters or bytes handed to the parser between two looks. */
    private static final int STEP = 1024;

    private BoundedHtml() {
    }

    /**
     * As {@link Jsoup#parse(String)}.
     *
     * @throws UnreadableDocumentException
     *             when the page takes too long or too much memory to parse
     */
    public static Document parse(String html, ExtractionBudget budget) {
        return parse(html, "", budget);
    }

    /** As {@link Jsoup#parse(String, String)}. */
    public static Document parse(String html, String baseUri, ExtractionBudget budget) {
        return Parser.htmlParser().parseInput(new StringReader(html) {
            private final Guard guard = new Guard(budget);

            @Override
            public int read(char[] target, int offset, int length) throws IOException {
                guard.check();
                return super.read(target, offset, Math.min(length, STEP));
            }
        }, baseUri);
    }

    /**
     * As {@link Jsoup#parse(java.io.InputStream, String, String)}: in the declared
     * charset, or the one the page states.
     */
    public static Document parse(byte[] html, String declaredCharset, String baseUri, ExtractionBudget budget) {
        try {
            return Jsoup.parse(new ByteArrayInputStream(html) {
                private final Guard guard = new Guard(budget);

                @Override
                public int read(byte[] target, int offset, int length) {
                    guard.check();
                    return super.read(target, offset, Math.min(length, STEP));
                }
            }, declaredCharset, baseUri);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** XML read into a tree of the same kind, such as a sitemap. */
    public static Document parseXml(Reader xml, String baseUri, ExtractionBudget budget) {
        return Parser.xmlParser().parseInput(new FilterReader(xml) {
            private final Guard guard = new Guard(budget);

            @Override
            public int read(char[] target, int offset, int length) throws IOException {
                guard.check();
                return super.read(target, offset, Math.min(length, STEP));
            }
        }, baseUri);
    }

    /** What this parse has allocated, apart from what the budget had before it. */
    private static final class Guard {
        private final ExtractionBudget budget;
        private final long before;

        private Guard(ExtractionBudget budget) {
            this.budget = budget;
            this.before = budget.allocatedSoFar();
        }

        private void check() {
            budget.check();
            if (budget.allocatedSoFar() - before > MAX_TREE_BYTES) {
                throw budget.tooLarge();
            }
        }
    }
}
