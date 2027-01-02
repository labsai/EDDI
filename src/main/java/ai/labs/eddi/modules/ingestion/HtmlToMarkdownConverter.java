/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.extract.BoundedHtml;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBudget;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Converts HTML into Markdown suitable for embedding.
 *
 * <p>
 * Derived from the draft by nic (christoph.niederer99@gmail.com) in
 * <a href="https://github.com/labsai/EDDI/pull/529">PR #529</a>. The walk and
 * its element handling are theirs; this version fixes the defects listed in
 * HtmlToMarkdownConverterSalvageTest and adds the depth cap.
 *
 * <p>
 * This is tuned for retrieval, not for round-tripping a document: it keeps the
 * structure that carries meaning (headings, lists, tables, code, link text) and
 * drops the chrome that pollutes a vector store (navigation, cookie banners,
 * buttons, decorative images). Markdown — rather than flat text — is what lets
 * a later chunker split on heading boundaries and record which section a
 * passage came from.
 *
 * <p>
 * A hand-written walker is deliberate. The obvious alternative, a general
 * HTML→Markdown library, optimises for fidelity to the source document, while
 * ingestion wants the opposite: aggressive removal of everything a reader would
 * skip. jsoup is already on the classpath for exactly this kind of work.
 *
 * <h2>Boilerplate handling</h2>
 * <p>
 * Noise is removed by selector, then the walk is scoped to
 * {@code main}/{@code article} when the page offers one. Note that
 * {@code header} is only stripped at page level: most documentation themes put
 * the page title inside <code>&lt;article&gt;&lt;header&gt;&lt;h1&gt;</code>,
 * and stripping every {@code header} deleted it. A {@code form} goes unless it
 * holds the page ({@link PageForms}).
 */
@ApplicationScoped
public class HtmlToMarkdownConverter {

    /** Fallback cap when a caller does not specify one. */
    private static final int DEFAULT_MAX_LENGTH = 100_000;

    /**
     * How deep the walk will go before it stops descending.
     *
     * <p>
     * The walk is recursive and the HTML comes from third parties, so its depth is
     * bounded here and not by what the page holds. Real documents are nowhere near
     * this deep.
     */
    private static final int MAX_DEPTH = 200;

    /**
     * How many prefixing containers — blockquotes, and list items whose content is
     * re-indented — stack before deeper ones are written in place, without their
     * {@code > } or indent.
     *
     * <p>
     * Each renders its content into a buffer of its own and copies every line out
     * of it behind a prefix, and the {@link Walk} budgets count source text and
     * elements, not prefixes. With this cap every line is copied at most this many
     * times. An embedding gains nothing from a ninth level of markers.
     */
    private static final int MAX_PREFIXED_NESTING = 8;

    /**
     * How many elements one conversion visits before it stops. A walk that visits
     * each element once stays far below this on any real page; it exists so that a
     * shape nobody anticipated degrades into a truncated document instead of a
     * stalled worker. See {@link Walk}.
     */
    static final int MAX_ELEMENTS = 1_000_000;

    /** See {@link #mainHeadings}. Real pages do not nest an {@code h1} at all. */
    private static final int MAX_ENCLOSING_HEADINGS = 8;

    /** Text written, as a multiple of the character cap, before the walk stops. */
    private static final long TEXT_BUDGET_FACTOR = 2;
    private static final long TEXT_BUDGET_SLACK = 10_000;

    private static final Logger LOGGER = Logger.getLogger(HtmlToMarkdownConverter.class);

    /**
     * Page furniture that never carries retrievable meaning. Deliberately
     * selector-based rather than a text-density heuristic: predictable, and good
     * enough once the walk is scoped to {@code main}/{@code article}.
     *
     * <p>
     * {@code header} is NOT here — see the class Javadoc. It is removed separately,
     * and only at page level. Neither is {@code form}: most are furniture, but one
     * can hold the whole page, which {@link PageForms} tells apart.
     */
    private static final String NOISE_SELECTOR = String.join(", ",
            "script", "style", "noscript", "template", "iframe", "svg", "canvas",
            "nav", "footer", "aside", "button", "dialog",
            "progress", "meter", "datalist",
            "[role=navigation]", "[role=banner]", "[role=contentinfo]", "[role=complementary]",
            "[role=search]", "[aria-hidden=true]",
            ".sidebar", ".site-header", ".site-footer", ".breadcrumb", ".breadcrumbs",
            ".cookie-banner", ".cookie-consent", ".skip-link");

    /**
     * Elements whose content a browser shows only when it cannot show the element
     * itself. Pages only: many mail clients play no media and show that content. An
     * {@code object} without data shows its content everywhere.
     */
    private static final String MEDIA_SELECTOR = "video, audio, object[data~=\\S]";

    /**
     * Page-level header only. {@code body > header} catches the site banner while
     * leaving {@code article > header} — which usually holds the title — intact.
     *
     * <p>
     * Deliberately not {@code body > div > header}. A content wrapper is often a
     * direct child of body, and its own <code>&lt;header&gt;</code> holds the
     * page's <code>&lt;h1&gt;</code>; removing it here dropped that heading before
     * the wrapper was even chosen as the root. Site banners nested in a div are
     * covered by {@code [role=banner]} and {@code .site-header} in
     * {@link #NOISE_SELECTOR}, which name what they are instead of guessing from
     * depth.
     */
    private static final String PAGE_HEADER_SELECTOR = "body > header";

    /**
     * Where a page's real content usually lives, most specific first — and read in
     * that order.
     *
     * <p>
     * As one comma-separated selector it was not: {@code selectFirst} answers in
     * document order, so a page with a {@code <div class="content">} wrapper above
     * its {@code <main>} was rooted at the wrapper, which is the less specific
     * match. Each entry is now tried in turn.
     */
    private static final List<String> MAIN_CONTENT_SELECTORS = List.of("main", "article", "#content", "#main", ".content", ".main-content");

    /**
     * Whether this converter handles the given MIME type.
     */
    public boolean supports(String contentType) {
        if (contentType == null) {
            return false;
        }
        String normalized = contentType.toLowerCase();
        return normalized.contains("html") || normalized.contains("xhtml");
    }

    /**
     * Converts raw HTML to Markdown.
     *
     * @param html
     *            raw HTML; null or blank yields an empty string
     * @param baseUrl
     *            base for resolving relative links, may be null
     * @param maxLength
     *            character cap; a non-positive value falls back to
     *            {@value #DEFAULT_MAX_LENGTH}
     */
    public String convert(String html, String baseUrl, int maxLength) {
        if (html == null || html.isBlank()) {
            return "";
        }
        Document doc = Jsoup.parse(html);
        // Page mode is conservative: script reveals what a page hides with
        // display:none, hidden or opacity (accordions, tabs, "read more"), and that
        // is content a knowledge base wants. Only comments, 1px text, transparent
        // text and explicitly same-coloured text go.
        HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.PAGE);
        return convertDocument(doc, baseUrl, maxLength, true);
    }

    /**
     * {@link #convert(String, String, int)} for a page or file nobody vouches for:
     * stopped once {@code budget} is spent, and parsed into a tree of bounded size
     * ({@link BoundedHtml}).
     *
     * @throws UnreadableDocumentException
     *             when it takes too long or too much memory
     */
    public String convert(String html, String baseUrl, int maxLength, ExtractionBudget budget) {
        if (html == null || html.isBlank()) {
            return "";
        }
        Document doc = BoundedHtml.parse(html, budget);
        HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.PAGE);
        budget.check();
        String markdown = convertDocument(doc, baseUrl, maxLength, true);
        budget.check();
        return markdown;
    }

    /**
     * Converts the HTML body of an e-mail.
     *
     * <p>
     * The same walk as {@link #convert(String, String, int)}, with four differences
     * that follow from mail being written by a stranger rather than published as a
     * page: the hidden-content pass runs in its strict
     * {@link HiddenContentFilter.Mode#MAIL} mode — mail runs no script, so
     * {@code display:none} and the like are never revealed, and the white
     * background and black text every mail client renders on are assumed; the walk
     * is not scoped to {@code main}/{@code article}, since a mail template's
     * "content" wrapper does not make the greeting above it chrome; the content of
     * {@code video}, {@code audio} and {@code object} stays; and the
     * {@code <title>}, which mail clients never show, is not emitted.
     *
     * @param html
     *            the mail's HTML part, already stripped of quoted history if the
     *            caller wants that
     * @param maxLength
     *            character cap; non-positive falls back to the default
     */
    public String convertMail(String html, int maxLength) {
        if (html == null || html.isBlank()) {
            return "";
        }
        return convertMail(Jsoup.parse(html), maxLength, new HtmlWork());
    }

    /**
     * {@link #convertMail(String, int)} on an already parsed document, which it
     * modifies.
     *
     * @param work
     *            what is left for all HTML of the mail together
     */
    public String convertMail(Document doc, int maxLength, HtmlWork work) {
        HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.MAIL, work);
        return convertDocument(doc, null, maxLength, false);
    }

    private String convertDocument(Document doc, String baseUrl, int maxLength, boolean page) {
        int cap = maxLength > 0 ? maxLength : DEFAULT_MAX_LENGTH;

        List<Element> noise = new ArrayList<>(doc.select(PAGE_HEADER_SELECTOR));
        noise.addAll(doc.select(NOISE_SELECTOR));
        if (page) {
            noise.addAll(doc.select(MEDIA_SELECTOR));
        }
        noise.addAll(PageForms.removable(doc.body(), noise));
        HtmlNodes.removeAll(noise);

        Element root = doc.body();
        if (root == null) {
            return "";
        }

        if (page) {
            Element main = firstMatch(doc);
            if (main != null) {
                root = main;
            }
        }

        String title = page ? doc.title() : null;
        StringBuilder markdown = new StringBuilder();
        if (title != null && !title.isBlank() && !containsTitle(root, title)) {
            markdown.append("# ").append(escapeMarkdown(title)).append("\n\n");
        }

        markdown.append(render(root, baseUrl, cap));

        String result = collapseBlankLines(markdown.toString()).trim();
        if (result.length() > cap) {
            // The notice counts against the cap. Appending it afterwards returned
            // more characters than the caller asked for — WebScraperTool passes
            // 5000 precisely because that is what it can afford to hold.
            String notice = "\n\n[Content truncated - exceeded " + cap + " character limit]";
            // Unless the cap is too small to hold the notice and anything else,
            // in which case the notice is dropped rather than served instead of
            // the content: a caller that asks for 11 characters wants 11
            // characters of document, not 51 characters of apology.
            boolean roomForNotice = cap - notice.length() > 0;
            int room = roomForNotice ? cap - notice.length() : cap;
            // Never cut between the halves of a surrogate pair: a lone half is not
            // valid text, and some embedding providers reject the whole request.
            int end = Character.isHighSurrogate(result.charAt(room - 1)) ? room - 1 : room;
            result = result.substring(0, end) + (roomForNotice ? notice : "");
        }
        return result;
    }

    /**
     * The content of {@code root}, not yet cut to {@code cap}: at most about twice
     * as long, see {@link Walk}.
     */
    StringBuilder render(Element root, String baseUrl, int cap) {
        StringBuilder markdown = new StringBuilder();
        convertElement(root, markdown, new Walk(baseUrl, cap), 0);
        return markdown;
    }

    /** Converts with the default length cap. */
    public String convert(String html, String baseUrl) {
        return convert(html, baseUrl, DEFAULT_MAX_LENGTH);
    }

    private boolean containsTitle(Element root, String title) {
        for (Element h1 : mainHeadings(root)) {
            if (h1.text().trim().equals(title.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every {@code h1}, but none within more than {@link #MAX_ENCLOSING_HEADINGS}
     * others: the text of a heading holds the text of those within it, so each
     * level reads the innermost once more.
     */
    private static List<Element> mainHeadings(Element root) {
        List<Element> headings = new ArrayList<>();
        NodeTraversor.traverse(new NodeVisitor() {
            private int open;

            @Override
            public void head(Node node, int depth) {
                if (node.nameIs("h1") && open++ <= MAX_ENCLOSING_HEADINGS) {
                    headings.add((Element) node);
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (node.nameIs("h1")) {
                    open--;
                }
            }
        }, root);
        return headings;
    }

    private void convertElement(Element element, StringBuilder output, Walk walk, int depth) {
        if (!walk.visit()) {
            return;
        }
        if (depth > MAX_DEPTH) {
            // Stop descending rather than overflowing the stack. The text below is
            // still collected, just without further structure.
            appendFlattened(output, element, walk);
            return;
        }
        String tagName = element.tagName().toLowerCase();

        switch (tagName) {
            case "h1" -> appendHeading(output, element, 1, walk, depth);
            case "h2" -> appendHeading(output, element, 2, walk, depth);
            case "h3" -> appendHeading(output, element, 3, walk, depth);
            case "h4" -> appendHeading(output, element, 4, walk, depth);
            case "h5" -> appendHeading(output, element, 5, walk, depth);
            case "h6" -> appendHeading(output, element, 6, walk, depth);
            case "p" -> appendParagraph(output, element, walk, depth);
            case "pre" -> appendPreBlock(output, element, walk);
            case "blockquote" -> appendBlockquote(output, element, walk, depth);
            case "ul" -> appendList(output, element, walk, false, depth);
            case "ol" -> appendList(output, element, walk, true, depth);
            case "dl" -> appendDefinitionList(output, element, walk, depth);
            case "table" -> appendTable(output, element, walk, depth);
            case "details" -> appendDetails(output, element, walk, depth);
            case "figure" -> appendFigure(output, element, walk, depth);
            case "hr" -> {
                output.append("\n---\n\n");
                walk.chargeMarkup(6);
                walk.chargeLines(1);
            }
            case "br" -> {
                output.append("\n");
                walk.chargeLines(1);
            }
            // Block containers: a separator is required, otherwise adjacent blocks
            // run together and "<div>Hello</div><div>World</div>" embeds as
            // "HelloWorld" — a real defect for div-soup pages.
            case "div", "section", "article", "main", "body", "li", "dd", "dt", "header", "form" ->
                appendBlock(output, element, walk, depth);
            case "span", "label", "small", "time", "cite", "abbr" -> appendInline(output, element, walk, depth);
            case "a" -> appendLink(output, element, walk);
            case "img" -> appendImage(output, element, walk);
            case "strong", "b" -> appendInlineFormatted(output, element, walk, "**", depth);
            case "em", "i" -> appendInlineFormatted(output, element, walk, "*", depth);
            case "code" -> appendInlineCode(output, walk.charge(element.text()), walk);
            case "del", "s", "strike" -> appendInlineFormatted(output, element, walk, "~~", depth);
            case "sub" -> appendInlineFormatted(output, element, walk, "~", depth);
            case "sup" -> appendInlineFormatted(output, element, walk, "^", depth);
            default -> appendChildren(output, element, walk, depth);
        }
    }

    /**
     * Appends a block container's children, guaranteeing a line break on each side
     * so neighbouring blocks stay separate words.
     */
    private void appendBlock(StringBuilder output, Element element, Walk walk, int depth) {
        int before = output.length();
        StringBuilder inner = new StringBuilder();
        appendChildren(inner, element, walk, depth + 1);

        String content = inner.toString();
        if (content.isBlank()) {
            return;
        }
        if (before > 0 && !endsWithNewline(output)) {
            output.append("\n");
        }
        output.append(content);
        walk.chargeLines(1);
        if (!endsWithNewline(output)) {
            output.append("\n");
        }
    }

    private static boolean endsWithNewline(StringBuilder sb) {
        return sb.length() == 0 || sb.charAt(sb.length() - 1) == '\n';
    }

    private void appendChildren(StringBuilder output, Element element, Walk walk, int depth) {
        for (Node child : element.childNodes()) {
            if (child instanceof TextNode textNode) {
                appendText(output, textNode, walk);
            } else if (child instanceof Element childElement) {
                convertElement(childElement, output, walk, depth + 1);
            }
        }
    }

    private void appendHeading(StringBuilder output, Element element, int level, Walk walk, int depth) {
        output.append("\n").append("#".repeat(level)).append(" ");
        walk.chargeMarkup(level + 4);
        walk.chargeLines(1);
        appendInline(output, element, walk, depth + 1);
        output.append("\n\n");
    }

    private void appendParagraph(StringBuilder output, Element element, Walk walk, int depth) {
        output.append("\n");
        walk.chargeLines(1);
        appendInline(output, element, walk, depth + 1);
        output.append("\n\n");
    }

    /** A longer name after {@code language-} is no language. */
    private static final int MAX_LANGUAGE_LENGTH = 50;

    private void appendPreBlock(StringBuilder output, Element element, Walk walk) {
        output.append("\n```");
        walk.chargeMarkup(11);

        Element code = element.selectFirst("code");
        Element source = code != null ? code : element;
        if (code != null) {
            String lang = extractLanguage(code.className());
            if (!lang.isBlank() && lang.length() <= MAX_LANGUAGE_LENGTH) {
                walk.chargeMarkup(lang.length());
                output.append(lang);
            }
        }
        // wholeText preserves the newlines inside a code block; text() collapses
        // them, which turned every multi-line sample into one unreadable line.
        String text = stripTrailingNewline(walk.charge(source.wholeText()));
        walk.chargeLines(3 + text.chars().filter(c -> c == '\n').count());
        output.append("\n").append(text);
        output.append("\n```\n\n");
    }

    /**
     * The text without its trailing line breaks, copied once.
     *
     * <p>
     * Not one {@code substring} for each break: that copies the remaining text
     * every time.
     */
    static String stripTrailingNewline(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return end == text.length() ? text : text.substring(0, end);
    }

    private String extractLanguage(String classAttr) {
        if (classAttr == null || classAttr.isBlank()) {
            return "";
        }
        for (String cls : classAttr.split("\\s+")) {
            String lower = cls.toLowerCase();
            if (lower.startsWith("language-")) {
                return lower.substring("language-".length());
            }
            if (lower.startsWith("lang-")) {
                return lower.substring("lang-".length());
            }
        }
        return "";
    }

    private void appendBlockquote(StringBuilder output, Element element, Walk walk, int depth) {
        if (walk.prefixNesting >= MAX_PREFIXED_NESTING) {
            // Past the cap the quote keeps its content and loses its marker, written
            // in place rather than through a buffer of its own.
            appendInPlace(output, element, walk, depth);
            return;
        }
        StringBuilder inner = new StringBuilder();
        walk.enterPrefix("> ".length());
        appendChildren(inner, element, walk, depth + 1);
        walk.leavePrefix("> ".length());

        output.append("\n");
        for (String line : inner.toString().split("\\r?\\n")) {
            if (!line.isBlank()) {
                output.append("> ").append(line.trim()).append("\n");
            }
        }
        output.append("\n");
    }

    private void appendList(StringBuilder output, Element element, Walk walk, boolean ordered, int depth) {
        appendList(output, element, walk, ordered, depth, 0);
    }

    /**
     * A list, indenting nested levels as it writes them.
     *
     * <p>
     * The indent is written directly, so each item is written once. Rendering a
     * nested list into its own buffer and re-indenting every line of it would copy
     * the whole subtree once per level.
     *
     * @param indentLevel
     *            how deep this list is nested, in list levels rather than in
     *            elements
     */
    private void appendList(StringBuilder output, Element element, Walk walk, boolean ordered, int depth,
                            int indentLevel) {

        if (indentLevel > 0 && !walk.visit()) {
            // A nested list arrives here directly rather than through
            // convertElement, so it is charged to the budget here.
            return;
        }
        if (depth > MAX_DEPTH) {
            // A nested list recurses here directly, never through convertElement, so
            // it needs the same bound.
            appendFlattened(output, element, walk);
            return;
        }
        if (indentLevel == 0) {
            output.append("\n");
        }
        // Capped like the other prefixes (MAX_PREFIXED_NESTING): the indent is written
        // in front of every item, and the text budget of the walk does not count it.
        String indent = "    ".repeat(Math.min(indentLevel, MAX_PREFIXED_NESTING));
        int number = 1;
        for (Element item : element.children()) {
            if (!item.tagName().equalsIgnoreCase("li")) {
                continue;
            }
            if (!walk.visit()) {
                // An item is an element too, and one written here never passes through
                // convertElement: count it, or a page of empty items escapes the budget.
                break;
            }

            String marker = ordered ? number + "." : "-";
            int itemStart = output.length();
            output.append(indent).append(marker).append(" ");
            int contentStart = output.length();
            List<Element> nestedLists = new ArrayList<>();
            if (walk.prefixNesting < MAX_PREFIXED_NESTING) {
                // The item's own content, without its directly nested lists: the only
                // thing that needs re-indenting. A list nested through another element
                // (li > div > ul) is part of it, hence the cap.
                StringBuilder itemContent = new StringBuilder();
                String prefix = indent + "    ";
                walk.enterPrefix(prefix.length());
                appendItemContent(itemContent, item, nestedLists, walk, depth);
                walk.leavePrefix(prefix.length());
                output.append(itemContent.toString().trim().replace("\n", "\n" + prefix)).append("\n");
            } else {
                appendItemContent(output, item, nestedLists, walk, depth);
                if (!endsWithNewline(output)) {
                    output.append("\n");
                }
            }
            if (nestedLists.isEmpty() && output.substring(contentStart).isBlank()) {
                // An item that renders nothing is dropped, marker and all: it adds no
                // text to embed, only output a page of empty items could multiply.
                output.setLength(itemStart);
            } else {
                // The prefix of an item that stays is output like text, and charged
                // like it. Not before the item is known to stay: empty items would then
                // spend a small cap before the content that follows them.
                walk.chargeMarkup(indent.length() + marker.length() + 1);
            }

            for (Element nested : nestedLists) {
                appendList(output, nested, walk, nested.tagName().equalsIgnoreCase("ol"), depth + 1,
                        indentLevel + 1);
            }
            number++;
        }
        if (indentLevel == 0) {
            output.append("\n");
        }
    }

    /**
     * Writes a list item's content to {@code output}, collecting its directly
     * nested lists into {@code nestedLists} instead.
     */
    private void appendItemContent(StringBuilder output, Element item, List<Element> nestedLists, Walk walk,
                                   int depth) {
        for (Node child : item.childNodes()) {
            if (child instanceof TextNode textNode) {
                appendText(output, textNode, walk);
            } else if (child instanceof Element childElement) {
                String childTag = childElement.tagName().toLowerCase();
                if (childTag.equals("ul") || childTag.equals("ol")) {
                    nestedLists.add(childElement);
                } else {
                    convertElement(childElement, output, walk, depth + 1);
                }
            }
        }
    }

    /**
     * A block's children written straight into {@code output}, on lines of their
     * own: {@link #appendBlock} without its buffer, for a container past
     * {@link #MAX_PREFIXED_NESTING}.
     */
    private void appendInPlace(StringBuilder output, Element element, Walk walk, int depth) {
        if (!endsWithNewline(output)) {
            output.append("\n");
        }
        appendChildren(output, element, walk, depth + 1);
        if (!endsWithNewline(output)) {
            output.append("\n");
        }
    }

    /**
     * <code>&lt;dl&gt;</code> as a term/definition list. Without this the terms and
     * their definitions ran together into one unreadable line.
     */
    private void appendDefinitionList(StringBuilder output, Element element, Walk walk, int depth) {
        output.append("\n");
        appendDefinitionItems(output, element, walk, depth, true);
        output.append("\n");
    }

    /**
     * The {@code dt} and {@code dd} children of {@code container}. HTML lets a
     * {@code dl} group each term with its definitions in a {@code div}, which many
     * documentation themes do; such a group is read for its own
     * {@code dt}/{@code dd} children, one level deep as HTML allows. It used to be
     * skipped, and with it every term and definition of the list.
     */
    private void appendDefinitionItems(StringBuilder output, Element container, Walk walk, int depth, boolean groupsAllowed) {
        for (Element child : container.children()) {
            String tag = child.tagName().toLowerCase();
            if (groupsAllowed && tag.equals("div")) {
                if (walk.visit()) {
                    appendDefinitionItems(output, child, walk, depth + 1, false);
                }
                continue;
            }
            StringBuilder inner = new StringBuilder();
            appendInline(inner, child, walk, depth + 1);
            String text = inner.toString().trim();
            if (text.isEmpty()) {
                continue;
            }
            walk.chargeMarkup(5);
            walk.chargeLines(1);
            if (tag.equals("dt")) {
                output.append("**").append(text).append("**\n");
            } else if (tag.equals("dd")) {
                output.append(": ").append(text).append("\n");
            }
        }
    }

    /** {@code <details>}: the summary is the label, the rest the content. */
    private void appendDetails(StringBuilder output, Element element, Walk walk, int depth) {
        // A direct child only. A descendant search found a nested <details>' summary
        // too, rendered it here and again where it sits — and a summary holding
        // another such structure doubled the work at every level.
        Element summary = firstChild(element, "summary");
        output.append("\n");
        if (summary != null) {
            StringBuilder label = new StringBuilder();
            appendInline(label, summary, walk, depth + 1);
            String labelText = label.toString().trim();
            if (!labelText.isEmpty()) {
                output.append("**").append(labelText).append("**\n\n");
                walk.chargeMarkup(6);
            }
        }
        for (Node child : element.childNodes()) {
            if (child instanceof Element childElement && !childElement.tagName().equalsIgnoreCase("summary")) {
                convertElement(childElement, output, walk, depth + 1);
            } else if (child instanceof TextNode textNode) {
                appendText(output, textNode, walk);
            }
        }
        output.append("\n");
    }

    /** {@code <figure>}: content followed by its caption in italics. */
    private void appendFigure(StringBuilder output, Element element, Walk walk, int depth) {
        // A direct child only, for the same reason as appendDetails' summary: a
        // nested caption was rendered both as this caption and in place.
        Element caption = firstChild(element, "figcaption");
        output.append("\n");
        for (Node child : element.childNodes()) {
            if (child instanceof Element childElement && !childElement.tagName().equalsIgnoreCase("figcaption")) {
                convertElement(childElement, output, walk, depth + 1);
            }
        }
        if (caption != null) {
            StringBuilder captionText = new StringBuilder();
            appendInline(captionText, caption, walk, depth + 1);
            String text = captionText.toString().trim();
            if (!text.isEmpty()) {
                if (!endsWithNewline(output)) {
                    output.append("\n");
                }
                output.append("*").append(text).append("*\n");
                walk.chargeMarkup(3);
            }
        }
        output.append("\n");
    }

    /**
     * A table, reading only the rows and cells that belong to it.
     *
     * <p>
     * {@code select("tr")} and {@code select("td, th")} are descendant searches:
     * they also returned the rows and cells of every table nested inside a cell,
     * each of which was then rendered again as part of the cell that holds it. A
     * table owns the {@code tr}s that are its children or children of its own
     * {@code thead}, {@code tbody} and {@code tfoot}, and a row owns its child
     * cells, so every cell is rendered once.
     */
    private void appendTable(StringBuilder output, Element element, Walk walk, int depth) {
        output.append("\n");

        List<Element> rows = new ArrayList<>();
        Element headerRow = null;
        for (Element child : element.children()) {
            String tag = child.tagName().toLowerCase();
            if (tag.equals("tr")) {
                rows.add(child);
            } else if (tag.equals("thead") || tag.equals("tbody") || tag.equals("tfoot")) {
                for (Element row : child.children()) {
                    if (row.tagName().equalsIgnoreCase("tr")) {
                        if (headerRow == null && tag.equals("thead")) {
                            headerRow = row;
                        }
                        rows.add(row);
                    }
                }
            }
        }
        if (headerRow == null && !rows.isEmpty()) {
            headerRow = rows.get(0);
        }

        if (headerRow != null) {
            List<Element> headers = cellsOf(headerRow);
            if (!headers.isEmpty()) {
                appendRow(output, headers, walk, depth);
                if (!walk.exhausted()) {
                    walk.chargeMarkup(6L * headers.size());
                    output.append("| ").append("--- | ".repeat(headers.size())).append("\n");
                }
            }
        }

        for (Element row : rows) {
            if (row == headerRow) {
                continue;
            }
            if (walk.exhausted()) {
                break;
            }
            List<Element> cells = cellsOf(row);
            if (!cells.isEmpty()) {
                appendRow(output, cells, walk, depth);
            }
        }

        output.append("\n");
    }

    private static List<Element> cellsOf(Element row) {
        List<Element> cells = new ArrayList<>();
        for (Element child : row.children()) {
            String tag = child.tagName().toLowerCase();
            if (tag.equals("td") || tag.equals("th")) {
                cells.add(child);
            }
        }
        return cells;
    }

    /**
     * A row, with each cell rendered the way the same content would be rendered
     * anywhere else.
     *
     * <p>
     * {@code cell.text()} kept the words and dropped everything that carries
     * meaning: a link's destination, an image's alt text, inline code, emphasis,
     * and the line breaks a <code>&lt;br&gt;</code> stands for. A table is where a
     * page puts its most structured facts, so it was the worst place to flatten.
     *
     * <p>
     * The cells continue the depth of the table they sit in. Starting them at zero
     * let nested tables escape {@link #MAX_DEPTH}.
     */
    private void appendRow(StringBuilder output, List<Element> cells, Walk walk, int depth) {
        walk.chargeLines(1);
        output.append("| ");
        for (Element cell : cells) {
            if (walk.exhausted()) {
                break;
            }
            walk.chargeMarkup(3);
            StringBuilder rendered = new StringBuilder();
            appendInline(rendered, cell, walk, depth + 2);
            // escapeTableCell still runs over the result: it collapses the newlines
            // a <br> produced and escapes any pipe, whether it came from the text
            // or from a rendered link.
            output.append(escapeTableCell(rendered.toString())).append(" | ");
        }
        output.append("\n");
    }

    /**
     * A literal {@code |} inside a cell would end the column early and shift every
     * later value into the wrong header — the kind of corruption that is invisible
     * until an answer cites the wrong number.
     */
    private String escapeTableCell(String text) {
        if (text == null) {
            return "";
        }
        return normalizeWhitespace(text).trim().replace("|", "\\|");
    }

    private void appendLink(StringBuilder output, Element element, Walk walk) {
        String href = element.attr("href");
        String text = walk.charge(element.text().trim());

        if (href.isBlank()) {
            output.append(text);
            return;
        }

        href = resolveUrl(href, walk.baseUrl);
        if (href == null) {
            // A javascript:, data: or otherwise unusable destination: the visible text
            // stays, the attribute — text no reader of the page ever saw — does not.
            // Escaped as the image fallback escapes its alt text: the label was link
            // text, and "Use *literal* markers" must not turn into emphasis.
            output.append(escapeMarkdown(text));
            return;
        }
        walk.chargeMarkup(href.length() + 4);
        if (text.equals(href)) {
            output.append("<").append(href.replace("<", "%3C").replace(">", "%3E")).append(">");
        } else {
            output.append("[").append(escapeMarkdown(text)).append("](").append(asDestination(href)).append(")");
        }
    }

    /**
     * A link destination, in angle brackets when it needs them.
     *
     * <p>
     * A bare destination ends at the first space, and its parentheses have to
     * balance. A URL containing either — which query strings and Wikipedia-style
     * paths both produce — silently truncated the link and spilled the rest into
     * the text.
     */
    private static String asDestination(String href) {
        if (href == null || href.isEmpty()) {
            return "";
        }
        // A backslash escapes the next character in a Markdown destination, so "a\()x"
        // has balanced parentheses to the count below but ends the link at its ")" and
        // spills the rest into the text. Percent-encoded, as a browser sends it, no
        // backslash is left to escape anything - in either destination form.
        href = href.replace("\\", "%5C");
        if (!href.contains(" ") && parenthesesBalance(href)) {
            return href;
        }
        // Angle brackets take anything but a literal < or >, which cannot appear in
        // a URL that has been through resolveUrl anyway.
        return "<" + href.replace("<", "%3C").replace(">", "%3E") + ">";
    }

    private static boolean parenthesesBalance(String href) {
        int depth = 0;
        for (int i = 0; i < href.length(); i++) {
            char character = href.charAt(i);
            if (character == '(') {
                depth++;
            } else if (character == ')' && --depth < 0) {
                return false;
            }
        }
        return depth == 0;
    }

    /**
     * Images contribute only their alt text to an embedding, so a decorative image
     * with no alt is dropped entirely rather than left as a bare {@code ![](url)}
     * that costs tokens and says nothing.
     */
    private void appendImage(StringBuilder output, Element element, Walk walk) {
        String src = element.attr("src");
        String alt = element.attr("alt");

        if (src.isBlank() || alt.isBlank()) {
            return;
        }
        walk.chargeMarkup(alt.length());
        String destination = resolveUrl(src, walk.baseUrl);
        if (destination == null) {
            // The alt text is what an image contributes; an unusable source adds nothing.
            output.append(escapeMarkdown(alt.trim()));
            return;
        }
        // Through asDestination like a link's: a ')' in a raw src closed the image
        // early and spilled the rest of the attribute into the chunk as text.
        walk.chargeMarkup(destination.length() + 5);
        output.append("![").append(escapeMarkdown(alt.trim())).append("](").append(asDestination(destination)).append(")");
    }

    private void appendInline(StringBuilder output, Element element, Walk walk, int depth) {
        for (Node child : element.childNodes()) {
            if (child instanceof TextNode textNode) {
                appendText(output, textNode, walk);
            } else if (child instanceof Element childElement) {
                convertElement(childElement, output, walk, depth + 1);
            }
        }
    }

    private void appendInlineFormatted(StringBuilder output, Element element, Walk walk, String wrapper,
                                       int depth) {
        StringBuilder inner = new StringBuilder();
        appendInline(inner, element, walk, depth + 1);
        String text = inner.toString();
        if (text.isBlank()) {
            return;
        }
        output.append(wrapper).append(text.trim()).append(wrapper);
        walk.chargeMarkup(2L * wrapper.length());
    }

    /**
     * Longest link or image destination kept; anything longer is not a citation.
     */
    static final int MAX_DESTINATION_LENGTH = 2048;

    /**
     * A link or image destination fit for a RAG chunk: an {@code http},
     * {@code https} or {@code mailto} URL after resolution against the base, at
     * most {@value #MAX_DESTINATION_LENGTH} characters — or null. A
     * {@code javascript:} or {@code data:} URL, a relative one with no base to
     * resolve it against, and arbitrary text hidden in the attribute used to reach
     * the chunk, and from there the model's context.
     */
    private String resolveUrl(String url, String baseUrl) {
        if (url == null) {
            return null;
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_DESTINATION_LENGTH) {
            return null;
        }
        if (hasControlCharacter(trimmed)) {
            // CommonMark forbids a line ending in any destination, angle brackets
            // included: one ended the link early and spilled the rest of the attribute
            // into the chunk.
            return null;
        }
        String resolved;
        if (hasSafeScheme(trimmed)) {
            resolved = trimmed;
        } else if (baseUrl == null) {
            // No base (an uploaded file): a relative link stays relative, as the
            // extractor promises — but only a real relative reference, never prose
            // or a javascript:/data: URL hidden in the attribute.
            return isSafeRelativeReference(trimmed) ? trimmed : null;
        } else {
            try {
                resolved = new URI(baseUrl).resolve(trimmed).toString();
            } catch (URISyntaxException | IllegalArgumentException e) {
                return null;
            }
        }
        return hasSafeScheme(resolved) && resolved.length() <= MAX_DESTINATION_LENGTH ? resolved : null;
    }

    /**
     * A relative reference kept as written when there is no base to resolve it
     * against: it parses as a URI with no scheme and no authority (so neither
     * {@code javascript:} nor {@code //host}), holds no whitespace — attribute
     * prose has spaces, a path does not — and no {@code <}, {@code >} or backslash.
     */
    static boolean isSafeRelativeReference(String reference) {
        for (int i = 0; i < reference.length(); i++) {
            char c = reference.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '<' || c == '>' || c == '\\') {
                return false;
            }
        }
        try {
            URI uri = new URI(reference);
            return uri.getScheme() == null && uri.getRawAuthority() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static boolean hasControlCharacter(String url) {
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (Character.isISOControl(c) || c == ' ' || c == ' ') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSafeScheme(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:");
    }

    private String normalizeWhitespace(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("\\s+", " ");
    }

    /**
     * Three or more line breaks in a row. Possessive on purpose: the regex engine
     * then reads the run in a loop and keeps no way back for each break. Nothing
     * follows the run, so giving no break back changes no match.
     */
    private static final Pattern LINE_BREAK_RUN = Pattern.compile("(?:\\r?\\n){3,}+");

    /** Keeps at most one blank line, so block separators cannot stack up. */
    private String collapseBlankLines(String text) {
        return LINE_BREAK_RUN.matcher(text).replaceAll("\n\n");
    }

    private String escapeMarkdown(String text) {
        if (text == null) {
            return "";
        }
        return text
                .replace("\\", "\\\\")
                .replace("*", "\\*")
                .replace("_", "\\_")
                .replace("`", "\\`")
                .replace("[", "\\[")
                .replace("]", "\\]")
                .replace("<", "\\<")
                .replace(">", "\\>");
    }

    /**
     * A code span, fenced by more backticks than it contains.
     *
     * <p>
     * Backslash-escaping was wrong: Markdown does not process escapes inside a code
     * span, so {@code a\`b} reached the reader with the backslash in it and the
     * span ended at the wrong place. CommonMark's rule is to use a longer fence,
     * and to pad with a space when the content starts or ends with a backtick so
     * the fence and the content do not run together.
     */
    private void appendInlineCode(StringBuilder output, String text, Walk walk) {
        String code = text == null ? "" : text;
        String fence = "`".repeat(longestBacktickRun(code) + 1);
        boolean pad = code.startsWith("`") || code.endsWith("`");
        walk.chargeMarkup(2L * fence.length());
        output.append(fence);
        if (pad) {
            output.append(' ');
        }
        output.append(code);
        if (pad) {
            output.append(' ');
        }
        output.append(fence);
    }

    private static int longestBacktickRun(String text) {
        int longest = 0;
        int current = 0;
        for (int i = 0; i < text.length(); i++) {
            current = text.charAt(i) == '`' ? current + 1 : 0;
            longest = Math.max(longest, current);
        }
        return longest;
    }

    private void appendText(StringBuilder output, TextNode textNode, Walk walk) {
        output.append(walk.charge(normalizeWhitespace(textNode.text())));
    }

    /** An element's text without structure, for when the walk stops descending. */
    private void appendFlattened(StringBuilder output, Element element, Walk walk) {
        output.append(walk.charge(normalizeWhitespace(element.text())));
    }

    /** The first child element with the given tag, ignoring case, or null. */
    private static Element firstChild(Element parent, String tag) {
        for (Element child : parent.children()) {
            if (child.tagName().equalsIgnoreCase(tag)) {
                return child;
            }
        }
        return null;
    }

    /**
     * The state of one conversion: the base URL, the work budget, and how many
     * prefixing containers are open.
     *
     * <p>
     * The structural fixes make the walk linear, and this is the backstop that
     * keeps it so whatever shape the next unforeseen input takes. Two allowances,
     * both checked while the walk is still running rather than after it has built
     * its output:
     * <ul>
     * <li>{@link #MAX_ELEMENTS} elements visited, however they are reached;</li>
     * <li>text and markup written, bounded by a multiple of the caller's character
     * cap. Once the output is certain to be truncated anyway, rendering the rest of
     * a 5 MB page only to discard it is wasted work. The margin covers whitespace
     * and markup the final pass trims away.</li>
     * </ul>
     * When either runs out, the walk stops adding to the output and unwinds; what
     * has been written so far is kept and truncated as usual.
     */
    private static final class Walk {
        final String baseUrl;
        private final long maxTextChars;
        private int elements;
        private long textChars;
        private boolean exhausted;
        /**
         * Prefixing containers currently open; see {@link #MAX_PREFIXED_NESTING}.
         */
        private int prefixNesting;
        /** How long their prefixes are together: what each new line costs. */
        private int prefixLength;

        Walk(String baseUrl, int cap) {
            this.baseUrl = baseUrl;
            this.maxTextChars = TEXT_BUDGET_FACTOR * cap + TEXT_BUDGET_SLACK;
        }

        /** Counts one element; false once the budget is spent. */
        boolean visit() {
            if (exhausted) {
                return false;
            }
            if (++elements > MAX_ELEMENTS) {
                exhausted = true;
                LOGGER.debugf("HTML conversion stopped after %d elements", MAX_ELEMENTS);
                return false;
            }
            return true;
        }

        /** Charges text about to be written; empty once the budget is spent. */
        String charge(String text) {
            if (exhausted) {
                return "";
            }
            // Whitespace-only text is not charged. An indented page has a whitespace
            // node between every pair of tags and most never reach the output — a
            // blank block or an empty inline is dropped — so charging them stopped a
            // long page with a small cap before its first paragraph. How many there
            // can be is bounded by MAX_ELEMENTS anyway.
            if (!text.isBlank()) {
                textChars += text.length();
            }
            if (textChars > maxTextChars) {
                // This text still goes out: it is what pushed the output past the
                // point where it will be truncated. Nothing after it does.
                exhausted = true;
            }
            return text;
        }

        /**
         * Charges characters of markup the walk writes itself (a prefix, a table's
         * bars, a link's destination), which {@link #charge} never sees.
         */
        void chargeMarkup(long chars) {
            if (exhausted) {
                return;
            }
            textChars += chars;
            if (textChars > maxTextChars) {
                exhausted = true;
            }
        }

        /**
         * Charges the prefixes of lines before the open containers copy the lines out:
         * a short line can have a long one.
         */
        void chargeLines(long lines) {
            if (prefixLength > 0) {
                chargeMarkup(lines * prefixLength);
            }
        }

        void enterPrefix(int length) {
            prefixNesting++;
            prefixLength += length;
        }

        void leavePrefix(int length) {
            prefixNesting--;
            prefixLength -= length;
        }

        boolean exhausted() {
            return exhausted;
        }
    }

    /** The first of {@link #MAIN_CONTENT_SELECTORS} that matches, in that order. */
    private static Element firstMatch(Document doc) {
        for (String selector : MAIN_CONTENT_SELECTORS) {
            Element found = doc.selectFirst(selector);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
