/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublicationSink.PublicationException;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.runtime.LogRecordRedactor;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The two publication sinks. The webhook is tested against a stub
 * {@link OutboundHttp}: STRICT SSRF refuses a loopback receiver, which is what
 * an end-to-end test would need.
 */
class CheckpointPublicationSinksTest {

    private static final String AUTH = "Bearer fixturefixturefixture";
    private static final AuditCheckpoint CHECKPOINT = new AuditCheckpoint("id-1", 12, "ab".repeat(32), 1_000L, 2_000L, 3, "cd".repeat(32),
            1_700_000_000_000L, 1, "ef".repeat(32), "ML-DSA-87", "c2lnbmF0dXJl", "eddi-audit-checkpoint-v1");

    private OutboundHttp http;
    private SecretResolver secrets;

    @BeforeEach
    void setUp() {
        http = mock(OutboundHttp.class);
        secrets = mock(SecretResolver.class);
    }

    private static AuditCheckpointPublicationSettings webhookSettings(String url, String authSecret) {
        return new AuditCheckpointPublicationSettings(false, true, Optional.ofNullable(url), "Authorization", Optional.ofNullable(authSecret),
                Duration.ofSeconds(5), 100);
    }

    private WebhookCheckpointPublicationSink webhook(String url, String authSecret) {
        return new WebhookCheckpointPublicationSink(webhookSettings(url, authSecret), http, secrets);
    }

    @SuppressWarnings("unchecked")
    private void answer(int status) throws IOException, InterruptedException {
        when(http.send(any(), any())).thenReturn(new OutboundResponse<>(status, "x", Map.of(), URI.create("https://audit.example.com"), List.of(),
                new byte[0], false));
    }

    private OutboundRequest sent() throws IOException, InterruptedException {
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(request.capture(), any());
        return request.getValue();
    }

    // === log ===

    @Test
    @DisplayName("the log line carries number, hash, root, key id, created and window, and survives the log redaction unchanged")
    void theLogLineSurvivesRedaction() {
        String hash = "0123456789abcdef".repeat(4);
        String line = LogCheckpointPublicationSink.line(CHECKPOINT, hash);

        assertEquals("audit-checkpoint format=eddi-audit-checkpoint-v1 number=12 hash=" + hash + " root=" + "cd".repeat(32) + " key-id="
                + "ef".repeat(32) + " key-version=1 created=1700000000000 from=1000 to=2000 leaves=3", line);
        assertEquals(line, LogRecordRedactor.rewrite(line), "the redactor must not touch a published line");
        assertFalse(line.contains(CHECKPOINT.signature()), "the signature is not logged");
        assertTrue(line.length() < 400, "one short line");
    }

    @Test
    @DisplayName("the log sink is on only when configured, and its logger has the documented name")
    void theLogSinkIsSwitchable() {
        assertEquals("eddi.audit.checkpoint.publication", LogCheckpointPublicationSink.LOGGER_NAME);
        assertFalse(new LogCheckpointPublicationSink(webhookSettings(null, null)).enabled());
        assertTrue(new LogCheckpointPublicationSink(new AuditCheckpointPublicationSettings(true, false, Optional.empty(), "Authorization",
                Optional.empty(), Duration.ofSeconds(5), 100)).enabled());
    }

    // === webhook ===

    @Test
    @DisplayName("the webhook POSTs the signed statement with strict SSRF, no redirects, an idempotency key and the vault-held auth header")
    void webhookPostsTheSignedStatement() throws Exception {
        when(secrets.resolveValue(eq("${vault:checkpoint-hook}"), eq(SecretAccess.outsideAgentGrants("audit checkpoint webhook")))).thenReturn(AUTH);
        answer(202);
        String statement = "eddi-audit-checkpoint-v1\nnumber=12\n";

        webhook("https://audit.example.com/checkpoints", "checkpoint-hook").publish(CHECKPOINT, statement, "aa".repeat(32));

        OutboundRequest request = sent();
        assertEquals("POST", request.method());
        assertEquals(URI.create("https://audit.example.com/checkpoints"), request.uri());
        assertSame(Profile.DEFAULT, request.profile());
        assertSame(SsrfPolicy.STRICT, request.ssrfOverride());
        assertSame(RedirectPolicy.NEVER, request.redirectOverride());
        assertEquals(List.of("eddi-audit-checkpoint-12-" + "aa".repeat(32)),
                request.headers().get(WebhookCheckpointPublicationSink.IDEMPOTENCY_HEADER));
        assertEquals(List.of("12"), request.headers().get(WebhookCheckpointPublicationSink.NUMBER_HEADER));
        assertEquals(List.of(AUTH), request.headers().get("Authorization"));
        JsonNode body = new ObjectMapper().readTree(new String(((RequestBody.BytesBody) request.body()).bytes(), StandardCharsets.UTF_8));
        assertEquals("eddi-audit-checkpoint-v1", body.get("format").asText());
        assertEquals(12, body.get("number").asLong());
        assertEquals("aa".repeat(32), body.get("hash").asText());
        assertEquals(statement, body.get("statement").asText());
        assertEquals(CHECKPOINT.signature(), body.get("signature").asText());
        assertEquals("ML-DSA-87", body.get("algorithm").asText());
        assertEquals("ef".repeat(32), body.get("keyId").asText());
        assertEquals(1, body.get("keyVersion").asInt());
        assertFalse(body.toString().contains(AUTH));
    }

    @Test
    @DisplayName("without an auth secret no auth header is sent")
    void noAuthHeaderWithoutSecret() throws Exception {
        answer(200);
        webhook("https://audit.example.com/c", null).publish(CHECKPOINT, "s", "aa".repeat(32));
        assertFalse(sent().headers().containsKey("Authorization"));
        verify(secrets, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("an auth secret that does not resolve sends nothing")
    void unresolvedAuthSecretSendsNothing() throws Exception {
        when(secrets.resolveValue(eq("${vault:checkpoint-hook}"), any())).thenReturn("${vault:checkpoint-hook}");
        PublicationException e = assertThrows(PublicationException.class,
                () -> webhook("https://audit.example.com/c", "checkpoint-hook").publish(CHECKPOINT, "s", "h"));
        assertTrue(e.getMessage().contains("vault"));
        verify(http, never()).send(any(), any());
    }

    @Test
    @DisplayName("an auth-secret that looks like a value rather than a vault name is refused, and never echoed")
    void aPlaintextAuthValueIsRefused() throws Exception {
        PublicationException e = assertThrows(PublicationException.class,
                () -> webhook("https://audit.example.com/c", AUTH).publish(CHECKPOINT, "s", "h"));
        assertFalse(e.getMessage().contains("fixture"), e.getMessage());
        verify(http, never()).send(any(), any());
        verify(secrets, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("a missing, invalid or non-https URL sends nothing")
    void badUrlsSendNothing() throws Exception {
        assertThrows(PublicationException.class, () -> webhook(null, null).publish(CHECKPOINT, "s", "h"));
        assertThrows(PublicationException.class, () -> webhook("http://audit.example.com/c", null).publish(CHECKPOINT, "s", "h"));
        assertThrows(PublicationException.class, () -> webhook("not a url", null).publish(CHECKPOINT, "s", "h"));
        verify(http, never()).send(any(), any());
    }

    @Test
    @DisplayName("a non-2xx answer or an unreachable receiver is a failure that carries no response body")
    void failuresAreReported() throws Exception {
        answer(500);
        PublicationException e = assertThrows(PublicationException.class,
                () -> webhook("https://audit.example.com/c", null).publish(CHECKPOINT, "s", "h"));
        assertEquals("The checkpoint webhook answered HTTP 500", e.getMessage());

        when(http.send(any(), any())).thenThrow(new IOException("connection refused to secret-host"));
        PublicationException unreachable = assertThrows(PublicationException.class,
                () -> webhook("https://audit.example.com/c", null).publish(CHECKPOINT, "s", "h"));
        assertFalse(unreachable.getMessage().contains("secret-host"));
    }

    @Test
    @DisplayName("the receiver's answer body is not read, so only its status decides the delivery")
    void theResponseBodyIsNotRead() throws Exception {
        answer(200);

        webhook("https://audit.example.com/c", null).publish(CHECKPOINT, "s", "h");

        ArgumentCaptor<BodyMode<?>> mode = ArgumentCaptor.forClass(BodyMode.class);
        verify(http).send(any(), mode.capture());
        assertEquals(BodyMode.discard().maxBytes(), mode.getValue().maxBytes());
        assertEquals(0, mode.getValue().maxBytes());
    }

    @Test
    @DisplayName("settings: blank values are absent, the timeout and the cap are clamped")
    void settingsAreClamped() {
        AuditCheckpointPublicationSettings settings = new AuditCheckpointPublicationSettings(false, false, Optional.of("  "), " ",
                Optional.of(""), Duration.ofHours(1), 0);
        assertEquals(null, settings.webhookUrl());
        assertEquals(null, settings.webhookAuthSecret());
        assertEquals("Authorization", settings.webhookAuthHeader());
        assertEquals(AuditCheckpointPublicationSettings.MAX_TIMEOUT, settings.webhookTimeout());
        assertEquals(1, settings.maxPerRun());
        assertEquals(AuditCheckpointPublicationSettings.MAX_MAX_PER_RUN, new AuditCheckpointPublicationSettings(false, false, Optional.empty(),
                "X", Optional.empty(), Duration.ZERO, 1_000_000).maxPerRun());
    }

    @Test
    @DisplayName("a log sink whose logger is below INFO does not count the line as delivered")
    void aSilencedLoggerIsNotADelivery() throws Exception {
        Logger silenced = mock(Logger.class);
        when(silenced.isInfoEnabled()).thenReturn(false);
        LogCheckpointPublicationSink sink = new LogCheckpointPublicationSink(webhookSettings(null, null), silenced);

        PublicationException e = assertThrows(PublicationException.class, () -> sink.publish(CHECKPOINT, "s", "aa".repeat(32)));
        assertTrue(e.getMessage().contains("below INFO"), e.getMessage());
        verify(silenced, never()).info(anyString());

        Logger enabled = mock(Logger.class);
        when(enabled.isInfoEnabled()).thenReturn(true);
        new LogCheckpointPublicationSink(webhookSettings(null, null), enabled).publish(CHECKPOINT, "s", "aa".repeat(32));
        verify(enabled).info(LogCheckpointPublicationSink.line(CHECKPOINT, "aa".repeat(32)));
    }

}
