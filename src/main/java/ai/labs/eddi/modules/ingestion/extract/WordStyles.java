/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * What a Word document's paragraph and character styles say about whether text
 * is shown: hidden ({@code w:vanish}) and its size. Read as Word applies them:
 * a style inherits from the one it is based on, a paragraph without a style has
 * the default one, and "hidden" is a toggle — a hidden character style inside a
 * hidden paragraph style is shown again. Text the document defaults hide is
 * hidden whatever the styles say, as the format has it for a toggle; only the
 * run itself can show it. The style of the table around a paragraph counts too,
 * below the paragraph's own; its conditional parts (first row, banding) are not
 * read. A style named where there is none of that kind counts as none named.
 * What cannot be read says nothing, so the text stays.
 */
final class WordStyles {

    static final String PART = "word/styles.xml";

    /** No styles: nothing is hidden by one. */
    static final WordStyles NONE = new WordStyles(new HashMap<>(), new HashMap<>(), new Style());

    private static final String PARAGRAPH = "paragraph";
    private static final String CHARACTER = "character";
    private static final String TABLE = "table";

    /** A style's kind and id; a style refers only to others of its kind. */
    private record Key(String kind, String id) {
    }

    /** One style's own statements, null where it makes none. */
    private static final class Style {
        private Key basedOn;
        private Boolean vanish;
        private Integer size;
    }

    private final Map<Key, Style> styles;
    /** The default style of each kind that has one. */
    private final Map<String, Key> defaultStyles;
    /** The document defaults. */
    private final Style defaults;
    private final Map<Key, Style> resolved = new HashMap<>();

    private WordStyles(Map<Key, Style> styles, Map<String, Key> defaultStyles, Style defaults) {
        this.styles = styles;
        this.defaultStyles = defaultStyles;
        this.defaults = defaults;
    }

    static WordStyles read(byte[] stylesXml, ExtractionBudget budget) {
        Map<Key, Style> styles = new HashMap<>();
        Map<String, Key> defaultStyles = new HashMap<>();
        Style defaults = new Style();
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(stylesXml, budget)) {
            XMLStreamReader xml = reader.reader();
            // The style that is open, or the defaults.
            Style current = null;
            String kind = null;
            // Only the style's own run properties: those of a table style's conditional
            // parts and of a tracked revision are something else.
            int depth = 0;
            int styleDepth = 0;
            boolean inRunProperties = false;
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    String name = WordTextExtractor.isWordprocessing(xml) ? xml.getLocalName() : "";
                    if ("rPrDefault".equals(name)) {
                        current = defaults;
                        styleDepth = depth;
                    } else if ("style".equals(name)) {
                        // Without a type it is a paragraph style (ECMA-376 Part 1, 17.7.4.17).
                        kind = Objects.requireNonNullElse(OpenXmlPackage.attribute(xml, "type"), PARAGRAPH);
                        String id = budget.keep(OpenXmlPackage.attribute(xml, "styleId"), OpenXmlPackage.MAX_NAME);
                        current = null;
                        if (id != null && (PARAGRAPH.equals(kind) || CHARACTER.equals(kind) || TABLE.equals(kind))) {
                            current = new Style();
                            // The style, its key, and the same resolved.
                            budget.charge(4L * ExtractionBudget.ENTRY);
                            styleDepth = depth;
                            Key key = new Key(kind, id);
                            styles.put(key, current);
                            String isDefault = OpenXmlPackage.attribute(xml, "default");
                            if (isDefault != null && !WordTextExtractor.isOff(isDefault)) {
                                defaultStyles.put(kind, key);
                            }
                        }
                    } else if (current != null && depth == styleDepth + 1) {
                        inRunProperties = "rPr".equals(name);
                        if ("basedOn".equals(name)) {
                            current.basedOn = new Key(kind, budget.keep(OpenXmlPackage.attribute(xml, "val"), OpenXmlPackage.MAX_NAME));
                        }
                    } else if (current != null && inRunProperties && depth == styleDepth + 2) {
                        if ("vanish".equals(name)) {
                            current.vanish = !WordTextExtractor.isOff(OpenXmlPackage.attribute(xml, "val"));
                        } else if ("sz".equals(name)) {
                            current.size = WordTextExtractor.halfPoints(OpenXmlPackage.attribute(xml, "val"));
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (current != null && depth == styleDepth) {
                        current = null;
                    }
                    depth--;
                }
            }
        } catch (XMLStreamException e) {
            // Taken for a document without styles, it would have text read that they
            // hide, and Word opens no such file either.
            throw new UnreadableDocumentException("The styles of this Word document are damaged, so it cannot be told which of its text is "
                    + "hidden. Open it in Word, save it again and upload that.", e);
        }
        return new WordStyles(styles, defaultStyles, defaults);
    }

    /**
     * Whether the styles together hide a run that says nothing itself.
     *
     * @param tableStyle
     *            of the table around the paragraph, empty for one that names none;
     *            null outside a table
     */
    boolean hides(String paragraphStyle, String characterStyle, String tableStyle) {
        if (Boolean.TRUE.equals(defaults.vanish)) {
            return true;
        }
        Boolean paragraph = vanish(paragraph(paragraphStyle));
        Boolean character = vanish(character(characterStyle));
        boolean shownByText = Boolean.FALSE.equals(paragraph) || Boolean.FALSE.equals(character);
        boolean hiddenTable = Boolean.TRUE.equals(vanish(table(tableStyle))) && !shownByText;
        return hiddenTable ^ Boolean.TRUE.equals(paragraph) ^ Boolean.TRUE.equals(character);
    }

    /**
     * The size the styles give a run, in half-points; null when they name none.
     */
    Integer size(String paragraphStyle, String characterStyle, String tableStyle) {
        return Stream.of(character(characterStyle), paragraph(paragraphStyle), table(tableStyle), defaults)
                .filter(style -> style != null && style.size != null).findFirst().map(style -> style.size).orElse(null);
    }

    private Style paragraph(String id) {
        return resolve(namedOrDefault(PARAGRAPH, id));
    }

    private Style character(String id) {
        return resolve(new Key(CHARACTER, id));
    }

    private Style table(String id) {
        return id == null ? null : resolve(namedOrDefault(TABLE, id));
    }

    private Key namedOrDefault(String kind, String id) {
        Key named = new Key(kind, id);
        return styles.containsKey(named) ? named : defaultStyles.get(kind);
    }

    private static Boolean vanish(Style style) {
        return style == null ? null : style.vanish;
    }

    /**
     * The style with what it inherits filled in; null for an unknown one. Every
     * style on the way is resolved with it, so a chain is walked once however many
     * of its styles are used.
     */
    private Style resolve(Key style) {
        if (!styles.containsKey(style)) {
            return null;
        }
        List<Key> chain = new ArrayList<>();
        Map<Key, Integer> places = new HashMap<>();
        Key at = style;
        while (styles.containsKey(at) && !resolved.containsKey(at) && !places.containsKey(at)) {
            places.put(at, chain.size());
            chain.add(at);
            at = styles.get(at).basedOn;
        }
        Style inherited = resolved.get(at);
        Integer loop = places.get(at);
        if (loop != null) {
            // The chain runs into itself: each style of the loop inherits from all the
            // others, starting with the one it names. One round gives the first of them
            // what the last one inherits.
            for (int i = chain.size() - 1; i >= loop; i--) {
                inherited = merged(styles.get(chain.get(i)), inherited);
            }
        }
        for (int i = chain.size() - 1; i >= 0; i--) {
            inherited = merged(styles.get(chain.get(i)), inherited);
            resolved.put(chain.get(i), inherited);
        }
        return resolved.get(style);
    }

    /** What {@code own} states, and {@code inherited} where it states nothing. */
    private static Style merged(Style own, Style inherited) {
        Style result = new Style();
        result.vanish = own.vanish != null || inherited == null ? own.vanish : inherited.vanish;
        result.size = own.size != null || inherited == null ? own.size : inherited.size;
        return result;
    }
}
