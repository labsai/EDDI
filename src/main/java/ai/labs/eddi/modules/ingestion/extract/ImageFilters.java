/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfImageCollector.Placement;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which embedded images are figures worth sending, decided <b>without decoding
 * any</b>: from the sizes the image dictionaries declare and the hashes of
 * their raw, still-encoded bytes.
 *
 * <ul>
 * <li><b>Small</b>: fewer than {@code minEdgePx} pixels on either edge — icons,
 * bullets, spacer pixels.</li>
 * <li><b>Rules</b>: one edge more than {@value #RULE_ASPECT} times the other —
 * lines and bars drawn as images.</li>
 * <li><b>Repeated</b>: the same raw bytes drawn on at least
 * {@value #REPEATED_MIN_PAGES} pages and on more than 30 % of the pages looked
 * at — a logo, a letterhead, a page frame. Found by one pass over the document
 * ({@link Census}), kept in the manifest, and applied to every unit.</li>
 * </ul>
 * An image whose dictionary declares no usable size is not filtered here: the
 * normalizer refuses it.
 */
public final class ImageFilters {

    /**
     * Images smaller than this on an edge are left out unless an agent says
     * otherwise.
     */
    public static final int DEFAULT_MIN_EDGE_PX = 48;

    /**
     * An image one of whose edges is more than this many times the other is a rule.
     */
    static final int RULE_ASPECT = 20;

    /** A repeated image recurs on more than this share of the pages looked at… */
    static final double REPEATED_SHARE = 0.30;

    /**
     * …and on at least this many: on a one-page document every image is on 100 %.
     */
    static final int REPEATED_MIN_PAGES = 2;

    /** Most repeated images a manifest keeps; past it the commonest are kept. */
    static final int MAX_REPEATED = 64;

    private ImageFilters() {
    }

    /**
     * Whether the image declares fewer than {@code minEdgePx} pixels on an edge.
     */
    static boolean tooSmall(Placement placement, int minEdgePx) {
        long width = placement.declaredWidth();
        long height = placement.declaredHeight();
        return width > 0 && height > 0 && (width < minEdgePx || height < minEdgePx);
    }

    /**
     * Whether one declared edge is more than {@value #RULE_ASPECT} times the other.
     */
    static boolean ruleLike(Placement placement) {
        long width = placement.declaredWidth();
        long height = placement.declaredHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }
        long longer = Math.max(width, height);
        long shorter = Math.min(width, height);
        return longer > shorter * (long) RULE_ASPECT;
    }

    /**
     * Hashes images by their raw bytes, each stream once however often it is drawn:
     * a logo drawn on 5,000 pages is read once. One per read; not thread-safe.
     *
     * <p>
     * A read in windows opens the document again for each window, so the same
     * stream is a new object in each. A stream with an object number is therefore
     * remembered by that number — plain data, which outlives the window — and one
     * without by identity, only until {@link #endWindow()}.
     */
    static final class Hasher {
        private final Map<StreamNumber, String> numbered = new HashMap<>();
        private final Map<COSStream, String> streams = new IdentityHashMap<>();

        /** An image stream's object number and generation. */
        private record StreamNumber(long number, int generation) {
        }

        /** Forgets the streams of the window that ends: they are not used again. */
        void endWindow() {
            streams.clear();
        }

        /**
         * Lower-case hex SHA-256 of the image's raw bytes — the stream as stored,
         * nothing decoded, or an inline image's bytes — or null for an inline image
         * kept without its bytes, or a stream that cannot be read.
         */
        String hash(Placement placement) {
            if (placement.inline()) {
                byte[] data = placement.inlineData();
                return data == null ? null : HexFormat.of().formatHex(sha256().digest(data));
            }
            COSStream stream = placement.stream();
            COSObjectKey key = stream.getKey();
            StreamNumber number = key == null ? null : new StreamNumber(key.getNumber(), key.getGeneration());
            if (number != null ? numbered.containsKey(number) : streams.containsKey(stream)) {
                return number != null ? numbered.get(number) : streams.get(stream);
            }
            String hash;
            try (InputStream raw = new DigestInputStream(stream.createRawInputStream(), sha256())) {
                raw.transferTo(OutputStream.nullOutputStream());
                hash = HexFormat.of().formatHex(((DigestInputStream) raw).getMessageDigest().digest());
            } catch (IOException e) {
                hash = null;
            }
            if (number != null) {
                numbered.put(number, hash);
            } else {
                streams.put(stream, hash);
            }
            return hash;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
        }
    }

    /**
     * One pass over a document's images: which recur, and how many figures each
     * page draws. Feed it every placement of the pages looked at, then read it.
     *
     * <p>
     * Holds plain data only — each draw's page, hash and whether its shape makes it
     * a figure — so a read in windows feeds it window after window and calls
     * {@link #endWindow()} as each window's document closes. Bounded by the
     * collector's cap on draws.
     */
    static final class Census {
        private final Hasher hasher = new Hasher();
        private final Map<String, Set<Integer>> pagesByHash = new HashMap<>();
        private final List<Draw> draws = new ArrayList<>();

        /**
         * One draw: its page, its raw bytes' hash (or null), and whether it is
         * figure-shaped.
         */
        private record Draw(int page, String hash, boolean figureShaped) {
        }

        void add(Placement placement) {
            String hash = hasher.hash(placement);
            draws.add(new Draw(placement.page(), hash,
                    !tooSmall(placement, DEFAULT_MIN_EDGE_PX) && !ruleLike(placement)));
            if (hash != null) {
                pagesByHash.computeIfAbsent(hash, h -> new HashSet<>()).add(placement.page());
            }
        }

        /** The window whose placements were added is closing: drop its streams. */
        void endWindow() {
            hasher.endWindow();
        }

        /**
         * The hashes drawn on at least {@value #REPEATED_MIN_PAGES} pages and on more
         * than 30 % of {@code pagesLookedAt}, the most widespread first, at most
         * {@value #MAX_REPEATED}.
         */
        List<String> repeated(int pagesLookedAt) {
            double share = REPEATED_SHARE * pagesLookedAt;
            return pagesByHash.entrySet().stream()
                    .filter(entry -> entry.getValue().size() >= REPEATED_MIN_PAGES && entry.getValue().size() > share)
                    .sorted(Map.Entry.<String, Set<Integer>>comparingByValue((a, b) -> Integer.compare(b.size(), a.size()))
                            .thenComparing(Map.Entry.comparingByKey()))
                    .limit(MAX_REPEATED).map(Map.Entry::getKey).toList();
        }

        /**
         * Figures per page, 1-based pages in a 0-based array of {@code pageCount}:
         * draws that are neither small (by {@link #DEFAULT_MIN_EDGE_PX}), nor rules,
         * nor among {@code repeated}.
         */
        int[] figuresPerPage(int pageCount, List<String> repeated) {
            Set<String> skipped = Set.copyOf(repeated);
            int[] figures = new int[pageCount];
            for (Draw draw : draws) {
                if (draw.page() < 1 || draw.page() > pageCount || !draw.figureShaped()
                        || (draw.hash() != null && skipped.contains(draw.hash()))) {
                    continue;
                }
                figures[draw.page() - 1]++;
            }
            return figures;
        }
    }
}
