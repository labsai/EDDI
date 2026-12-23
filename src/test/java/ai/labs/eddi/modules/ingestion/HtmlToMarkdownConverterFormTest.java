/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.HtmlDocumentExtractor;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A form that holds the page is kept without its controls; a form that is one
 * of the page's controls goes as a whole.
 */
@DisplayName("HtmlToMarkdownConverter: forms")
class HtmlToMarkdownConverterFormTest {

    private static final String ARTICLE = "<h1>Opening hours</h1><p>The office is open from Monday to Friday, from nine to five. "
            + "On public holidays it is closed, and the emergency number applies.</p><p>Visitors register at the front desk with a photo ID, "
            + "and are collected there by the person they visit. Parking is behind the building.</p>";

    private static final String EXPECTED = """
            # Opening hours

            The office is open from Monday to Friday, from nine to five. On public holidays it is closed, and the emergency number applies.

            Visitors register at the front desk with a photo ID, and are collected there by the person they visit. Parking is behind the building.""";

    private static final String SEARCH = "<form action='/search'><label for=q>Search the site</label><input id=q name=q><button>Go</button></form>";
    private static final String LOGIN = "<form action='/login'><h2>Sign in</h2><input name=user><input name=password type=password>"
            + "<label><input type=checkbox> Remember me</label><p>Forgot your password? Ask the help desk.</p><input type=submit value=Login></form>";
    private static final String NEWSLETTER = "<form action='/subscribe'><h3>Newsletter</h3><p>News and offers once a month. You can unsubscribe at any time.</p>"
            + "<input type=email name=mail><button>Subscribe</button></form>";
    private static final String CONTACT = "<form action='/contact'><p>Write to us and we will call you back within two working days.</p><label>Name <input name=n></label>"
            + "<label>Subject <select name=s><option>Order<option>Complaint</select></label><textarea name=t>Your message</textarea>"
            + "<p>We store what you enter to answer your question, and delete it after a year.</p><input type=submit></form>";

    private static final String VIEW_STATE = "<input type=hidden name=__VIEWSTATE value='dDwtMTA4'>";

    private final HtmlToMarkdownConverter converter = new HtmlToMarkdownConverter();

    @ParameterizedTest
    @ValueSource(strings = {"id='aspnetForm' action='default.aspx'", "id='search' action='/search'", ""})
    @DisplayName("a page that is one form is read like the same page without it, whatever the form is called")
    void wholePage(String attributes) {
        String page = "<title>Opening hours</title><body><form " + attributes + ">" + VIEW_STATE
                + "<header>Contoso Ltd <input name=q type=text><button>Search</button></header><nav><a href=/>Home</a></nav>"
                + "<select name=language><option>English<option>German</select><div id=body>" + ARTICLE
                + "</div><footer>Imprint</footer></form></body>";

        assertEquals(EXPECTED, converter.convert(page, null));
    }

    @Test
    @DisplayName("short content is kept too when the page's main element or navigation is in the form")
    void landmarks() {
        String fields = "<input name=q><input name=from><input name=to>";

        assertEquals("Closed today.", converter.convert("<form>" + fields + "<main><p>Closed today.</p></main></form>", null));
        assertEquals("Closed today.", converter.convert("<form>" + fields + "<div role=main><p>Closed today.</p></div></form>", null));
        assertEquals("Closed today.", converter.convert("<form>" + fields + "<nav>Home</nav><p>Closed today.</p></form>", null));
    }

    @Test
    @DisplayName("without landmarks, the form with most of the page's text is the page")
    void withoutLandmarks() {
        assertEquals(EXPECTED, converter.convert("<body><div>Contoso Ltd</div><form><input name=q>" + ARTICLE + "</form></body>", null)
                .replace("Contoso Ltd\n\n", "").replace("Contoso Ltd\n", "").strip());
    }

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, LOGIN, NEWSLETTER, CONTACT})
    @DisplayName("a search box, a login, a newsletter or a contact form goes with all its text")
    void furniture(String form) {
        String around = "<title>Opening hours</title><body><div>%s</div>" + ARTICLE + "%s</body>";

        assertEquals(EXPECTED, converter.convert(around.formatted(form, ""), null));
        assertEquals(EXPECTED, converter.convert(around.formatted("", form), null));
        assertEquals(EXPECTED, converter.convert("<body><main>" + ARTICLE + form + "</main></body>", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {SEARCH, LOGIN, NEWSLETTER, CONTACT})
    @DisplayName("also when there is nothing else on the page, or inside the form that holds it")
    void furnitureAloneAndNested(String form) {
        assertEquals("# Contoso", converter.convert("<title>Contoso</title><body>" + form + "</body>", null));

        // A form's end tag inside another element leaves that element open, so the next
        // form stands in the first one.
        String nested = "<body><form><div>" + VIEW_STATE + "</form>" + ARTICLE + form + "</div></body>";
        assertEquals(EXPECTED, converter.convert(nested, null));
    }

    @Test
    @DisplayName("a form with a lot of text and a few fields is content, without its controls")
    void application() {
        String result = converter.convert("<title>Permit</title><body><div>Contoso</div><form><h1>Permit</h1><p>" + "Terms apply to all. ".repeat(40)
                + "</p><label>Name <input name=n value=Ann></label><select><option>One</select><textarea>Draft</textarea><button>Send</button></form></body>",
                null);

        assertTrue(result.contains("# Permit") && result.contains("Terms apply to all."), result);
        assertFalse(result.contains("Ann") || result.contains("One") || result.contains("Draft") || result.contains("Send"), result);
    }

    @Test
    @DisplayName("a form is content from 150 characters for each field to fill in")
    void textPerField() {
        for (int fields = 1; fields <= 3; fields++) {
            String page = "<form>" + "<input name=n>".repeat(fields) + "<p>%s</p></form>";

            assertEquals("", converter.convert(page.formatted("x".repeat(fields * 150 - 1)), null));
            assertEquals("x".repeat(fields * 150), converter.convert(page.formatted("x".repeat(fields * 150)), null));
        }
    }

    @Test
    @DisplayName("the form is a block: what stands around it is not joined to it")
    void block() {
        String result = converter.convert("<body>Before<form>" + ARTICLE.replaceAll("<[^>]+>", " ") + "</form>After</body>", null);

        assertTrue(result.startsWith("Before\n"), result);
        assertTrue(result.endsWith("\nAfter"), result);
    }

    @Test
    @DisplayName("a form that goes takes its fields out of every form around it, not only the next one")
    void threeNestedForms() {
        // Each </form> inside a <div> leaves that <div> open, so the next form stands
        // in it.
        String page = "<body><form><div></form><p>Keep this.</p><form><div></form><form><input name=a><input name=b></form></div></div></body>";
        assertEquals(1, Jsoup.parse(page).select("form form form").size(), "three forms, one in the other");

        assertEquals("Keep this.", converter.convert(page, null));
    }

    @Test
    @DisplayName("a field in what is removed as noise does not count")
    void fieldsInNoise() {
        String text = "x".repeat(200);
        String page = "<form><p>" + text + "</p><aside><input name=a><input name=b></aside></form>";

        assertEquals(text, converter.convert(page, null));
    }

    @Test
    @DisplayName("a form that is itself the page's main content holds the page")
    void formAsLandmark() {
        assertEquals("Closed today.", converter.convert("<form role=main><p>Closed today.</p><input name=q></form>", null));
    }

    private String extracted(String html) {
        return new HtmlDocumentExtractor(converter).extract(html.getBytes(StandardCharsets.UTF_8), ExtractionLimits.defaults());
    }

    @Test
    @DisplayName("the same holds for a mail and for an uploaded file")
    void mailAndUpload() {
        String html = "<body><form><p>Please approve the order.</p><input type=hidden name=id value=4711><input type=submit value=Approve></form></body>";

        assertEquals("Please approve the order.", converter.convertMail(html, 0));
        assertEquals("Hello Ann", converter.convertMail("<p>Hello Ann</p>" + SEARCH, 0));

        String upload = extracted("<body><form id=aspnetForm>" + VIEW_STATE + "<input name=q>" + ARTICLE + "</form></body>");
        assertTrue(upload.contains("Parking is behind the building."), upload);
        assertEquals(extracted("<body>" + ARTICLE + "</body>"), upload);
    }
}
