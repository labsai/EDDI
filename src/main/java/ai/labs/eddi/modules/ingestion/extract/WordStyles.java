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
import java.util.stream.Stream;

/**
 * What a Word document's paragraph and character styles say about whether text
 * is shown: hidden ({@code w:vanish}) and its size. Read as Word applies them:
 * a style inherits from the one it is based on, a paragraph without a style has
 * the default one, and "hidden" is a toggle — a hidden character style inside a
 * hidden paragraph style is shown again. The document defaults are the base of
 * all of them: text they hide is hidden unless a style says it is not. The
 * style of the table around a paragraph counts too, below the paragraph's own;
 * its conditional parts (first row, banding) are not read. What cannot be read
 * says nothing, so the text stays.
 */
final class WordStyles {

    static final String PART = "word/styles.xml";

    /** No styles: nothing is hidden by one. */
    static final WordStyles NONE = new WordStyles(Map.of(), null, null, new Style());

    /** One style's own statements, null where it makes none. */
    private static final class Style {
        private boolean table;
        private String basedOn;
        private Boolean vanish;
        private Integer size;
    }

    private final Map<String, Style> styles;
    private final String defaultParagraphStyle;
    private final String defaultTableStyle;
    /** The document defaults. */
    private final Style defaults;
    private final Map<String, Style> resolved = new HashMap<>();

    private WordStyles(Map<String, Style> styles, String defaultParagraphStyle, String defaultTableStyle, Style defaults) {
        this.styles = styles;
        this.defaultParagraphStyle = defaultParagraphStyle;
        this.defaultTableStyle = defaultTableStyle;
        this.defaults = defaults;
    }

    static WordStyles read(byte[] stylesXml) {
        Map<String, Style> styles = new HashMap<>();
        String defaultParagraphStyle = null;
        String defaultTableStyle = null;
        Style defaults = new Style();
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(stylesXml)) {
            XMLStreamReader xml = reader.reader();
            // The style that is open, or the defaults.
            Style current = null;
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
                        String type = OpenXmlPackage.attribute(xml, "type");
                        String id = OpenXmlPackage.attribute(xml, "styleId");
                        current = null;
                        if (id != null && ("paragraph".equals(type) || "character".equals(type) || "table".equals(type))) {
                            current = new Style();
                            current.table = "table".equals(type);
                            styleDepth = depth;
                            styles.put(id, current);
                            String isDefault = OpenXmlPackage.attribute(xml, "default");
                            if (isDefault != null && !WordTextExtractor.isOff(isDefault)) {
                                if (current.table) {
                                    defaultTableStyle = id;
                                } else if ("paragraph".equals(type)) {
                                    defaultParagraphStyle = id;
                                }
                            }
                        }
                    } else if (current != null && depth == styleDepth + 1) {
                        inRunProperties = "rPr".equals(name);
                        if ("basedOn".equals(name)) {
                            current.basedOn = OpenXmlPackage.attribute(xml, "val");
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
        } catch (XMLStreamException | UnreadableDocumentException e) {
            return NONE;
        }
        return new WordStyles(styles, defaultParagraphStyle, defaultTableStyle, defaults);
    }

    /**
     * Whether the styles together hide a run that says nothing itself.
     *
     * @param tableStyle
     *            of the table around the paragraph, empty for one that names none;
     *            null outside a table
     */
    boolean hides(String paragraphStyle, String characterStyle, String tableStyle) {
        Boolean paragraph = vanish(paragraph(paragraphStyle));
        Boolean character = vanish(resolve(characterStyle, false));
        Boolean table = vanish(table(tableStyle));
        boolean shownByText = Boolean.FALSE.equals(paragraph) || Boolean.FALSE.equals(character);
        if (Boolean.TRUE.equals(defaults.vanish) && !shownByText && !Boolean.FALSE.equals(table)) {
            return true;
        }
        boolean hiddenTable = Boolean.TRUE.equals(table) && !shownByText;
        return hiddenTable ^ Boolean.TRUE.equals(paragraph) ^ Boolean.TRUE.equals(character);
    }

    /**
     * The size the styles give a run, in half-points; null when they name none.
     */
    Integer size(String paragraphStyle, String characterStyle, String tableStyle) {
        return Stream.of(resolve(characterStyle, false), paragraph(paragraphStyle), table(tableStyle), defaults)
                .filter(style -> style != null && style.size != null).findFirst().map(style -> style.size).orElse(null);
    }

    private Style paragraph(String id) {
        return resolve(id == null || id.isEmpty() ? defaultParagraphStyle : id, false);
    }

    private Style table(String id) {
        return id == null ? null : resolve(id.isEmpty() ? defaultTableStyle : id, true);
    }

    private static Boolean vanish(Style style) {
        return style == null ? null : style.vanish;
    }

    /** Whether {@code id} is a style of this kind. */
    private boolean known(String id, boolean table) {
        Style style = id == null ? null : styles.get(id);
        return style != null && style.table == table;
    }

    /**
     * The style with what it inherits filled in; null for an unknown one. Every
     * style on the way is resolved with it, so a chain is walked once however many
     * of its styles are used.
     */
    private Style resolve(String id, boolean table) {
        if (!known(id, table)) {
            return null;
        }
        List<String> chain = new ArrayList<>();
        Map<String, Integer> places = new HashMap<>();
        String at = id;
        while (known(at, table) && !resolved.containsKey(at) && !places.containsKey(at)) {
            places.put(at, chain.size());
            chain.add(at);
            at = styles.get(at).basedOn;
        }
        Style inherited = known(at, table) ? resolved.get(at) : null;
        Integer loop = at == null ? null : places.get(at);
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
        return resolved.get(id);
    }

    /** What {@code own} states, and {@code inherited} where it states nothing. */
    private static Style merged(Style own, Style inherited) {
        Style result = new Style();
        result.vanish = own.vanish != null || inherited == null ? own.vanish : inherited.vanish;
        result.size = own.size != null || inherited == null ? own.size : inherited.size;
        return result;
    }
}
