/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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

    /** The style with what it inherits filled in; null for an unknown one. */
    private Style resolve(String id) {
        if (id == null || !styles.containsKey(id)) {
            return null;
        }
        Style known = resolved.get(id);
        if (known != null) {
            return known;
        }
        Style result = new Style();
        Set<String> seen = new HashSet<>();
        String at = id;
        while (at != null && seen.add(at)) {
            Style style = styles.get(at);
            if (style == null) {
                break;
            }
            if (result.vanish == null) {
                result.vanish = style.vanish;
            }
            if (result.size == null) {
                result.size = style.size;
            }
            at = style.basedOn;
        }
        resolved.put(id, result);
        return result;
    }
}
