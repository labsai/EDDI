/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Teams file downloads")
class TeamsFileDownloaderTest {

    static final String APP = "1a2b3c4d-5e6f-4a1b-8c2d-3e4f5a6b7c8d";
    static final String TENANT = "9f8e7d6c-5b4a-4c3d-8e2f-1a0b9c8d7e6f";
    static final String HOST = "contoso-my.sharepoint.com";
    static final String TEMPAUTH_URL = "https://contoso-my.sharepoint.com/personal/u/_layouts/15/download.aspx?UniqueId=abc&tempauth=v1.eyJ";
    static final String PLAIN_URL = "https://contoso-my.sharepoint.com/personal/u/_layouts/15/download.aspx?UniqueId=abc";
    static final byte[] PDF = "%PDF-1.7 hello".getBytes();

    static final long DEADLINE = 1_000_000L + 60_000;

    private long now = 1_000_000L;
    private OutboundHttp http;
    private ConnectionResolver resolver;
    private TeamsFileDownloader downloader;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        http = mock(OutboundHttp.class);
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(resolver);
        downloader = new TeamsFileDownloader(http, instance, 1024, () -> now);
        when(resolver.oauthClientAuthMethodOf(anyString())).thenReturn(Optional.of(OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT));
        when(resolver.resolveService(anyString(), any(), any())).thenReturn(new ResolvedCredential("Authorization", "Bearer file-token"));
    }

    private void answer(int status, byte[] body) throws Exception {
        when(http.send(any(), any())).thenReturn(new OutboundResponse<>(status, "", Map.of(), URI.create(PLAIN_URL), List.of(), body, false));
    }

    private static ChannelIntegrationConfiguration integration(boolean fileConnection) {
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("helpdesk");
        integration.setChannelType(TeamsChannelType.ID);
        Map<String, String> pc = new HashMap<>();
        pc.put(TeamsChannelType.KEY_APP_ID, APP);
        pc.put(TeamsChannelType.KEY_TENANT_ID, TENANT);
        pc.put(TeamsChannelType.KEY_FILES, "true");
        if (fileConnection) {
            pc.put(TeamsChannelType.KEY_FILE_HOST, HOST);
            pc.put(TeamsChannelType.KEY_FILE_CONNECTION, "teams-files");
        }
        integration.setPlatformConfig(pc);
        return integration;
    }

    private TeamsFileDownloader.Outcome download(ChannelIntegrationConfiguration integration, TeamsFileDownloader.FileRef file) {
        return downloader.download(integration, file, DEADLINE);
    }

    private static TeamsFileDownloader.FileRef file(String name, String url) {
        return new TeamsFileDownloader.FileRef(name, "pdf", url, TENANT);
    }

    private OutboundRequest sentRequest() throws Exception {
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(request.capture(), any());
        return request.getValue();
    }

    @Test
    @DisplayName("only https SharePoint hosts with the default port and no user info are fetched")
    void allowedTargets() {
        assertTrue(TeamsFileDownloader.allowedTarget(URI.create(PLAIN_URL)));
        assertTrue(TeamsFileDownloader.allowedTarget(URI.create("https://Contoso.SharePoint.com:443/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("http://contoso-my.sharepoint.com/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://evilsharepoint.com/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://sharepoint.com/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://a.b.sharepoint.com/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://contoso.sharepoint.com.evil.example/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://user@contoso.sharepoint.com/x")));
        assertFalse(TeamsFileDownloader.allowedTarget(URI.create("https://contoso.sharepoint.com:8443/x")));
    }

    @Test
    @DisplayName("tempauth is found case-insensitively and only as a parameter name")
    void tempauth() {
        assertTrue(TeamsFileDownloader.hasTempauth(URI.create(TEMPAUTH_URL)));
        assertTrue(TeamsFileDownloader.hasTempauth(URI.create("https://h.sharepoint.com/x?a=1&TempAuth=y")));
        assertFalse(TeamsFileDownloader.hasTempauth(URI.create("https://h.sharepoint.com/x?tempauthx=1&b=tempauth")));
        assertFalse(TeamsFileDownloader.hasTempauth(URI.create(PLAIN_URL)));
    }

    @Test
    @DisplayName("only file download attachments are taken from an activity")
    void fileAttachments() throws Exception {
        var activity = new ObjectMapper().readTree("""
                {"attachments":[
                  {"contentType":"text/html","content":"<p>hi</p>"},
                  {"contentType":"application/vnd.microsoft.teams.file.download.info","name":"report.pdf",
                   "content":{"downloadUrl":"%s","fileType":"pdf","tenantId":"%s"}}]}""".formatted(TEMPAUTH_URL, TENANT));
        var files = TeamsFileDownloader.fileAttachments(activity);
        assertEquals(1, files.size());
        assertEquals("report.pdf", files.get(0).name());
        assertEquals(TEMPAUTH_URL, files.get(0).downloadUrl());
        assertFalse(files.get(0).toString().contains("tempauth"), "the URL is a credential and never printed");
    }

    @Test
    @DisplayName("a tempauth link is fetched without a token, no redirects, strict SSRF, refused whole when too large")
    void tempauthWithoutToken() throws Exception {
        answer(200, PDF);
        var outcome = download(integration(false), file("report.pdf", TEMPAUTH_URL));
        assertTrue(outcome.ok());
        assertArrayEquals(PDF, outcome.bytes());
        OutboundRequest request = sentRequest();
        assertNull(request.headers().get("Authorization"));
        assertEquals(RedirectPolicy.NEVER, request.redirectOverride());
        assertEquals(SsrfPolicy.STRICT, request.ssrfOverride());
        ArgumentCaptor<BodyMode<?>> mode = ArgumentCaptor.forClass(BodyMode.class);
        verify(http).send(any(), mode.capture());
        assertEquals(BodyMode.OnOverflow.FAIL, mode.getValue().onOverflow());
        assertEquals(1024, mode.getValue().maxBytes());
    }

    @Test
    @DisplayName("the URL is sent exactly as received, percent-encoding and quotes included")
    void urlKeptAsReceived() throws Exception {
        answer(200, PDF);
        String raw = "https://contoso-my.sharepoint.com/personal/o'brien/Doc%20One.pdf?UniqueId=%7Babc%7D&tempauth=v1.a%2Bb";
        download(integration(false), file("Doc One.pdf", raw));
        assertEquals(raw, sentRequest().uri().toString());
    }

    @Test
    @DisplayName("without tempauth and without a file connection nothing is fetched")
    void noTokenNoTempauth() throws Exception {
        var outcome = download(integration(false), file("report.pdf", PLAIN_URL));
        assertEquals("no_token", outcome.refused());
        verify(http, never()).send(any(), any());
    }

    @Test
    @DisplayName("the file connection's token is sent to its own host")
    void tokenForTheConfiguredHost() throws Exception {
        answer(200, PDF);
        var outcome = download(integration(true), file("report.pdf", PLAIN_URL));
        assertTrue(outcome.ok());
        assertEquals(List.of("Bearer file-token"), sentRequest().headers().get("Authorization"));
        verify(resolver).requireServiceIdentity("${connection:teams-files}", APP, TeamsChannelType.tokenUrl(TENANT),
                "https://" + HOST + "/.default");
        verify(resolver).resolveService(eq("${connection:teams-files}"), eq(URI.create(PLAIN_URL)),
                eq(Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS)));
    }

    @Test
    @DisplayName("no token goes to another SharePoint host, another tenant's file, or with a secret-based connection")
    void noTokenElsewhere() throws Exception {
        answer(200, PDF);
        String otherHost = "https://fabrikam-my.sharepoint.com/personal/u/download.aspx?UniqueId=abc";
        assertEquals("no_token", download(integration(true), file("a.pdf", otherHost)).refused());
        assertEquals("no_token",
                download(integration(true), new TeamsFileDownloader.FileRef("a.pdf", "pdf", PLAIN_URL, "0" + TENANT.substring(1)))
                        .refused());
        when(resolver.oauthClientAuthMethodOf(anyString())).thenReturn(Optional.of(OAuthConfig.CLIENT_AUTH_BASIC));
        assertEquals("no_token", download(integration(true), file("a.pdf", PLAIN_URL)).refused());
        verify(http, never()).send(any(), any());
        verify(resolver, never()).resolveService(anyString(), any(), any());
    }

    @Test
    @DisplayName("when no token can be obtained, a tempauth link is still fetched without one")
    void tempauthFallback() throws Exception {
        answer(200, PDF);
        doThrow(new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "down")).when(resolver)
                .requireServiceIdentity(anyString(), anyString(), anyString(), anyString());
        var outcome = download(integration(true), file("report.pdf", TEMPAUTH_URL));
        assertTrue(outcome.ok());
        assertNull(sentRequest().headers().get("Authorization"));
    }

    @Test
    @DisplayName("a redirect is a failure, a too-large body is refused, other hosts and executables are never fetched")
    void refusals() throws Exception {
        answer(302, null);
        assertEquals("http_302", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused());

        when(http.send(any(), any())).thenThrow(new BodyTooLargeException(1024));
        assertEquals("too_large", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused());

        assertEquals("host_not_allowed",
                download(integration(false), file("a.pdf", "https://evil.example/x?tempauth=1")).refused());
        assertEquals("bad_url", download(integration(false), file("a.pdf", "https://x y")).refused());
        assertEquals("executable", download(integration(false), file("setup.exe", TEMPAUTH_URL)).refused());
    }

    @Test
    @DisplayName("content that is an executable is refused after the download")
    void executableContent() throws Exception {
        answer(200, new byte[]{'M', 'Z', 0, 0, 1, 2, 3});
        assertEquals("executable", download(integration(false), file("invoice.pdf", TEMPAUTH_URL)).refused());
    }

    @Test
    @DisplayName("a download is not started when the message's deadline is too close, and is given only the time left")
    void deadline() throws Exception {
        answer(200, PDF);
        now = DEADLINE - 1_000;
        assertEquals("timeout", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused());
        verify(http, never()).send(any(), any());
        now = DEADLINE - 5_000;
        assertTrue(download(integration(false), file("a.pdf", TEMPAUTH_URL)).ok());
        assertEquals(Duration.ofMillis(5_000), sentRequest().timeoutOverride());
    }

    @Test
    @DisplayName("a downloaded file keeps its slot until it is closed, once; a refused one holds none")
    void slotsAreHeldUntilClosed() throws Exception {
        answer(404, null);
        for (int i = 0; i <= TeamsFileDownloader.MAX_CONCURRENT_DOWNLOADS; i++) {
            assertEquals("http_404", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused());
        }
        answer(200, PDF);
        now = DEADLINE - TeamsFileDownloader.MIN_TIME_LEFT_MS;
        List<TeamsFileDownloader.Outcome> open = new ArrayList<>();
        for (int i = 0; i < TeamsFileDownloader.MAX_CONCURRENT_DOWNLOADS; i++) {
            open.add(download(integration(false), file("a.pdf", TEMPAUTH_URL)));
        }
        assertEquals("busy", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused());
        open.get(0).close();
        open.get(0).close();
        assertTrue(download(integration(false), file("a.pdf", TEMPAUTH_URL)).ok());
        assertEquals("busy", download(integration(false), file("a.pdf", TEMPAUTH_URL)).refused(), "closing twice frees one slot");
    }

    @Test
    @DisplayName("no token for a path outside /personal/ on a OneDrive host")
    void tokenOnlyForPersonalFiles() throws Exception {
        answer(200, PDF);
        String site = "https://contoso-my.sharepoint.com/sites/finance/download.aspx?UniqueId=abc";
        assertEquals("no_token", download(integration(true), file("a.pdf", site)).refused());
        for (String path : List.of("/personal/../sites/x", "/personal/%2e%2E/sites/x", "/personal/u/..%2f../sites/x", "/personal/./u/x")) {
            assertEquals("no_token", download(integration(true), file("a.pdf", "https://contoso-my.sharepoint.com" + path)).refused(), path);
        }
        verify(resolver, never()).resolveService(anyString(), any(), any());
    }

    @Test
    @DisplayName("a refused token is retried once without it while the link still carries tempauth")
    void refusedTokenFallsBackToTempauth() throws Exception {
        when(http.send(any(), any())).thenReturn(
                new OutboundResponse<>(401, "", Map.of(), URI.create(PLAIN_URL), List.of(), null, false),
                new OutboundResponse<>(200, "", Map.of(), URI.create(PLAIN_URL), List.of(), PDF, false));
        String url = "https://contoso-my.sharepoint.com/personal/u/download.aspx?UniqueId=abc&tempauth=v1.x";
        assertTrue(download(integration(true), file("a.pdf", url)).ok());
        ArgumentCaptor<OutboundRequest> requests = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http, times(2)).send(requests.capture(), any());
        assertEquals(List.of("Bearer file-token"), requests.getAllValues().get(0).headers().get("Authorization"));
        assertNull(requests.getAllValues().get(1).headers().get("Authorization"));
    }

    @Test
    @DisplayName("the stored type comes from the name where the content agrees, so a text file reaches the agent as text")
    void mimeTypeOf() {
        byte[] text = "a;b\n1;2\n".getBytes(StandardCharsets.UTF_8);
        byte[] zip = {0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00};
        byte[] png = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00};
        byte[] binary = {0x00, 0x01, 0x02, 0x03, 0x00, 0x05};
        String docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        assertEquals("text/plain", TeamsFileDownloader.mimeTypeOf("note.txt", text));
        assertEquals("text/csv", TeamsFileDownloader.mimeTypeOf("Report.CSV", text));
        assertEquals("application/json", TeamsFileDownloader.mimeTypeOf("a.json", "{}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("application/yaml", TeamsFileDownloader.mimeTypeOf("a.yml", text));
        assertEquals(docx, TeamsFileDownloader.mimeTypeOf("letter.docx", zip));
        assertEquals("text/plain", TeamsFileDownloader.mimeTypeOf("server.conf", text), "readable text under an unknown ending");
        // the content contradicts the name, or says enough by itself
        assertNull(TeamsFileDownloader.mimeTypeOf("note.txt", binary));
        assertNull(TeamsFileDownloader.mimeTypeOf("note.txt", png));
        assertNull(TeamsFileDownloader.mimeTypeOf("letter.docx", text));
        assertNull(TeamsFileDownloader.mimeTypeOf("scan.pdf", text));
        assertNull(TeamsFileDownloader.mimeTypeOf("scan.pdf", zip));
        assertNull(TeamsFileDownloader.mimeTypeOf("photo.png", png));
        assertNull(TeamsFileDownloader.mimeTypeOf("data.xyz", binary));
        assertNull(TeamsFileDownloader.mimeTypeOf("archive.zip", zip));
    }
}
