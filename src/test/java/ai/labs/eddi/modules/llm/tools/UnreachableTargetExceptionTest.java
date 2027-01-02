/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.PdfReaderTool;
import ai.labs.eddi.modules.llm.tools.impl.WebScraperTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * Security review 2027-01-01, A4-3: the web and PDF tools told a chat user
 * whether an internal host name exists.
 */
@DisplayName("A refused host reads the same whether or not its name exists")
class UnreachableTargetExceptionTest {

    private final IllegalArgumentException internal = refusal("http://jira.corp.example/",
            host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{10, 0, 0, 7})});
    private final IllegalArgumentException unknown = refusal("http://nosuch.corp.example/", host -> {
        throw new UnknownHostException(host);
    });

    private OutboundHttp http;
    private WebScraperTool scraper;
    private PdfReaderTool pdf;

    @BeforeEach
    void setUp() {
        http = mock(OutboundHttp.class);
        scraper = new WebScraperTool(http, new HtmlToMarkdownConverter());
        pdf = new PdfReaderTool(http, new AttachmentTextExtractor(10000));
    }

    private static IllegalArgumentException refusal(String url, UrlValidationUtils.HostResolver resolver) {
        return assertThrows(IllegalArgumentException.class, () -> UrlValidationUtils.validateUrl(url, resolver));
    }

    private static String answer(Executable call) {
        return assertThrows(ToolFailureException.class, call).getMessage();
    }

    @Test
    @DisplayName("the exceptions themselves keep the reason, for the log")
    void reasonIsKept() {
        assertTrue(internal.getMessage().contains("private/internal"), internal.getMessage());
        assertTrue(unknown.getMessage().contains("Cannot resolve hostname"), unknown.getMessage());
    }

    @Test
    @DisplayName("every web and PDF tool gives one answer, for the first URL and for a redirect hop")
    void toolsAnswerAlike() throws Exception {
        List<Function<String, Executable>> tools = List.of(
                url -> () -> scraper.extractWebPageText(url),
                url -> () -> scraper.extractLinks(url, null),
                url -> () -> scraper.extractWithSelector(url, "p"),
                url -> () -> scraper.extractMetadata(url),
                url -> () -> pdf.extractTextFromPdf(url),
                url -> () -> pdf.extractTextFromPdfPages(url, 1, 2),
                url -> () -> pdf.getPdfInfo(url));
        for (var tool : tools) {
            String firstUrl = answer(tool.apply("http://10.0.0.7/"));
            // The facade refuses a hop with the validator's message and cause.
            doThrow(new OutboundBlockedException(internal.getMessage(), internal)).when(http).send(any(), any());
            String toInternal = answer(tool.apply("http://93.184.216.34/"));
            doThrow(new OutboundBlockedException(unknown.getMessage(), unknown)).when(http).send(any(), any());
            String toUnknown = answer(tool.apply("http://93.184.216.34/"));

            assertEquals(toInternal, toUnknown);
            assertEquals(firstUrl, toUnknown);
            assertTrue(toUnknown.endsWith(UnreachableTargetException.CALLER_MESSAGE), toUnknown);
        }
    }

    @Test
    @DisplayName("a log line names a refused host, never the query of a malformed URL")
    void logReason() {
        assertEquals(internal.getMessage(), UnreachableTargetException.reasonForLog(new OutboundBlockedException(internal.getMessage(), internal)));
        var malformed = refusal("https://files.example.com/a b?sig=s3cret", host -> new InetAddress[0]);
        assertTrue(malformed.getMessage().contains("s3cret"), "the input this is about");
        assertEquals("IllegalArgumentException", UnreachableTargetException.reasonForLog(malformed));
    }

    @Test
    @DisplayName("a refusal after connecting does not name the address it reached; other failures keep their message")
    void otherFailures() {
        assertEquals(UnreachableTargetException.CALLER_MESSAGE, UnreachableTargetException.reasonForCaller(
                new OutboundBlockedException("Request refused: the connection reached 10.0.0.7", true)));

        var scheme = assertThrows(IllegalArgumentException.class, () -> UrlValidationUtils.validateUrl("ftp://example.com/"));
        assertEquals(scheme.getMessage(), UnreachableTargetException.reasonForCaller(scheme));
        assertNotEquals(UnreachableTargetException.CALLER_MESSAGE, scheme.getMessage());
    }
}
