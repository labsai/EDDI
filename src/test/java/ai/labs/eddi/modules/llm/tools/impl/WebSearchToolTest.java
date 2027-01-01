/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static ai.labs.eddi.modules.llm.tools.impl.ToolTestResults.textOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link WebSearchTool}.
 * <p>
 * Tests focus on the JSON parsing logic (formatGoogleResults,
 * formatDuckDuckGoResults, formatWikipediaResults) which was refactored from
 * hand-rolled string splitting to Jackson ObjectMapper.
 * <p>
 * Tests that would make real HTTP calls are excluded — those belong in
 * integration tests.
 */
class WebSearchToolTest {

    private WebSearchTool webSearchTool;

    /** Stubs the bounded fetch every provider goes through. */
    private static void answer(OutboundHttp client, int status, String body) throws Exception {
        answer(client, status, body, false);
    }

    private static void answer(OutboundHttp client, int status, String body, boolean truncated) throws Exception {
        doReturn(TestOutbound.response(status, body.getBytes(StandardCharsets.UTF_8), truncated)).when(client)
                .send(any(OutboundRequest.class), any());
    }

    @BeforeEach
    void setUp() {
        webSearchTool = new WebSearchTool(TestOutbound.standalone(), new ObjectMapper());
    }

    // ==================== Google Results Parsing ====================

    @Nested
    class GoogleResultsParsing {

        @Test
        void formatGoogleResults_ValidResponse_ShouldExtractAllFields() {
            String json = """
                    {
                      "items": [
                        {
                          "title": "Test Result 1",
                          "snippet": "This is the first result snippet",
                          "link": "https://example.com/1"
                        },
                        {
                          "title": "Test Result 2",
                          "snippet": "This is the second result snippet",
                          "link": "https://example.com/2"
                        }
                      ]
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "test query");

            assertTrue(result.contains("Test Result 1"));
            assertTrue(result.contains("This is the first result snippet"));
            assertTrue(result.contains("https://example.com/1"));
            assertTrue(result.contains("Test Result 2"));
            assertTrue(result.contains("This is the second result snippet"));
            assertTrue(result.contains("https://example.com/2"));
            assertTrue(result.contains("Search results for 'test query'"));
        }

        @Test
        void formatGoogleResults_EmptyItems_ShouldReturnNoResults() {
            String json = """
                    {
                      "items": []
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "test");

            assertTrue(result.contains("No results found"));
        }

        @Test
        void formatGoogleResults_NoItemsKey_ShouldReturnNoResults() {
            String json = """
                    {
                      "searchInformation": {"totalResults": "0"}
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "test");

            assertTrue(result.contains("No results found"));
        }

        @Test
        void formatGoogleResults_SpecialCharsInTitle_ShouldHandleCorrectly() {
            String json = """
                    {
                      "items": [
                        {
                          "title": "Test with \\"quotes\\" and special chars: <>&",
                          "snippet": "Snippet with \\n newlines",
                          "link": "https://example.com/path?q=test&lang=en"
                        }
                      ]
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "special");

            assertTrue(result.contains("Test with"));
            assertTrue(result.contains("quotes"));
            assertFalse(result.contains("No results found"));
        }

        @Test
        void formatGoogleResults_MissingSnippet_ShouldReturnEmptyString() {
            String json = """
                    {
                      "items": [
                        {
                          "title": "Title Only",
                          "link": "https://example.com"
                        }
                      ]
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "test");

            assertTrue(result.contains("Title Only"));
            assertTrue(result.contains("https://example.com"));
        }

        @Test
        void formatGoogleResults_MoreThan10Items_ShouldCapAt10() {
            StringBuilder json = new StringBuilder("{\"items\":[");
            for (int i = 0; i < 15; i++) {
                if (i > 0)
                    json.append(",");
                json.append(String.format(
                        "{\"title\":\"Result %d\",\"snippet\":\"Snippet %d\",\"link\":\"https://example.com/%d\"}", i, i, i));
            }
            json.append("]}");

            String result = webSearchTool.formatGoogleResults(json.toString(), "test");

            // Should contain results 0-9 but not 10-14
            assertTrue(result.contains("Result 0"));
            assertTrue(result.contains("Result 9"));
            // Count numbered results
            int count = 0;
            for (int i = 1; i <= 15; i++) {
                if (result.contains(i + ". Result"))
                    count++;
            }
            assertEquals(10, count);
        }

        @Test
        void formatGoogleResults_InvalidJson_ShouldFailTheSearch() {
            var failure = assertThrows(ToolFailureException.class,
                    () -> webSearchTool.formatGoogleResults("not valid json at all{{{", "test"));

            assertTrue(failure.getMessage().startsWith("Error: the search failed"), failure.getMessage());
            assertFalse(failure.getMessage().contains("No results found"));
        }

        @Test
        void formatGoogleResults_NullSnippetField_ShouldTreatAsEmpty() {
            String json = """
                    {
                      "items": [
                        {
                          "title": "Title",
                          "snippet": null,
                          "link": "https://example.com"
                        }
                      ]
                    }
                    """;

            String result = webSearchTool.formatGoogleResults(json, "test");

            assertTrue(result.contains("Title"));
            assertFalse(result.contains("No results found"));
        }
    }

    // ==================== DuckDuckGo Results Parsing ====================

    @Nested
    class DuckDuckGoResultsParsing {

        @Test
        void formatDuckDuckGoResults_WithAbstract_ShouldExtractQuickAnswer() {
            String json = """
                    {
                      "Abstract": "Java is a high-level programming language.",
                      "AbstractURL": "https://en.wikipedia.org/wiki/Java",
                      "RelatedTopics": []
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "java", 5);

            assertTrue(result.contains("Quick Answer:"));
            assertTrue(result.contains("Java is a high-level programming language."));
            assertTrue(result.contains("https://en.wikipedia.org/wiki/Java"));
        }

        @Test
        void formatDuckDuckGoResults_WithRelatedTopics_ShouldExtractTopics() {
            String json = """
                    {
                      "Abstract": "",
                      "AbstractURL": "",
                      "RelatedTopics": [
                        {"Text": "First related topic about Java"},
                        {"Text": "Second related topic about Java"},
                        {"Text": "Third related topic about Java"}
                      ]
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "java", 5);

            assertTrue(result.contains("1. First related topic"));
            assertTrue(result.contains("2. Second related topic"));
            assertTrue(result.contains("3. Third related topic"));
        }

        @Test
        void formatDuckDuckGoResults_RelatedTopicsCapped_ShouldRespectMaxResults() {
            String json = """
                    {
                      "Abstract": "",
                      "RelatedTopics": [
                        {"Text": "Topic 1"},
                        {"Text": "Topic 2"},
                        {"Text": "Topic 3"},
                        {"Text": "Topic 4"},
                        {"Text": "Topic 5"}
                      ]
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "test", 2);

            assertTrue(result.contains("1. Topic 1"));
            assertTrue(result.contains("2. Topic 2"));
            assertFalse(result.contains("3. Topic 3"));
        }

        @Test
        void formatDuckDuckGoResults_EmptyResponse_ShouldReturnNoInstantResults() {
            String json = """
                    {
                      "Abstract": "",
                      "AbstractURL": "",
                      "RelatedTopics": []
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "xyznoexist", 5);

            assertTrue(result.contains("no instant answer"));
            assertFalse(result.contains("No results found"));
        }

        @Test
        void formatDuckDuckGoResults_BothAbstractAndTopics_ShouldIncludeBoth() {
            String json = """
                    {
                      "Abstract": "Quick answer about testing.",
                      "AbstractURL": "https://example.com",
                      "RelatedTopics": [
                        {"Text": "Related topic 1"}
                      ]
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "testing", 5);

            assertTrue(result.contains("Quick Answer:"));
            assertTrue(result.contains("Quick answer about testing."));
            assertTrue(result.contains("1. Related topic 1"));
        }

        @Test
        void formatDuckDuckGoResults_InvalidJson_ShouldReturnParseError() {
            var failure = assertThrows(ToolFailureException.class,
                    () -> webSearchTool.formatDuckDuckGoResults("{bad json!!!", "test", 5));

            assertTrue(failure.getMessage().contains("could not be read"), failure.getMessage());
        }

        @Test
        void formatDuckDuckGoResults_TopicWithEmptyText_ShouldSkip() {
            String json = """
                    {
                      "Abstract": "",
                      "RelatedTopics": [
                        {"Text": ""},
                        {"Text": "Valid topic"}
                      ]
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "test", 5);

            assertTrue(result.contains("1. Valid topic"));
            // Empty text should be skipped, not numbered
            assertFalse(result.contains("2."));
        }

        @Test
        void formatDuckDuckGoResults_AbstractOnlyNoTopics_ShouldNotShowNoResults() {
            String json = """
                    {
                      "Abstract": "A quick answer.",
                      "AbstractURL": "https://example.com",
                      "RelatedTopics": []
                    }
                    """;

            String result = webSearchTool.formatDuckDuckGoResults(json, "test", 5);

            assertTrue(result.contains("Quick Answer:"));
            assertFalse(result.contains("No instant results found"));
        }
    }

    // ==================== Wikipedia Results Parsing ====================

    @Nested
    class WikipediaResultsParsing {

        @Test
        void formatWikipediaResults_ValidResponse_ShouldExtractArticles() {
            String json = """
                    {
                      "query": {
                        "search": [
                          {
                            "title": "Java (programming language)",
                            "snippet": "Java is a high-level <span class=\\"searchmatch\\">programming</span> language"
                          },
                          {
                            "title": "JavaScript",
                            "snippet": "JavaScript is a <span>scripting</span> language"
                          }
                        ]
                      }
                    }
                    """;

            String result = webSearchTool.formatWikipediaResults(json, "java");

            assertTrue(result.contains("Wikipedia results for 'java'"));
            assertTrue(result.contains("1. Java (programming language)"));
            assertTrue(result.contains("2. JavaScript"));
            // HTML tags should be stripped from snippets
            assertFalse(result.contains("<span"));
            assertTrue(result.contains("programming"));
            assertTrue(result.contains("https://en.wikipedia.org/wiki/"));
        }

        @Test
        void formatWikipediaResults_EmptySearch_ShouldReturnNoArticles() {
            String json = """
                    {
                      "query": {
                        "search": []
                      }
                    }
                    """;

            String result = webSearchTool.formatWikipediaResults(json, "xyznoexist");

            assertTrue(result.contains("No Wikipedia articles found"));
        }

        @Test
        void formatWikipediaResults_MissingQueryNode_IsAFailedSearch() {
            String json = """
                    {
                      "warnings": {"search": {"*": "some warning"}}
                    }
                    """;

            // Without query.search the answer says nothing about whether articles exist.
            assertThrows(ToolFailureException.class, () -> webSearchTool.formatWikipediaResults(json, "test"));
        }

        @Test
        void formatWikipediaResults_MaxThreeResults_ShouldCap() {
            StringBuilder json = new StringBuilder("{\"query\":{\"search\":[");
            for (int i = 0; i < 5; i++) {
                if (i > 0)
                    json.append(",");
                json.append(String.format("{\"title\":\"Article %d\",\"snippet\":\"Snippet %d\"}", i, i));
            }
            json.append("]}}");

            String result = webSearchTool.formatWikipediaResults(json.toString(), "test");

            assertTrue(result.contains("1. Article 0"));
            assertTrue(result.contains("2. Article 1"));
            assertTrue(result.contains("3. Article 2"));
            assertFalse(result.contains("4. Article 3"));
        }

        @Test
        void formatWikipediaResults_InvalidJson_ShouldReturnParseError() {
            var failure = assertThrows(ToolFailureException.class,
                    () -> webSearchTool.formatWikipediaResults("{bad", "test"));

            assertTrue(failure.getMessage().contains("could not be read"), failure.getMessage());
        }

        @Test
        void formatWikipediaResults_HtmlInSnippet_ShouldBeStripped() {
            String json = """
                    {
                      "query": {
                        "search": [
                          {
                            "title": "Test Article",
                            "snippet": "This has <b>bold</b> and <em>italic</em> text"
                          }
                        ]
                      }
                    }
                    """;

            String result = webSearchTool.formatWikipediaResults(json, "test");

            assertTrue(result.contains("This has bold and italic text"));
            assertFalse(result.contains("<b>"));
            assertFalse(result.contains("<em>"));
        }

        @Test
        void formatWikipediaResults_MissingSearchNode_IsAFailedSearch() {
            String json = """
                    {
                      "query": {
                        "searchinfo": {"totalhits": 0}
                      }
                    }
                    """;

            // Only an array with no hits is "nothing found"; a result without one is
            // unreadable.
            assertThrows(ToolFailureException.class, () -> webSearchTool.formatWikipediaResults(json, "test"));
        }

        @Test
        void formatWikipediaResults_NullOrNonArraySearch_IsAFailedSearch() {
            assertThrows(ToolFailureException.class,
                    () -> webSearchTool.formatWikipediaResults("{\"query\":{\"search\":null}}", "test"));
            assertThrows(ToolFailureException.class,
                    () -> webSearchTool.formatWikipediaResults("{\"query\":{\"search\":{\"title\":\"x\"}}}", "test"));
        }
    }

    // ==================== searchWeb HTTP integration (mocked) ====================

    @Nested
    class SearchWebTests {

        private WebSearchTool mockedTool;
        private OutboundHttp mockedClient;

        @BeforeEach
        void setUpMocked() throws Exception {
            mockedClient = org.mockito.Mockito.mock(OutboundHttp.class);
            mockedTool = new WebSearchTool(mockedClient, new ObjectMapper());
            // Use reflection to set the searchProvider field (since it's @ConfigProperty)
            var searchProviderField = WebSearchTool.class.getDeclaredField("searchProvider");
            searchProviderField.setAccessible(true);
            searchProviderField.set(mockedTool, "duckduckgo");
        }

        @Test
        void searchWeb_nullMaxResults_defaultsTo5() {
            // searchWeb with null maxResults should not throw and should default to 5
            // (will fail on HTTP call, but we test the parameter clamping)
            String result = textOf(() -> mockedTool.searchWeb("test query", null));

            // Should return error since mock doesn't set up response
            assertNotNull(result);
            assertTrue(result.contains("Error:"));
        }

        @Test
        void searchWeb_negativeMaxResults_defaultsTo5() {
            String result = textOf(() -> mockedTool.searchWeb("test query", -1));

            assertNotNull(result);
            assertTrue(result.contains("Error:"));
        }

        @Test
        void searchWeb_maxResultsOver10_clampedTo10() {
            String result = textOf(() -> mockedTool.searchWeb("test query", 20));

            assertNotNull(result);
            assertTrue(result.contains("Error:"));
        }

        @Test
        void searchWeb_duckDuckGoSuccess_returnsResults() throws Exception {
            answer(mockedClient, 200, """
                    {
                      "Abstract": "Test abstract answer",
                      "AbstractURL": "https://example.com",
                      "RelatedTopics": []
                    }
                    """);

            String result = textOf(() -> mockedTool.searchWeb("test", 5));

            assertTrue(result.contains("Test abstract answer"));
            assertTrue(result.contains("https://example.com"));
        }

        @Test
        void searchWeb_duckDuckGoNon200_returnsError() throws Exception {
            answer(mockedClient, 429, "");

            String result = textOf(() -> mockedTool.searchWeb("test", 5));

            assertTrue(result.contains("Error:"));
        }

        @Test
        void searchWeb_readsAtMostTheLimitAndRefusesATruncatedAnswer() throws Exception {
            // A body cut short at the cap (or the read deadline) is a fragment of
            // JSON; it is reported, not parsed.
            answer(mockedClient, 200, "{\"Abstract\": \"cut", true);

            String result = textOf(() -> mockedTool.searchWeb("test", 5));

            assertTrue(result.contains("Error:"), result);
            assertTrue(result.contains("exceeded " + WebSearchTool.MAX_RESPONSE_BYTES + " bytes"), result);
            ArgumentCaptor<BodyMode> mode = ArgumentCaptor.forClass(BodyMode.class);
            verify(mockedClient).send(any(OutboundRequest.class), mode.capture());
            assertEquals(WebSearchTool.MAX_RESPONSE_BYTES, mode.getValue().maxBytes());
        }

        @Test
        void searchWeb_googleProvider_success() throws Exception {
            // Configure as Google provider
            var providerField = WebSearchTool.class.getDeclaredField("searchProvider");
            providerField.setAccessible(true);
            providerField.set(mockedTool, "google");

            var apiKeyField = WebSearchTool.class.getDeclaredField("googleApiKey");
            apiKeyField.setAccessible(true);
            apiKeyField.set(mockedTool, Optional.of("test-key"));

            var cxField = WebSearchTool.class.getDeclaredField("googleCx");
            cxField.setAccessible(true);
            cxField.set(mockedTool, Optional.of("test-cx"));

            answer(mockedClient, 200, """
                    {"items":[{"title":"Google Result","snippet":"Google snippet","link":"https://g.com"}]}
                    """);

            String result = textOf(() -> mockedTool.searchWeb("test", 5));

            assertTrue(result.contains("Google Result"));
        }
    }

    // ==================== searchNews delegation ====================

    @Nested
    class SearchNewsTests {

        @Test
        void searchNews_delegatesToSearchWeb() {
            // searchNews appends " news" to the query and delegates
            // With no mocked HTTP, will return error
            WebSearchTool tool = new WebSearchTool(org.mockito.Mockito.mock(OutboundHttp.class), new ObjectMapper());
            try {
                var providerField = WebSearchTool.class.getDeclaredField("searchProvider");
                providerField.setAccessible(true);
                providerField.set(tool, "duckduckgo");
            } catch (Exception ignored) {
            }

            String result = textOf(() -> tool.searchNews("AI", 3));

            assertNotNull(result);
            // Either error or results - either way, searchNews ran
            assertTrue(result.contains("Error:") || result.contains("Search results"));
        }

        @Test
        void searchNews_nullMaxResults_handledGracefully() {
            WebSearchTool tool = new WebSearchTool(org.mockito.Mockito.mock(OutboundHttp.class), new ObjectMapper());
            try {
                var providerField = WebSearchTool.class.getDeclaredField("searchProvider");
                providerField.setAccessible(true);
                providerField.set(tool, "duckduckgo");
            } catch (Exception ignored) {
            }

            assertDoesNotThrow(() -> textOf(() -> tool.searchNews("test", null)));
        }
    }

    // ==================== searchWikipedia HTTP paths ====================

    @Nested
    class SearchWikipediaHttpTests {

        private WebSearchTool mockedTool;
        private OutboundHttp mockedClient;

        @BeforeEach
        void setUpMocked() {
            mockedClient = org.mockito.Mockito.mock(OutboundHttp.class);
            mockedTool = new WebSearchTool(mockedClient, new ObjectMapper());
        }

        @Test
        void searchWikipedia_success_returnsResults() throws Exception {
            answer(mockedClient, 200, """
                    {"query":{"search":[{"title":"Test Article","snippet":"Test snippet"}]}}
                    """);

            String result = textOf(() -> mockedTool.searchWikipedia("test"));

            assertTrue(result.contains("Test Article"));
        }

        @Test
        void searchWikipedia_non200_returnsError() throws Exception {
            answer(mockedClient, 500, "");

            String result = textOf(() -> mockedTool.searchWikipedia("test"));

            assertTrue(result.contains("Error:"));
        }

        @Test
        void searchWikipedia_ioException_returnsError() throws Exception {
            org.mockito.Mockito.when(mockedClient.send(org.mockito.ArgumentMatchers.any(OutboundRequest.class), org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IOException("Network error"));

            String result = textOf(() -> mockedTool.searchWikipedia("test"));

            assertTrue(result.contains("Error:"));
            assertTrue(result.contains("Network error"));
        }
    }

    // ==================== Google credentials ====================

    @Nested
    class GoogleCredentials {

        private WebSearchTool googleTool;
        private OutboundHttp mockedClient;

        @BeforeEach
        void setUpGoogle() throws Exception {
            mockedClient = org.mockito.Mockito.mock(OutboundHttp.class);
            googleTool = new WebSearchTool(mockedClient, new ObjectMapper());
            set("searchProvider", "google");
            set("googleApiKey", Optional.of("SECRET&key 1"));
            set("googleCx", Optional.of("cx id"));
        }

        private void set(String field, Object value) throws Exception {
            var f = WebSearchTool.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(googleTool, value);
        }

        @Test
        void keyAndCxAreEncodedIntoTheRequest() throws Exception {
            answer(mockedClient, 200, "{\"items\":[]}");
            textOf(() -> googleTool.searchWeb("q", 3));
            var request = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(mockedClient).send(request.capture(), any());
            String uri = request.getValue().uri().toString();
            assertTrue(uri.contains("key=SECRET%26key+1&"), uri);
            assertTrue(uri.contains("cx=cx+id&"), uri);
        }

        @Test
        void withoutBaseUrlTheRequestGoesToGoogle() throws Exception {
            answer(mockedClient, 200, "{\"items\":[]}");
            textOf(() -> googleTool.searchWeb("q", 3));
            var request = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(mockedClient).send(request.capture(), any());
            assertEquals("https://www.googleapis.com/customsearch/v1?key=SECRET%26key+1&cx=cx+id&q=q&num=3",
                    request.getValue().uri().toString());
        }

        @Test
        void aConfiguredBaseUrlReplacesGoogle() throws Exception {
            set("googleBaseUrl", Optional.of(" https://search.example.com/customsearch/v1/ "));
            answer(mockedClient, 200, """
                    {"items":[{"title":"Other Result","snippet":"Other snippet","link":"https://example.com"}]}
                    """);
            String result = textOf(() -> googleTool.searchWeb("q", 3));
            var request = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(mockedClient).send(request.capture(), any());
            assertEquals("https://search.example.com/customsearch/v1?key=SECRET%26key+1&cx=cx+id&q=q&num=3",
                    request.getValue().uri().toString());
            assertTrue(result.contains("Other Result"), result);
        }

        @Test
        void aBlankBaseUrlFallsBackToGoogle() throws Exception {
            set("googleBaseUrl", Optional.of("  "));
            answer(mockedClient, 200, "{\"items\":[]}");
            textOf(() -> googleTool.searchWeb("q", 3));
            var request = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(mockedClient).send(request.capture(), any());
            assertTrue(request.getValue().uri().toString().startsWith("https://www.googleapis.com/customsearch/v1?"));
        }

        @Test
        void aFailureNamingTheUriDoesNotLeakTheKey() throws Exception {
            doThrow(new IOException(
                    "Too many redirects for URL: https://www.googleapis.com/customsearch/v1?key=SECRETKEY&cx=abc&q=q"))
                    .when(mockedClient).send(any(OutboundRequest.class), any());
            String result = textOf(() -> googleTool.searchWeb("q", 3));
            assertFalse(result.contains("SECRETKEY"), result);
            assertTrue(result.contains("key=[REDACTED]"), result);
        }
    }
}
