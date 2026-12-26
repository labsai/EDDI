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

/**
 * What a Word document's paragraph and character styles say about whether text
 * is shown: hidden ({@code w:vanish}) and its size. Read as Word applies them:
 * a style inherits from the one it is based on, a paragraph without a style has
 * the default one, and "hidden" is a toggle — a hidden character style inside a
 * hidden paragraph style is shown again. What cannot be read says nothing, so
 * the text stays.
 */
final class WordStyles {

    static final String PART = "word/styles.xml";

    /** No styles: nothing is hidden by one. */
    static final WordStyles NONE = new WordStyles(Map.of(), null);

    /** One style's own statements, null where it makes none. */
    private static final class Style {
        private String basedOn;
        private Boolean vanish;
        private Integer size;
    }

    private final Map<String, Style> styles;
    private final String defaultParagraphStyle;
    private final Map<String, Style> resolved = new HashMap<>();

    private WordStyles(Map<String, Style> styles, String defaultParagraphStyle) {
        this.styles = styles;
        this.defaultParagraphStyle = defaultParagraphStyle;
    }

    static WordStyles read(byte[] stylesXml) {
        Map<String, Style> styles = new HashMap<>();
        String defaultParagraphStyle = null;
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(stylesXml)) {
            XMLStreamReader xml = reader.reader();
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
                    String name = xml.getLocalName();
                    if ("style".equals(name)) {
                        String type = OpenXmlPackage.attribute(xml, "type");
                        String id = OpenXmlPackage.attribute(xml, "styleId");
                        current = null;
                        if (id != null && ("paragraph".equals(type) || "character".equals(type))) {
                            current = new Style();
                            styleDepth = depth;
                            styles.put(id, current);
                            String isDefault = OpenXmlPackage.attribute(xml, "default");
                            if ("paragraph".equals(type) && isDefault != null && !WordTextExtractor.isOff(isDefault)) {
                                defaultParagraphStyle = id;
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
        return new WordStyles(styles, defaultParagraphStyle);
    }

    /** Whether the two styles together hide a run that says nothing itself. */
    boolean hides(String paragraphStyle, String characterStyle) {
        return vanish(paragraph(paragraphStyle)) != vanish(resolve(characterStyle));
    }

    /**
     * The size the styles give a run, in half-points; null when they name none.
     */
    Integer size(String paragraphStyle, String characterStyle) {
        Style character = resolve(characterStyle);
        if (character != null && character.size != null) {
            return character.size;
        }
        Style paragraph = paragraph(paragraphStyle);
        return paragraph == null ? null : paragraph.size;
    }

    private Style paragraph(String id) {
        return resolve(id == null || id.isEmpty() ? defaultParagraphStyle : id);
    }

    private static boolean vanish(Style style) {
        return style != null && Boolean.TRUE.equals(style.vanish);
    }

    /**
     * The style with what it inherits filled in; null for an unknown one. Every
     * style on the way is resolved with it, so a chain is walked once however many
     * of its styles are used.
     */
    private Style resolve(String id) {
        if (id == null || !styles.containsKey(id)) {
            return null;
        }
        List<String> chain = new ArrayList<>();
        Map<String, Integer> places = new HashMap<>();
        String at = id;
        while (at != null && styles.containsKey(at) && !resolved.containsKey(at) && !places.containsKey(at)) {
            places.put(at, chain.size());
            chain.add(at);
            at = styles.get(at).basedOn;
        }
        Style inherited = at == null ? null : resolved.get(at);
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
