/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which parts of an Office file are read, and what of them: the ones the file's
 * relationships lead to, as the application would read them.
 */
@DisplayName("Office files are read by their index")
class OfficePackageIndexTest {

    private static final String TRANSITIONAL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String STRICT = "http://purl.oclc.org/ooxml/officeDocument/relationships/";
    private static final String MC = "xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\"";

    private static final ExtractionLimits LIMITS = ExtractionLimits.defaults();

    /** {@code id|type|target}, the type with its full URI; external when so. */
    private static String relationships(String... entries) {
        StringBuilder xml = new StringBuilder("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (String entry : entries) {
            String[] parts = entry.split("\\|");
            xml.append("<Relationship Id=\"").append(parts[0]).append("\" Type=\"").append(parts[1]).append("\" Target=\"").append(parts[2])
                    .append(parts.length > 3 ? "\" TargetMode=\"" + parts[3] : "").append("\"/>");
        }
        return xml.append("</Relationships>").toString();
    }

    private static String contentTypes(String part, String type) {
        return "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"xml\" "
                + "ContentType=\"application/xml\"/><Override PartName=\"/" + part + "\" ContentType=\"" + type + "\"/></Types>";
    }

    private static Map<String, String> parts(String... namesAndContents) {
        Map<String, String> parts = new LinkedHashMap<>();
        for (int i = 0; i < namesAndContents.length; i += 2) {
            parts.put(namesAndContents[i], namesAndContents[i + 1]);
        }
        return parts;
    }

    @Nested
    @DisplayName("Word")
    class Word {

        private static final String NS = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
                + "xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\" "
                + "xmlns:w14=\"http://schemas.microsoft.com/office/word/2010/wordml\" xmlns:v=\"urn:schemas-microsoft-com:vml\" "
                + "xmlns:x=\"urn:example:other\" xmlns:y=\"urn:example:another\" " + MC;

        private final WordTextExtractor extractor = new WordTextExtractor();

        private static String document(String attributes, String body) {
            return "<w:document " + NS + " " + attributes + "><w:body>" + body + "</w:body></w:document>";
        }

        private static String p(String text) {
            return "<w:p>" + r("", text) + "</w:p>";
        }

        private static String r(String properties, String text) {
            return "<w:r>" + (properties.isEmpty() ? "" : "<w:rPr>" + properties + "</w:rPr>") + "<w:t>" + text + "</w:t></w:r>";
        }

        private static String styles(String content) {
            return "<w:styles " + NS + ">" + content + "</w:styles>";
        }

        private String text(Map<String, String> parts) {
            return extractor.extract(OfficeFixtures.zip(parts), LIMITS);
        }

        private String body(String attributes, String body) {
            return text(Map.of("word/document.xml", document(attributes, body)));
        }

        @ParameterizedTest
        @ValueSource(strings = {TRANSITIONAL, STRICT})
        @DisplayName("the main part and its styles are the ones the relationships name")
        void partsByRelationship(String types) {
            String text = text(parts("word/document.xml", document("", p("DECOY")),
                    "word/styles.xml", styles("<w:docDefaults><w:rPrDefault><w:rPr><w:vanish/></w:rPr></w:rPrDefault></w:docDefaults>"),
                    "_rels/.rels", relationships("a|" + types + "officeDocument|/custom/./text/../Main.xml"),
                    "custom/main.xml", document("", p("Shown text") + "<w:p>" + r("<w:rStyle w:val=\"H\"/>", "GONE") + "</w:p>"),
                    "custom/_rels/main.xml.rels", relationships("b|" + types + "styles|../look/s.xml"),
                    "look/s.xml", styles("<w:style w:type=\"character\" w:styleId=\"H\"><w:rPr><w:vanish/></w:rPr></w:style>")));

            assertEquals("Shown text", text.strip());
        }

        @Test
        @DisplayName("styles the document does not name do not count; without a relationship part the usual name does")
        void stylesByRelationship() {
            String hiding = styles("<w:style w:type=\"character\" w:styleId=\"H\"><w:rPr><w:vanish/></w:rPr></w:style>");
            String document = document("", "<w:p>" + r("<w:rStyle w:val=\"H\"/>", "STYLED") + "</w:p>" + p("Rest"));
            assertTrue(text(parts("word/document.xml", document, "word/_rels/document.xml.rels", relationships(), "word/styles.xml", hiding))
                    .contains("STYLED"));
            assertFalse(text(parts("word/document.xml", document, "word/styles.xml", hiding)).contains("STYLED"));
        }

        @Test
        @DisplayName("a main part outside the package, or none, is no document")
        void noMainPart() {
            for (String rels : List.of(relationships("a|" + TRANSITIONAL + "officeDocument|http://x.example/d.xml|External"),
                    relationships("a|" + TRANSITIONAL + "officeDocument|../../d.xml"), relationships())) {
                var file = parts("_rels/.rels", rels, "word/document.xml", document("", p("x")));
                assertThrows(UnreadableDocumentException.class, () -> text(file), rels);
            }
        }

        @Test
        @DisplayName("an ordinary text box is read once, and its text and the text around it are kept")
        void textBoxOnce() {
            String box = "<w:txbxContent>" + p("Box text") + "</w:txbxContent>";
            String text = body("mc:Ignorable=\"w14\"", p("Before") + "<w:p w14:paraId=\"1\"><w:r><mc:AlternateContent><mc:Choice Requires=\"wps\">"
                    + "<w:drawing><wps:wsp><wps:txbx>" + box + "</wps:txbx></wps:wsp></w:drawing></mc:Choice><mc:Fallback><w:pict><v:textbox>"
                    + box + "</v:textbox></w:pict></mc:Fallback></mc:AlternateContent></w:r>" + r("", "Around") + "</w:p>" + p("After"));

            assertEquals(1, text.split("Box text", -1).length - 1, text);
            assertTrue(text.contains("Before") && text.contains("Around") && text.contains("After"), text);
            assertTrue(body("", "<w:p><w:r><w:pict><v:textbox>" + box + "</v:textbox></w:pict></w:r></w:p>").contains("Box text"));
        }

        @Test
        @DisplayName("of alternatives exactly one branch is read: the first that is understood, else the fallback")
        void alternatives() {
            String choices = "<mc:AlternateContent><mc:Choice Requires=\"x\">" + p("UNKNOWN") + "</mc:Choice>"
                    + "<mc:Choice Requires=\"wps x\">" + p("HALF-KNOWN") + "</mc:Choice>%s<mc:Fallback>" + p("Fallback")
                    + "</mc:Fallback></mc:AlternateContent>" + p("End");
            assertEquals("Fallback\n\nEnd", body("", choices.formatted("")).strip());
            assertEquals("Known\n\nEnd", body("", choices.formatted("<mc:Choice Requires=\"wps\">" + p("Known") + "</mc:Choice>"
                    + "<mc:Choice Requires=\"w14\">" + p("SECOND") + "</mc:Choice>")).strip());
        }

        @Test
        @DisplayName("an ignorable element goes with its content, unless its content is to be processed")
        void ignorable() {
            String wrapped = "<x:a>" + p("WRAPPED") + "</x:a><y:b><y:c>" + p("Other") + "</y:c></y:b>" + p("End");
            assertEquals("End", body("mc:Ignorable=\"x y\"", wrapped).strip());
            assertEquals("Other\n\nEnd", body("mc:Ignorable=\"x y\" mc:ProcessContent=\"y:*\"", wrapped).strip());
            assertEquals("WRAPPED\n\nEnd", body("mc:Ignorable=\"x y\" mc:ProcessContent=\"x:a\"", wrapped).strip());
            assertTrue(body("", wrapped).contains("WRAPPED"), "nothing is ignorable here");
            assertTrue(body("", "<w:p mc:Ignorable=\"x\"><x:a>" + r("", "GONE") + "</x:a></w:p><w:p><x:a>" + r("", "Kept") + "</x:a></w:p>")
                    .strip().equals("Kept"), "it holds for the element that says so");
        }

        @Test
        @DisplayName("properties count only in Word's own namespaces and in the run's own properties")
        void propertiesByNamespace() {
            assertTrue(body("", "<w:p>" + r("<x:vanish/><x:sz x:val=\"2\"/>", "Foreign") + "</w:p>").contains("Foreign"));
            assertFalse(body("", "<w:p>" + r("<w:vanish/><x:vanish x:val=\"0\"/>", "GONE") + "</w:p>" + p("a")).contains("GONE"));
            assertFalse(body("", "<w:p>" + r("<w:sz w:val=\"2\"/><x:sz x:val=\"24\"/>", "GONE") + "</w:p>" + p("a")).contains("GONE"));
            assertFalse(body("", "<w:p><w:r><w:rPr><w:vanish/></w:rPr><w:x><w:rPr><w:vanish w:val=\"0\"/><w:sz w:val=\"24\"/></w:rPr></w:x>"
                    + "<w:t>GONE</w:t></w:r></w:p>" + p("a")).contains("GONE"));
            assertFalse(body("", "<w:p><w:pPr><x:pStyle x:val=\"Heading1\"/></w:pPr>" + r("", "Plain") + "</w:p>").contains("#"));
        }

        private String withStyles(String styles, String body) {
            return text(Map.of("word/document.xml", document("", body), "word/styles.xml", styles(styles)));
        }

        @Test
        @DisplayName("text the document defaults hide is hidden unless its run says otherwise; a style can give another size")
        void documentDefaults() {
            String defaults = "<w:docDefaults><w:rPrDefault><w:rPr>%s</w:rPr></w:rPrDefault></w:docDefaults>"
                    + "<w:style w:type=\"paragraph\" w:styleId=\"Shown\"><w:rPr><w:vanish w:val=\"0\"/><w:sz w:val=\"22\"/></w:rPr></w:style>"
                    + "<w:style w:type=\"paragraph\" w:styleId=\"Silent\"/>";
            String body = p("GONE") + "<w:p><w:pPr><w:pStyle w:val=\"Silent\"/></w:pPr>" + r("", "GONE") + "</w:p>"
                    + "<w:p><w:pPr><w:pStyle w:val=\"Shown\"/></w:pPr>" + r("", "By style") + "</w:p>"
                    + "<w:p>" + r("<w:vanish w:val=\"0\"/><w:sz w:val=\"20\"/>", "By run") + "</w:p>";
            assertEquals("By run", withStyles(defaults.formatted("<w:vanish/>"), body).strip());
            assertEquals("By style\n\nBy run", withStyles(defaults.formatted("<w:sz w:val=\"2\"/>"), body).strip());
            assertTrue(withStyles(defaults.formatted("<w:sz w:val=\"22\"/>"), body).contains("GONE"), "ordinary defaults hide nothing");
        }

        @Test
        @DisplayName("a style without a type is a paragraph style")
        void styleWithoutType() {
            String body = "<w:p><w:pPr><w:pStyle w:val=\"H\"/></w:pPr>" + r("", "GONE") + "</w:p>" + p("Rest");
            assertEquals("Rest", withStyles("<w:style w:styleId=\"H\"><w:rPr><w:vanish/></w:rPr></w:style>", body).strip());
            assertEquals("Rest", withStyles("<w:style w:styleId=\"B\"><w:rPr><w:sz w:val=\"2\"/></w:rPr></w:style>"
                    + "<w:style w:type=\"paragraph\" w:styleId=\"H\"><w:basedOn w:val=\"B\"/></w:style>", body).strip());
            assertTrue(withStyles("<w:style w:type=\"numbering\" w:styleId=\"H\"><w:rPr><w:vanish/></w:rPr></w:style>", body).contains("GONE"));
        }

        @Test
        @DisplayName("a table's style hides its text unless that says otherwise, and not the text of a text box in it")
        void tableStyle() {
            String styles = "<w:style w:type=\"table\" w:styleId=\"T\"><w:rPr><w:vanish/></w:rPr></w:style>"
                    + "<w:style w:type=\"paragraph\" w:styleId=\"Shown\"><w:rPr><w:vanish w:val=\"0\"/></w:rPr></w:style>";
            String text = withStyles(styles,
                    "<w:tbl><w:tblPr><w:tblStyle w:val=\"T\"/><w:tblPrChange><w:tblPr><w:tblStyle w:val=\"Old\"/></w:tblPr></w:tblPrChange></w:tblPr><w:tr><w:tc>"
                            + p("GONE")
                            + "<w:p><w:pPr><w:pStyle w:val=\"Shown\"/></w:pPr>" + r("", "Says so")
                            + "</w:p><w:p><w:r><w:pict><v:textbox><w:txbxContent>"
                            + p("Box") + "</w:txbxContent></v:textbox></w:pict></w:r></w:p></w:tc></w:tr></w:tbl><w:tbl><w:tr><w:tc>"
                            + p("Plain table")
                            + "</w:tc></w:tr></w:tbl>" + p("After"));

            assertFalse(text.contains("GONE"), text);
            for (String kept : List.of("Says so", "Box", "Plain table", "After")) {
                assertTrue(text.contains(kept), text);
            }
        }

        @Test
        @DisplayName("an attribute of another namespace is not the element's own, whatever its name and place")
        void foreignAttributes() {
            String hidden = "<w:style w:type=\"character\" w:styleId=\"H\"><w:rPr><w:vanish x:val=\"0\"/></w:rPr></w:style>";
            String text = withStyles(hidden, "<w:p>" + r("<w:vanish x:val=\"0\"/>", "GONE") + r("<w:vanish x:val=\"0\" w:val=\"1\"/>", "GONE")
                    + r("<w:rStyle x:val=\"Z\" w:val=\"H\"/>", "GONE") + r("<w:vanish x:val=\"1\" w:val=\"0\"/>", "Kept")
                    + r("<w:vanish val=\"0\"/>", " too") + "</w:p>");
            assertEquals("Kept too", text.strip());
        }

        @Test
        @DisplayName("a style that is unknown or of another kind counts as none named, for paragraphs and tables")
        void unknownStyles() {
            String styles = "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"N\"><w:rPr><w:vanish/></w:rPr></w:style>"
                    + "<w:style w:type=\"character\" w:styleId=\"C\"/><w:style w:type=\"paragraph\" w:styleId=\"Own\"/>";
            String styled = "<w:p><w:pPr><w:pStyle w:val=\"%s\"/></w:pPr>" + r("", "%s") + "</w:p>";
            assertEquals("Kept", withStyles(styles, styled.formatted("Nowhere", "GONE") + styled.formatted("C", "GONE")
                    + styled.formatted("Own", "Kept")).strip());

            String tables = "<w:style w:type=\"table\" w:default=\"1\" w:styleId=\"T\"><w:rPr><w:vanish/></w:rPr></w:style>"
                    + "<w:style w:type=\"table\" w:styleId=\"Own\"/><w:style w:type=\"paragraph\" w:styleId=\"P\"/>";
            String table = "<w:tbl><w:tblPr><w:tblStyle w:val=\"%s\"/></w:tblPr><w:tr><w:tc>%s</w:tc></w:tr></w:tbl>";
            String text = withStyles(tables,
                    table.formatted("Nowhere", p("GONE")) + table.formatted("P", p("GONE")) + table.formatted("Own", p("Kept")));
            assertTrue(text.contains("Kept") && !text.contains("GONE"), text);
        }

        @Test
        @DisplayName("links to the outside are not counted among a part's relationships; more parts than any document has are refused")
        void manyRelationships() {
            String[] links = new String[20_001];
            String[] inside = new String[20_001];
            for (int i = 0; i < links.length; i++) {
                links[i] = "l" + i + "|" + TRANSITIONAL + "hyperlink|https://a.example/|External";
                inside[i] = "l" + i + "|" + TRANSITIONAL + "image|media/i.png";
            }
            String document = document("", p("Shown text"));
            assertEquals("Shown text", text(parts("word/document.xml", document, "word/_rels/document.xml.rels", relationships(links))).strip());
            var refused = assertThrows(UnreadableDocumentException.class,
                    () -> text(parts("word/document.xml", document, "word/_rels/document.xml.rels", relationships(inside))));
            assertTrue(refused.getMessage().contains("more than 20000"), refused.getMessage());
        }

        @Test
        @DisplayName("a run hidden by its own properties hides the text box in it, in a table with a hiding style too")
        void textBoxInAHiddenRun() {
            String styles = "<w:style w:type=\"table\" w:styleId=\"T\"><w:rPr><w:vanish/></w:rPr></w:style>";
            String run = "<w:p><w:r>%s<w:pict><v:textbox><w:txbxContent>%s</w:txbxContent></v:textbox></w:pict></w:r></w:p>";
            String table = "<w:tbl><w:tblPr><w:tblStyle w:val=\"T\"/></w:tblPr><w:tr><w:tc>%s</w:tc></w:tr></w:tbl>" + p("After");
            String inner = "<w:tbl><w:tr><w:tc>" + p("Box") + "</w:tc></w:tr></w:tbl>";
            for (String box : List.of(p("Box"), inner)) {
                String shown = withStyles(styles, table.formatted(run.formatted("", box)));
                assertTrue(shown.contains("Box"), shown);
                String hidden = withStyles(styles, table.formatted(run.formatted("<w:rPr><w:vanish/></w:rPr>", box)));
                assertFalse(hidden.contains("Box"), hidden);
            }
            assertFalse(withStyles(styles, run.formatted("<w:rPr><w:vanish/></w:rPr>", p("Box")) + p("After")).contains("Box"));
        }
    }

    @Nested
    @DisplayName("PowerPoint")
    class PowerPoint {

        private final PowerPointTextExtractor extractor = new PowerPointTextExtractor();

        private static String slide(String runs) {
            return "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                    + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:x=\"urn:example:other\" " + MC
                    + "><p:cSld><p:spTree><p:sp><p:txBody><a:p>" + runs + "</a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>";
        }

        private static String text(String text) {
            return slide("<a:r><a:t>" + text + "</a:t></a:r>");
        }

        private static String presentation(String... ids) {
            StringBuilder xml = new StringBuilder("<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><p:sldIdLst>");
            for (String id : ids) {
                xml.append("<p:sldId id=\"256\" r:id=\"").append(id).append("\"/>");
            }
            return xml.append("</p:sldIdLst></p:presentation>").toString();
        }

        @Test
        @DisplayName("only the slides the presentation lists are read, by the names it gives them, in its order")
        void listedSlides() {
            String text = extractor.extract(OfficeFixtures.zip(parts("ppt/slides/slide1.xml", text("UNLISTED"),
                    "ppt/slides/slide2.xml", text("Second"), "ppt/presentation.xml", presentation("b", "a", "e"),
                    "ppt/_rels/presentation.xml.rels", relationships("a|" + TRANSITIONAL + "slide|slides/slide2.xml",
                            "b|" + STRICT + "slide|/pages/opening.xml", "e|" + TRANSITIONAL + "slide|slides/slide1.xml|External"),
                    "pages/opening.xml", text("First"))), LIMITS);

            assertEquals("## Slide 1\n\nFirst\n\n## Slide 2\n\nSecond", text.strip());
        }

        @Test
        @DisplayName("an index that cannot be read is no reason to read slides it may not list")
        void unreadableIndex() {
            Map<String, String> file = parts("ppt/slides/slide1.xml", text("UNLISTED"), "ppt/presentation.xml", presentation("a"),
                    "ppt/_rels/presentation.xml.rels", "<Relationships><broken");

            assertThrows(UnreadableDocumentException.class, () -> extractor.extract(OfficeFixtures.zip(file), LIMITS));
        }

        @Test
        @DisplayName("listed slides are found behind more unlisted ones than are read at once")
        void listedSlidesBehindOthers() {
            Map<String, String> file = new LinkedHashMap<>();
            for (int i = 1; i <= LIMITS.maxParts() + 40; i++) {
                file.put("ppt/slides/slide" + i + ".xml", text("UNLISTED"));
            }
            file.put("ppt/slides/slide99999.xml", text("Listed"));
            file.put("ppt/presentation.xml", presentation("a"));
            file.put("ppt/_rels/presentation.xml.rels", relationships("a|" + TRANSITIONAL + "slide|slides/slide99999.xml"));

            assertEquals("## Slide 1\n\nListed", extractor.extract(OfficeFixtures.zip(file), LIMITS).strip());
        }

        @Test
        @DisplayName("a slide listed under several spellings of its name is read once")
        void slideListedInSeveralSpellings() {
            String text = extractor.extract(OfficeFixtures.zip(parts("ppt/slides/slide1.xml", text("Once"), "ppt/presentation.xml",
                    presentation("a", "b", "c"), "ppt/_rels/presentation.xml.rels", relationships("a|" + TRANSITIONAL + "slide|slides/slide1.xml",
                            "b|" + TRANSITIONAL + "slide|Slides/slide1.xml", "c|" + TRANSITIONAL + "slide|slides/SLIDE1.xml"))),
                    LIMITS);

            assertEquals("## Slide 1\n\nOnce", text.strip());
        }

        @Test
        @DisplayName("a folder name that grows in lower case is a name like any other")
        void folderNameThatGrowsInLowerCase() {
            String folder = "\u0130".repeat(40);
            String text = extractor
                    .extract(OfficeFixtures.zip(parts("_rels/.rels", relationships("a|" + TRANSITIONAL + "officeDocument|" + folder + "/p.xml"),
                            folder + "/p.xml", presentation("a"), folder + "/_rels/p.xml.rels", relationships("a|" + TRANSITIONAL + "slide|one.xml"),
                            folder + "/one.xml", text("Here"))), LIMITS);

            assertEquals("## Slide 1\n\nHere", text.strip());
        }

        @Test
        @DisplayName("the presentation itself may have another name")
        void mainPartByRelationship() {
            String text = extractor.extract(OfficeFixtures.zip(parts("_rels/.rels", relationships("a|" + TRANSITIONAL + "officeDocument|deck/p.xml"),
                    "deck/p.xml", presentation("a"), "deck/_rels/p.xml.rels", relationships("a|" + TRANSITIONAL + "slide|s/one.xml"),
                    "deck/s/one.xml", text("Here"), "ppt/slides/slide1.xml", text("UNLISTED"))), LIMITS);

            assertEquals("## Slide 1\n\nHere", text.strip());
        }

        @Test
        @DisplayName("only a run's own properties say that it is tiny")
        void ownRunProperties() {
            String text = extractor.extract(OfficeFixtures.zip(Map.of("ppt/slides/slide1.xml", slide(
                    "<a:r><a:rPr sz=\"100\"/><x:ext><a:rPr sz=\"1800\"/></x:ext><x:rPr sz=\"1800\"/><a:t>GONE</a:t></a:r>"
                            + "<a:fld><a:rPr sz=\"100\"/><a:t>GONE</a:t></a:fld>"
                            + "<a:r><a:rPr sz=\"1800\"/><x:ext><a:rPr sz=\"100\"/></x:ext><a:t>Kept one</a:t></a:r>"
                            + "<a:r><a:t> kept two</a:t></a:r>"))),
                    LIMITS);

            assertEquals("## Slide 1\n\nKept one kept two", text.strip());
        }

        @Test
        @DisplayName("elements without a namespace are no runs of the slide")
        void withoutNamespace() {
            String text = extractor.extract(OfficeFixtures.zip(Map.of("ppt/slides/slide1.xml", slide(
                    "<r/><fld/><a:r><rPr sz=\"100\"/><a:t>Kept</a:t></a:r><a:r><a:rPr sz=\"100\"/><a:t>GONE</a:t></a:r>"))), LIMITS);

            assertEquals("## Slide 1\n\nKept", text.strip());
        }

        @Test
        @DisplayName("what stands in an extension list neither hides a slide, lists one, nor is its text")
        void extensionLists() {
            String extension = "<p:extLst><p:ext><p:sld show=\"0\"><a:r><a:t>EXTRA</a:t></a:r></p:sld></p:ext></p:extLst>";
            String listed = presentation("a").replace("</p:presentation>",
                    "<p:extLst><p:ext><p:sldIdLst><p:sldId r:id=\"b\"/></p:sldIdLst></p:ext></p:extLst></p:presentation>");
            String text = extractor.extract(
                    OfficeFixtures.zip(parts("ppt/slides/slide1.xml", text("Kept").replace("</p:sld>", extension + "</p:sld>"),
                            "ppt/slides/slide2.xml", text("UNLISTED"), "ppt/presentation.xml", listed, "ppt/_rels/presentation.xml.rels",
                            relationships("a|" + TRANSITIONAL + "slide|slides/slide1.xml", "b|" + TRANSITIONAL + "slide|slides/slide2.xml"))),
                    LIMITS);

            assertEquals("## Slide 1\n\nKept", text.strip());
        }

        @Test
        @DisplayName("a relationship is named by the id of the relationships namespace, not by another one's")
        void foreignRelationshipId() {
            String listed = presentation("a").replace("<p:sldId ", "<p:sldId xmlns:x=\"urn:x\" x:id=\"b\" ");
            assertTrue(listed.contains("x:id"));
            String text = extractor.extract(OfficeFixtures.zip(parts("ppt/slides/slide1.xml", text("Kept"), "ppt/slides/slide2.xml", text("OTHER"),
                    "ppt/presentation.xml", listed, "ppt/_rels/presentation.xml.rels",
                    relationships("a|" + TRANSITIONAL + "slide|slides/slide1.xml", "b|" + TRANSITIONAL + "slide|slides/slide2.xml"))), LIMITS);

            assertEquals("## Slide 1\n\nKept", text.strip());
        }

        @Test
        @DisplayName("only the slide itself is marked as hidden, and only the presentation's own list has its slides")
        void nestedNames() {
            String nested = "<x:a><p:sldIdLst><p:sldId r:id=\"b\"/></p:sldIdLst></x:a><p:sldIdLst>";
            String listed = presentation("x:a", "a").replace("<p:sldIdLst>", nested).replace("<p:presentation ",
                    "<p:presentation xmlns:x=\"urn:x\" ");
            String slide = text("Kept").replace("<p:cSld>", "<x:a><p:sld show=\"0\"/></x:a><p:cSld>");
            String text = extractor.extract(OfficeFixtures.zip(parts("ppt/slides/slide1.xml", slide, "ppt/slides/slide2.xml", text("UNLISTED"),
                    "ppt/presentation.xml", listed, "ppt/_rels/presentation.xml.rels",
                    relationships("a|" + TRANSITIONAL + "slide|slides/slide1.xml", "b|" + TRANSITIONAL + "slide|slides/slide2.xml"))), LIMITS);

            assertEquals("## Slide 1\n\nKept", text.strip());
        }

        @Test
        @DisplayName("of alternative content one branch is read")
        void alternatives() {
            String text = extractor.extract(OfficeFixtures.zip(Map.of("ppt/slides/slide1.xml", slide("<mc:AlternateContent>"
                    + "<mc:Choice Requires=\"x\"><a:r><a:t>GONE</a:t></a:r></mc:Choice><mc:Fallback><a:r><a:t>Kept</a:t></a:r></mc:Fallback>"
                    + "</mc:AlternateContent>"))), LIMITS);

            assertEquals("## Slide 1\n\nKept", text.strip());
        }
    }

    @Nested
    @DisplayName("Excel")
    class Excel {

        private static final String NS = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"";

        private final ExcelTextExtractor extractor = new ExcelTextExtractor();

        private static String workbook(String sheets) {
            return "<workbook " + NS + "><sheets>" + sheets + "</sheets></workbook>";
        }

        private static String sheet(String rows) {
            return "<worksheet " + NS + "><sheetData>" + rows + "</sheetData></worksheet>";
        }

        private static String row(int number, String attributes, String cell) {
            return "<row r=\"" + number + "\" " + attributes + "><c r=\"A" + number + "\" " + cell + "</c></row>";
        }

        private static String inline(String text) {
            return "t=\"inlineStr\"><is><t>" + text + "</t></is>";
        }

        @Test
        @DisplayName("sheets, strings and tables are the ones the relationships name")
        void partsByRelationship() {
            String text = extractor.extract(OfficeFixtures.zip(parts("_rels/.rels", relationships("a|" + STRICT + "officeDocument|book/main.xml"),
                    "xl/workbook.xml", workbook("<sheet name=\"DECOY\" r:id=\"a\"/>"), "xl/worksheets/sheet1.xml", sheet(row(1, "", inline("DECOY"))),
                    "book/main.xml", workbook("<sheet name=\"Data\" r:id=\"a\"/><sheet name=\"Tucked\" state=\"hidden\" r:id=\"b\"/>"),
                    "book/_rels/main.xml.rels", relationships("a|" + STRICT + "worksheet|tabs/data.xml", "b|" + STRICT + "worksheet|tabs/hidden.xml",
                            "c|" + STRICT + "sharedStrings|words.xml"),
                    "book/words.xml", "<sst " + NS + "><si><t>Header</t></si></sst>",
                    "book/tabs/data.xml", sheet(row(1, "", "t=\"s\"><v>0</v>") + row(2, "hidden=\"1\"", inline("Filtered"))),
                    "book/tabs/_rels/data.xml.rels", relationships("a|" + STRICT + "table|../t/one.xml"),
                    "book/t/one.xml", "<table " + NS + "><autoFilter ref=\"A1:A2\"/></table>",
                    "book/tabs/hidden.xml", sheet(row(1, "", inline("TUCKED"))))), LIMITS);

            assertTrue(text.contains("## Data") && text.contains("Header") && text.contains("Filtered"), text);
            assertFalse(text.contains("DECOY") || text.contains("TUCKED"), text);
        }

        @Test
        @DisplayName("a table only the last walk brings up is not read, so a row it may have filtered is refused, not dropped")
        void tableNamedInTheLastWalk() {
            Map<String, String> file = new LinkedHashMap<>();
            for (int i = 1; i <= 17; i++) {
                file.put("xl/worksheets/sheet" + i + ".xml", sheet(""));
            }
            file.putAll(parts("_rels/.rels", relationships("a|" + STRICT + "officeDocument|book/main.xml"),
                    "book/main.xml", workbook("<sheet name=\"Data\" r:id=\"a\"/>"),
                    "book/_rels/main.xml.rels", relationships("a|" + STRICT + "worksheet|tabs/data.xml"),
                    "book/tabs/data.xml", sheet(row(1, "", inline("Header")) + row(2, "hidden=\"1\"", inline("Filtered"))),
                    "book/tabs/_rels/data.xml.rels", relationships("a|" + STRICT + "table|../t/one.xml"),
                    "book/t/one.xml", "<table " + NS + "><autoFilter ref=\"A1:A2\"/></table>"));
            var onePart = new ExtractionLimits(LIMITS.maxCharacters(), 1, LIMITS.maxRowsPerSheet(), LIMITS.maxColumnsPerSheet(),
                    LIMITS.maxUncompressedBytes(), LIMITS.maxDuration(), true);

            assertThrows(UnreadableDocumentException.class, () -> extractor.extract(OfficeFixtures.zip(file), onePart));

            file.put("book/tabs/data.xml", sheet(row(1, "", inline("Header"))));
            assertTrue(extractor.extract(OfficeFixtures.zip(file), onePart).contains("Header"), "nothing hidden, nothing to decide");
        }

        @Test
        @DisplayName("a sheet without a relationship, in a workbook without a relationship part, is read by its name")
        void sheetWithoutRelationship() {
            String text = extractor.extract(OfficeFixtures.zip(parts("xl/workbook.xml", workbook("<sheet name=\"One\"/>"),
                    "xl/worksheets/sheet1.xml", sheet(row(1, "", inline("Found"))))), LIMITS);
            assertTrue(text.contains("Found"), text);
        }

        @Test
        @DisplayName("a sheet the workbook does not list is not read; without a relationship part the names decide")
        void unlistedSheets() {
            Map<String, String> file = parts("xl/workbook.xml", workbook("<sheet name=\"One\" r:id=\"a\"/>"),
                    "xl/worksheets/sheet1.xml", sheet(row(1, "", inline("Listed"))),
                    "xl/worksheets/sheet2.xml", sheet(row(1, "", inline("Unlisted"))));
            assertTrue(extractor.extract(OfficeFixtures.zip(file), LIMITS).contains("Unlisted"), "a generator without relationships");

            file.put("xl/_rels/workbook.xml.rels", relationships("a|" + TRANSITIONAL + "worksheet|worksheets/sheet1.xml"));
            String text = extractor.extract(OfficeFixtures.zip(file), LIMITS);
            assertTrue(text.contains("Listed") && !text.contains("Unlisted"), text);

            file.put("xl/_rels/workbook.xml.rels", relationships("z|" + TRANSITIONAL + "worksheet|worksheets/sheet1.xml"));
            assertFalse(extractor.extract(OfficeFixtures.zip(file), LIMITS).contains("Unlisted"));
        }
    }

    @Test
    @DisplayName("the format follows from the main part's content type, else from the part names")
    void format() {
        String main = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
        String rels = relationships("a|" + TRANSITIONAL + "officeDocument|custom/main.xml");
        assertEquals(OpenXmlPackage.WORD_MIME, OpenXmlPackage.detectOfficeFormat(OfficeFixtures.zip(
                parts("[Content_Types].xml", contentTypes("custom/main.xml", main), "_rels/.rels", rels, "custom/main.xml", "<x/>")), LIMITS));
        assertEquals(OpenXmlPackage.WORD_MIME, OpenXmlPackage.detectOfficeFormat(OfficeFixtures.zip(
                parts("xl/a.xml", "<x/>", "_rels/.rels", rels, "[Content_Types].xml", contentTypes("custom/main.xml", main))), LIMITS));
        assertEquals(OpenXmlPackage.EXCEL_MIME, OpenXmlPackage.detectOfficeFormat(OfficeFixtures.zip(
                parts("[Content_Types].xml", contentTypes("custom/main.xml", "application/xml"), "_rels/.rels", rels, "xl/a.xml", "<x/>")), LIMITS));
        assertNull(OpenXmlPackage.detectOfficeFormat(OfficeFixtures.zip(parts("[Content_Types].xml", "<broken", "_rels/.rels", rels)), LIMITS));
    }
}
