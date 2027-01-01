/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import ai.labs.eddi.modules.ingestion.ContentHashes;
import ai.labs.eddi.modules.ingestion.crawl.CrawlUrls;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Turns the bytes of an RSS 2.0, RSS 1.0 (RDF) or Atom 1.0 document into items.
 * Pure: no I/O and no clock of its own.
 *
 * <p>
 * Parsed with jsoup's XML parser, which resolves no document type definitions,
 * so entity expansion and external entities do not exist here. That parser is
 * also lenient and reports nothing, so truncation is detected separately: the
 * root element must end the document, and an entry that was closed by the
 * parser rather than by its own end tag is dropped.
 *
 * <p>
 * Element names are compared without their namespace prefix, only among direct
 * children, and an unprefixed element wins over a prefixed one, so that
 * {@code media:title} or {@code atom:link} never displace the entry's own.
 */
public final class FeedReader {

    static final int MAX_ITEMS = 1000;
    static final int MAX_TITLE_CHARS = 500;
    static final int MAX_SUMMARY_CHARS = 1000;
    static final int MAX_KEY_CHARS = 512;
    static final int MAX_URL_CHARS = 2048;
    static final int MAX_CATEGORIES = 20;
    static final int MAX_CATEGORY_CHARS = 100;
    static final int MAX_DECOMPRESSED_BYTES = 8 * 1024 * 1024;

    /** A date further ahead than this is taken to be wrong. */
    private static final Duration FUTURE_TOLERANCE = Duration.ofDays(1);

    private static final Pattern XML_ENCODING = Pattern.compile("<\\?xml[^>]{0,100}?encoding\\s*=\\s*[\"']([A-Za-z0-9._:-]{1,40})[\"']");

    private static final Pattern LANGUAGE = Pattern.compile("[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{1,8}){0,3}");

    private FeedReader() {
    }

    /**
     * Reads a feed.
     *
     * @param body
     *            the response body, gzip-compressed or not
     * @param declaredCharset
     *            charset of the Content-Type header, or null
     * @param feedUrl
     *            the URL the body came from, after redirects; relative links
     *            resolve against it
     * @param now
     *            dates more than a day after this are read as unknown
     * @throws FeedFormatException
     *             when the body is not a feed at all
     */
    public static ParsedFeed read(byte[] body, String declaredCharset, String feedUrl, Instant now) throws FeedFormatException {
        if (body == null || body.length == 0) {
            throw new FeedFormatException("The response is empty");
        }
        Set<String> warnings = new LinkedHashSet<>();
        boolean cut = false;
        byte[] bytes = body;
        String charset = declaredCharset;
        if (body.length >= 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            cut = gunzip(body, out, warnings);
            bytes = out.toByteArray();
        }
        String text = decode(bytes, charset, warnings);

        Parser parser = Parser.xmlParser().setTrackPosition(true);
        Document xml = Jsoup.parse(text, feedUrl == null ? "" : feedUrl, parser);
        if (xml.childrenSize() == 0) {
            throw new FeedFormatException("The response is not a feed");
        }
        Element root = xml.child(0);
        String rootName = localName(root);

        Element channel;
        List<Element> entries = new ArrayList<>();
        boolean atom = false;
        switch (rootName) {
            case "rss" -> {
                channel = child(root, "channel");
                if (channel != null) {
                    entries.addAll(children(channel, "item"));
                }
                entries.addAll(children(root, "item"));
            }
            case "rdf" -> {
                channel = child(root, "channel");
                entries.addAll(children(root, "item"));
                if (channel == null && entries.isEmpty()) {
                    throw new FeedFormatException("The response is not a feed");
                }
            }
            case "feed" -> {
                atom = true;
                channel = root;
                entries.addAll(children(root, "entry"));
            }
            default -> throw new FeedFormatException("The response is not a feed");
        }

        if (!endsWithClosingRoot(text, rootName)) {
            cut = true;
            warnings.add("The feed is cut off: its root element is not closed");
        }

        String feedTitle = channel == null ? "" : textOf(child(channel, "title"), MAX_TITLE_CHARS);
        String feedLanguage = channel == null ? null : language(channel, root);

        Map<String, FeedItem> items = new LinkedHashMap<>();
        for (Element entry : entries) {
            if (entry.endSourceRange().isImplicit()) {
                cut = true;
                warnings.add("An entry that is not closed was skipped");
                continue;
            }
            if (items.size() >= MAX_ITEMS) {
                cut = true;
                warnings.add("Only the first " + MAX_ITEMS + " entries were read");
                break;
            }
            FeedItem item = item(entry, atom, feedUrl, feedLanguage, now);
            if (item == null) {
                warnings.add("An entry without id, link, title or summary was skipped");
                continue;
            }
            items.putIfAbsent(item.itemKey(), item);
        }
        return new ParsedFeed(feedTitle, feedLanguage, List.copyOf(items.values()), !cut, List.copyOf(warnings));
    }

    private static FeedItem item(Element entry, boolean atom, String feedUrl, String feedLanguage, Instant now) {
        String title = textOf(child(entry, "title"), MAX_TITLE_CHARS);
        String summary = atom
                ? textOf(child(entry, "summary"), MAX_SUMMARY_CHARS)
                : textOf(child(entry, "description", "summary"), MAX_SUMMARY_CHARS);

        String id = rawText(child(entry, atom ? "id" : "guid"));
        if (id.isEmpty() && !atom) {
            id = entry.hasAttr("rdf:about") ? entry.attr("rdf:about") : entry.attr("about");
        }
        id = id.strip();

        String url = link(entry, atom, feedUrl);
        String rawPublished = rawText(atom ? child(entry, "published", "issued") : child(entry, "pubdate", "date", "published")).strip();
        String rawUpdated = rawText(child(entry, "updated", "modified")).strip();

        String key;
        if (!id.isEmpty()) {
            key = bounded(id);
        } else if (url != null) {
            key = bounded(CrawlUrls.canonicalize(url));
        } else if (!title.isEmpty() || !rawPublished.isEmpty()) {
            key = "hash:" + ContentHashes.sha256(part(title) + part(rawPublished));
        } else if (!summary.isEmpty()) {
            key = "hash:" + ContentHashes.sha256(part(summary));
        } else {
            return null;
        }

        String contentHash = ContentHashes
                .sha256(part(title) + part(summary) + part(url == null ? null : CrawlUrls.canonicalize(url)));
        String language = language(entry, entry);
        return new FeedItem(key, title, url, summary, notInFuture(rawPublished, now), notInFuture(rawUpdated, now), categories(entry),
                language != null ? language : feedLanguage, contentHash);
    }

    private static String bounded(String id) {
        // Control characters are dropped, so an id cannot smuggle one into a log.
        String cleaned = id.length() <= MAX_KEY_CHARS ? FeedText.clean(id, MAX_KEY_CHARS) : "";
        // An id that cleaning changed keeps its own identity: two that differ only in
        // what was removed are still two items.
        return cleaned.isEmpty() || !cleaned.equals(id) ? "sha256:" + ContentHashes.sha256(id) : cleaned;
    }

    private static String part(String value) {
        return value == null ? "-;" : value.length() + ":" + value + ";";
    }

    private static Instant notInFuture(String raw, Instant now) {
        Instant parsed = FeedDates.parse(raw);
        return parsed == null || parsed.isAfter(now.plus(FUTURE_TOLERANCE)) ? null : parsed;
    }

    private static List<String> categories(Element entry) {
        Set<String> found = new LinkedHashSet<>();
        for (Element candidate : entry.children()) {
            String name = localName(candidate);
            if (!name.equals("category") && !name.equals("subject")) {
                continue;
            }
            String value = candidate.hasAttr("label") ? candidate.attr("label") : candidate.attr("term");
            if (value.isEmpty()) {
                value = rawText(candidate);
            }
            String cleaned = FeedText.fromHtml(value, MAX_CATEGORY_CHARS);
            if (!cleaned.isEmpty()) {
                found.add(cleaned);
                if (found.size() >= MAX_CATEGORIES) {
                    break;
                }
            }
        }
        return List.copyOf(found);
    }

    private static String language(Element holder, Element attributeHolder) {
        String value = rawText(child(holder, "language")).strip();
        if (value.isEmpty()) {
            value = attributeHolder.attr("xml:lang").strip();
        }
        return value.length() <= 35 && LANGUAGE.matcher(value).matches() ? value : null;
    }

    // ----------------------------------------------------------------- links

    private static String link(Element entry, boolean atom, String feedUrl) {
        if (!atom) {
            for (Element candidate : links(entry)) {
                if (!rawText(candidate).isBlank()) {
                    String resolved = resolve(candidate, rawText(candidate), feedUrl);
                    if (resolved != null) {
                        return resolved;
                    }
                }
            }
        }
        // Atom links, preferring the web page over other representations.
        String fallback = null;
        for (Element candidate : links(entry)) {
            String rel = candidate.attr("rel");
            if (!(rel.isEmpty() || rel.equals("alternate"))) {
                continue;
            }
            String resolved = resolve(candidate, candidate.attr("href"), feedUrl);
            if (resolved == null) {
                continue;
            }
            String type = candidate.attr("type");
            if (type.isEmpty() || type.toLowerCase(Locale.ROOT).contains("html")) {
                return resolved;
            }
            if (fallback == null) {
                fallback = resolved;
            }
        }
        if (fallback != null || atom) {
            return fallback;
        }
        // A guid is a permalink unless it says otherwise.
        Element guid = child(entry, "guid");
        if (guid != null && !"false".equalsIgnoreCase(guid.attr("isPermaLink"))) {
            String value = rawText(guid).strip();
            if (CrawlUrls.isHttpScheme(value)) {
                return resolve(guid, value, feedUrl);
            }
        }
        return null;
    }

    /** The entry's link elements, unprefixed ones first; the sort is stable. */
    private static List<Element> links(Element entry) {
        List<Element> links = new ArrayList<>(children(entry, "link"));
        links.sort(Comparator.comparing(candidate -> !candidate.tagName().equalsIgnoreCase("link")));
        return links;
    }

    /**
     * An absolute http or https URL without credentials or fragment, or null.
     * Honours {@code xml:base} on the element and its ancestors.
     */
    private static String resolve(Element element, String reference, String feedUrl) {
        String ref = reference == null ? "" : reference.strip();
        if (ref.isEmpty() || ref.length() > MAX_URL_CHARS
                || ref.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT)) {
            return null;
        }
        List<String> bases = new ArrayList<>();
        for (Element current = element; current != null; current = current.parent()) {
            if (current.hasAttr("xml:base")) {
                bases.add(0, current.attr("xml:base").strip());
            }
        }
        URI base = uri(feedUrl);
        for (String next : bases) {
            URI resolved = base == null ? null : resolveAgainst(base, next);
            base = resolved == null ? base : resolved;
        }
        URI resolved = base == null ? uri(ref) : resolveAgainst(base, ref);
        if (resolved == null || !CrawlUrls.isHttpScheme(resolved.toString()) || resolved.getRawAuthority() == null
                || resolved.getRawUserInfo() != null) {
            return null;
        }
        String url = resolved.toString();
        return url.length() <= MAX_URL_CHARS && CrawlUrls.host(url).isPresent() ? url : null;
    }

    private static URI resolveAgainst(URI base, String reference) {
        URI ref = uri(reference);
        if (ref == null) {
            return null;
        }
        // URI.resolve drops the last path segment for a reference that is a query only.
        if (ref.getScheme() == null && ref.getRawAuthority() == null && ref.getRawPath() != null && ref.getRawPath().isEmpty()
                && ref.getRawQuery() != null) {
            String withoutQuery = base.toString();
            int query = withoutQuery.indexOf('?');
            return URI.create((query < 0 ? withoutQuery : withoutQuery.substring(0, query)) + "?" + ref.getRawQuery());
        }
        // URI.resolve drops the slash when the base has no path at all.
        URI rooted = base.getRawPath() != null && base.getRawPath().isEmpty() ? base.resolve("/") : base;
        return rooted.resolve(ref);
    }

    private static URI uri(String url) {
        String fetchable = CrawlUrls.fetchable(url);
        try {
            return fetchable.isEmpty() ? null : URI.create(fetchable);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ----------------------------------------------------------------- xml

    /**
     * The first direct child with one of these names, unprefixed ones first; the
     * names are in order of preference.
     */
    private static Element child(Element parent, String... names) {
        for (String name : names) {
            for (Element candidate : parent.children()) {
                if (candidate.tagName().equalsIgnoreCase(name)) {
                    return candidate;
                }
            }
        }
        for (String name : names) {
            for (Element candidate : parent.children()) {
                if (localName(candidate).equals(name)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> found = new ArrayList<>();
        for (Element candidate : parent.children()) {
            if (localName(candidate).equals(name)) {
                found.add(candidate);
            }
        }
        return found;
    }

    private static String localName(Element element) {
        String name = element.tagName();
        int colon = name.indexOf(':');
        return (colon >= 0 ? name.substring(colon + 1) : name).toLowerCase(Locale.ROOT);
    }

    /** Text, CDATA or, for unescaped markup such as Atom xhtml, the markup. */
    private static String rawText(Element element) {
        if (element == null) {
            return "";
        }
        return element.childrenSize() == 0 ? element.wholeText() : element.html();
    }

    private static String textOf(Element element, int max) {
        // Atom's type="text" is plain text: "<video>" in it is a word, not a tag.
        // Untyped text is read as HTML, as many feeds send markup without saying so.
        boolean plain = element != null && element.childrenSize() == 0 && "text".equalsIgnoreCase(element.attr("type"));
        return plain ? FeedText.clean(element.wholeText(), max) : FeedText.fromHtml(rawText(element), max);
    }

    /** As the crawler's sitemap check: only comments and the like may follow. */
    private static boolean endsWithClosingRoot(String text, String root) {
        int end = text.length();
        while (true) {
            while (end > 0 && (Character.isWhitespace(text.charAt(end - 1)) || text.charAt(end - 1) == 0)) {
                end--;
            }
            if (end >= 3 && text.startsWith("-->", end - 3)) {
                end = text.lastIndexOf("<!--", end - 3);
            } else if (end >= 2 && text.startsWith("?>", end - 2)) {
                end = text.lastIndexOf("<?", end - 2);
            } else {
                break;
            }
            if (end < 0) {
                return false;
            }
        }
        if (end == 0 || text.charAt(end - 1) != '>') {
            return false;
        }
        int open = text.lastIndexOf('<', end - 1);
        if (open < 0) {
            return false;
        }
        String tag = text.substring(open + 1, end - 1).strip();
        String name;
        if (tag.startsWith("/")) {
            name = tag.substring(1).strip();
        } else if (tag.endsWith("/")) {
            name = tag.substring(0, tag.length() - 1).strip().split("\\s+", 2)[0];
        } else {
            return false;
        }
        int colon = name.indexOf(':');
        return (colon >= 0 ? name.substring(colon + 1) : name).equalsIgnoreCase(root);
    }

    // ----------------------------------------------------------------- bytes

    /**
     * Decompresses at most {@link #MAX_DECOMPRESSED_BYTES}. A stream that breaks
     * off keeps what came before.
     *
     * @return whether something is missing
     */
    private static boolean gunzip(byte[] body, ByteArrayOutputStream out, Set<String> warnings) throws FeedFormatException {
        byte[] buffer = new byte[8192];
        try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            while (out.size() < MAX_DECOMPRESSED_BYTES) {
                int read = in.read(buffer, 0, Math.min(buffer.length, MAX_DECOMPRESSED_BYTES - out.size()));
                if (read < 0) {
                    return false;
                }
                out.write(buffer, 0, read);
            }
            if (in.read() < 0) {
                return false;
            }
            warnings.add("The decompressed feed is larger than the limit and was cut");
            return true;
        } catch (IOException e) {
            if (out.size() == 0) {
                throw new FeedFormatException("The compressed response could not be read");
            }
            warnings.add("The compressed response is cut off or damaged");
            return true;
        }
    }

    /**
     * A byte-order mark wins. Otherwise UTF-8 for non-ASCII bytes that are valid
     * UTF-8, whatever is named; else the header's charset, else the XML
     * declaration's, else UTF-8 — the first that decodes without error.
     */
    private static String decode(byte[] bytes, String headerCharset, Set<String> warnings) {
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb && (bytes[2] & 0xff) == 0xbf) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && ((bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xff) == 0xff
                || (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xfe)) {
            return new String(bytes, StandardCharsets.UTF_16);
        }
        Matcher declaration = XML_ENCODING
                .matcher(new String(bytes, 0, Math.min(bytes.length, 200), StandardCharsets.ISO_8859_1));
        Charset header = charset(headerCharset);
        Charset declared = declaration.find() ? charset(declaration.group(1)) : null;

        Set<Charset> candidates = new LinkedHashSet<>();
        // Non-ASCII bytes that are valid UTF-8 are practically never anything else,
        // whereas a single-byte charset named wrongly would decode them without error.
        // Pure ASCII is left to the named charset (ISO-2022 is all ASCII bytes).
        if (hasNonAscii(bytes)) {
            candidates.add(StandardCharsets.UTF_8);
        }
        if (header != null) {
            candidates.add(header);
        }
        if (declared != null) {
            candidates.add(declared);
        }
        candidates.add(StandardCharsets.UTF_8);
        for (Charset candidate : candidates) {
            if (decodes(bytes, candidate)) {
                return new String(bytes, candidate);
            }
        }
        warnings.add("Some characters could not be decoded");
        return new String(bytes, header != null ? header : declared != null ? declared : StandardCharsets.UTF_8);
    }

    private static boolean hasNonAscii(byte[] bytes) {
        for (byte value : bytes) {
            if (value < 0) {
                return true;
            }
        }
        return false;
    }

    /** Strictly, except that a character cut off at the very end is accepted. */
    private static boolean decodes(byte[] bytes, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        CharBuffer out = CharBuffer.allocate(8192);
        while (true) {
            var result = decoder.decode(in, out, false);
            if (result.isError()) {
                return false;
            }
            if (result.isUnderflow()) {
                return true;
            }
            out.clear();
        }
    }

    private static Charset charset(String name) {
        try {
            return name != null && Charset.isSupported(name) ? Charset.forName(name) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
