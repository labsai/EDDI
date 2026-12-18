/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.model.SecretReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * POSTs each checkpoint, signature included, to an operator-chosen https URL:
 *
 * <pre>
 * {"format": "eddi-audit-checkpoint-v1", "number": 12, "hash": "…", "statement": "…",
 *  "signature": "&lt;Base64&gt;", "algorithm": "ML-DSA-87", "keyId": "…", "keyVersion": 1}
 * </pre>
 *
 * The body needs no signature of its own: the statement is signed with the
 * checkpoint key, which the receiver pins. Sent like an alert webhook: through
 * {@link OutboundHttp} with {@link SsrfPolicy#STRICT}, no redirects, a bounded
 * answer that is discarded. {@code Idempotency-Key} names the checkpoint number
 * and statement hash, because delivery is at least once, and a checkpoint
 * signed again under a deleted number is a different checkpoint. An optional
 * header value is read from the vault by secret name at send time; it is never
 * in the configuration, a log or an error message.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class WebhookCheckpointPublicationSink implements AuditCheckpointPublicationSink {

    static final String NAME = "webhook";

    /** How much of the receiver's answer is read (and then discarded). */
    static final long MAX_RESPONSE_BYTES = 16 * 1024;

    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    static final String NUMBER_HEADER = "X-Eddi-Checkpoint-Number";

    /** RFC 9110 token: what a header name may consist of. */
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}");

    /** A vault secret name, optionally with a tenant: {@code [tenant/]name}. */
    private static final Pattern SECRET_NAME = Pattern.compile("(?:[A-Za-z0-9._-]{1,128}/)?[A-Za-z0-9._:-]{1,256}");

    /**
     * Deployment configuration, not an agent's: the agent grant does not govern it
     * (docs/secrets-vault.md, outside agent grants).
     */
    private static final SecretAccess CHECKPOINT_WEBHOOK = SecretAccess.outsideAgentGrants("audit checkpoint webhook");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AuditCheckpointPublicationSettings settings;
    private final OutboundHttp http;
    private final SecretResolver secretResolver;

    @Inject
    public WebhookCheckpointPublicationSink(AuditCheckpointPublicationSettings settings, OutboundHttp http, SecretResolver secretResolver) {
        this.settings = settings;
        this.http = http;
        this.secretResolver = secretResolver;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean enabled() {
        return settings.webhookEnabled();
    }

    @Override
    public void publish(AuditCheckpoint checkpoint, String statement, String hash) throws PublicationException {
        URI uri = target();
        byte[] body = body(checkpoint, statement, hash);
        OutboundRequest.Builder request = OutboundRequest.builder(Profile.DEFAULT, uri).method("POST", RequestBody.ofBytes(body))
                .header("Content-Type", "application/json").header(IDEMPOTENCY_HEADER, "eddi-audit-checkpoint-" + checkpoint.number() + "-" + hash)
                .header(NUMBER_HEADER, Long.toString(checkpoint.number())).ssrf(SsrfPolicy.STRICT).redirects(RedirectPolicy.NEVER)
                .timeout(settings.webhookTimeout());
        String authValue = authValue();
        if (authValue != null) {
            request.header(settings.webhookAuthHeader(), authValue);
        }
        OutboundResponse<byte[]> response;
        try {
            response = http.send(request.build(), BodyMode.bytes(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.TRUNCATE));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PublicationException("Interrupted while calling the checkpoint webhook");
        } catch (Exception e) {
            throw new PublicationException("The checkpoint webhook could not be reached (" + e.getClass().getSimpleName() + ")");
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw new PublicationException("The checkpoint webhook answered HTTP " + response.status());
        }
    }

    private URI target() throws PublicationException {
        String url = settings.webhookUrl();
        if (url == null) {
            throw new PublicationException("eddi.audit.checkpoints.publish.webhook.url is not set");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new PublicationException("eddi.audit.checkpoints.publish.webhook.url is not a valid URL");
        }
        if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("https") || uri.getHost() == null) {
            throw new PublicationException("eddi.audit.checkpoints.publish.webhook.url is not an https URL");
        }
        return uri;
    }

    /**
     * The value of the auth header, resolved from the vault now, or null when none
     * is configured. Fails closed: a name that does not resolve sends nothing.
     */
    private String authValue() throws PublicationException {
        String name = settings.webhookAuthSecret();
        if (name == null) {
            return null;
        }
        if (!HEADER_NAME.matcher(settings.webhookAuthHeader()).matches()) {
            throw new PublicationException("eddi.audit.checkpoints.publish.webhook.auth-header is not a valid header name");
        }
        if (!SECRET_NAME.matcher(name).matches()) {
            throw new PublicationException("eddi.audit.checkpoints.publish.webhook.auth-secret must be the name of a vault secret, not a value");
        }
        String value = secretResolver.resolveValue("${vault:" + name + "}", CHECKPOINT_WEBHOOK);
        if (value == null || value.isBlank() || SecretReference.isVaultReference(value) || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new PublicationException("The checkpoint webhook's auth header value could not be resolved from the vault");
        }
        return value;
    }

    static byte[] body(AuditCheckpoint checkpoint, String statement, String hash) throws PublicationException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", checkpoint.format());
        body.put("number", checkpoint.number());
        body.put("hash", hash);
        body.put("statement", statement);
        body.put("signature", checkpoint.signature());
        body.put("algorithm", checkpoint.algorithm());
        body.put("keyId", checkpoint.keyId());
        body.put("keyVersion", checkpoint.keyVersion());
        try {
            return JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new PublicationException("The checkpoint could not be written as JSON");
        }
    }
}
