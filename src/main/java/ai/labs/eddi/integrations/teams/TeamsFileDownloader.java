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
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.mail.AttachmentClassifier;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Downloads the files a user sends a Teams bot in a personal chat.
 * <p>
 * Teams delivers such a file as an attachment of content type
 * {@value #FILE_DOWNLOAD_INFO} whose {@code content.downloadUrl} points into
 * the sender's OneDrive ({@code <tenant>-my.sharepoint.com}). This class
 * fetches that URL and nothing else:
 * <ul>
 * <li>only {@code https}, only a single-label host directly under
 * {@code sharepoint.com} ({@link TeamsChannelType#isSharePointHost}), no user
 * info, the default port;</li>
 * <li>the URL is used exactly as received, never re-encoded;</li>
 * <li>{@link SsrfPolicy#STRICT}, no redirects (a 3xx is a failure), the body
 * capped and refused whole when larger, never truncated;</li>
 * <li>a bearer token only when the integration's {@code fileConnection} may be
 * sent to that very host (its {@code baseUrlAllowlist}) and is the bot's own
 * certificate credential for it;</li>
 * <li>without a token only when the URL still carries a {@code tempauth}
 * parameter, which SharePoint accepts until 2027-03-01;</li>
 * <li>the URL is never logged or stored, since {@code tempauth} is itself a
 * credential; only its host is.</li>
 * </ul>
 * Executables are refused by name before the download and by content after it.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class TeamsFileDownloader {

    private static final Logger LOGGER = Logger.getLogger(TeamsFileDownloader.class);

    /** The attachment content type of a file sent in a personal chat. */
    public static final String FILE_DOWNLOAD_INFO = "application/vnd.microsoft.teams.file.download.info";

    /** Files taken from one message; the rest are reported as skipped. */
    public static final int MAX_FILES = 5;

    static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final OutboundHttp http;
    private final Instance<ConnectionResolver> connectionResolver;
    private final long maxBytes;

    @Inject
    public TeamsFileDownloader(OutboundHttp http, Instance<ConnectionResolver> connectionResolver,
            @ConfigProperty(name = "eddi.teams.max-file-bytes", defaultValue = "10485760") long maxBytes) {
        this.http = http;
        this.connectionResolver = connectionResolver;
        this.maxBytes = maxBytes;
    }

    /** A file attachment of an activity, as Teams describes it. */
    public record FileRef(String name, String fileType, String downloadUrl, String tenantId) {
        @Override
        public String toString() {
            // The download URL carries a tempauth credential.
            return "FileRef[name=" + name + ", fileType=" + fileType + "]";
        }
    }

    /**
     * The result of one download: the bytes, or why there are none
     * ({@code refused}: {@code bad_url}, {@code host_not_allowed},
     * {@code executable}, {@code no_token}, {@code too_large},
     * {@code http_<status>}, {@code network}).
     */
    public record Outcome(String name, byte[] bytes, String refused) {
        public boolean ok() {
            return refused == null;
        }

        static Outcome refused(String name, String reason) {
            return new Outcome(name, null, reason);
        }
    }

    /**
     * The file attachments of an activity, in order. Other attachments (cards,
     * inline images, the HTML copy of the message) are left out.
     */
    public static List<FileRef> fileAttachments(JsonNode activity) {
        List<FileRef> files = new ArrayList<>();
        if (activity == null) {
            return files;
        }
        for (JsonNode attachment : activity.path("attachments")) {
            if (!FILE_DOWNLOAD_INFO.equals(text(attachment, "contentType"))) {
                continue;
            }
            JsonNode content = attachment.path("content");
            files.add(new FileRef(text(attachment, "name"), text(content, "fileType"), text(content, "downloadUrl"),
                    text(content, "tenantId")));
        }
        return files;
    }

    /** Downloads one file for {@code integration}. Never throws. */
    public Outcome download(ChannelIntegrationConfiguration integration, FileRef file) {
        String name = file.name() == null || file.name().isBlank() ? "file" : file.name();
        if (AttachmentClassifier.isExecutable(name, null, null)) {
            return Outcome.refused(name, "executable");
        }
        URI uri;
        try {
            uri = file.downloadUrl() == null ? null : URI.create(file.downloadUrl());
        } catch (IllegalArgumentException e) {
            uri = null;
        }
        if (uri == null) {
            return Outcome.refused(name, "bad_url");
        }
        if (!allowedTarget(uri)) {
            return Outcome.refused(name, "host_not_allowed");
        }
        Map<String, String> pc = integration.getPlatformConfig() == null ? Map.of() : integration.getPlatformConfig();
        Optional<ResolvedCredential> credential = token(integration.getName(), pc, uri, file.tenantId());
        if (credential.isEmpty() && !hasTempauth(uri)) {
            LOGGER.infof("[TEAMS] Integration '%s': no download token for host %s and the link carries no tempauth — file skipped",
                    sanitize(integration.getName()), uri.getHost());
            return Outcome.refused(name, "no_token");
        }
        OutboundResponse<byte[]> response;
        try {
            var request = OutboundRequest.get(Profile.DEFAULT, uri)
                    .ssrf(SsrfPolicy.STRICT)
                    .redirects(RedirectPolicy.NEVER)
                    .timeout(TIMEOUT);
            credential.ifPresent(c -> request.header(c.headerName(), c.headerValue()));
            response = http.send(request.build(), BodyMode.bytes(maxBytes, BodyMode.OnOverflow.FAIL));
        } catch (BodyTooLargeException e) {
            return Outcome.refused(name, "too_large");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.refused(name, "network");
        } catch (IOException | OutboundBlockedException e) {
            LOGGER.infof("[TEAMS] Integration '%s': download from %s failed: %s", sanitize(integration.getName()), uri.getHost(),
                    e.getClass().getSimpleName());
            return Outcome.refused(name, "network");
        }
        if (response.status() != 200) {
            LOGGER.infof("[TEAMS] Integration '%s': %s answered HTTP %d to a file download", sanitize(integration.getName()), uri.getHost(),
                    response.status());
            return Outcome.refused(name, "http_" + response.status());
        }
        byte[] bytes = response.body();
        if (bytes == null) {
            return Outcome.refused(name, "network");
        }
        if (AttachmentClassifier.isExecutable(name, null, head(bytes))) {
            return Outcome.refused(name, "executable");
        }
        return new Outcome(name, bytes, null);
    }

    /**
     * The bearer for {@code uri}, when the integration names a file connection for
     * exactly that host, the file belongs to the integration's own tenant, and the
     * connection still is the bot's certificate credential for that host. Empty
     * otherwise, or when no token can be obtained.
     */
    Optional<ResolvedCredential> token(String integrationName, Map<String, String> pc, URI uri, String fileTenantId) {
        Optional<ConnectionReference> connection = ChannelConnectionCredentials.parseConnection(pc.get(TeamsChannelType.KEY_FILE_CONNECTION));
        Optional<String> host = TeamsChannelType.fileHost(pc);
        String tenantId = pc.get(TeamsChannelType.KEY_TENANT_ID);
        String appId = pc.get(TeamsChannelType.KEY_APP_ID);
        if (connection.isEmpty() || host.isEmpty() || !TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.isGuid(appId)
                || !host.get().equalsIgnoreCase(uri.getHost()) || connectionResolver == null || !connectionResolver.isResolvable()) {
            return Optional.empty();
        }
        if (fileTenantId != null && !fileTenantId.equalsIgnoreCase(tenantId)) {
            // A token of the bot's tenant is worthless for another tenant's OneDrive.
            return Optional.empty();
        }
        String reference = connection.get().toReferenceString();
        ConnectionResolver resolver = connectionResolver.get();
        try {
            // Re-checked on every download: a ZIP import or a later edit skips the save
            // checks.
            if (!resolver.oauthClientAuthMethodOf(reference).filter(OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT::equals).isPresent()) {
                LOGGER.warnf("[TEAMS] Integration '%s': fileConnection does not sign in with a certificate — no download token",
                        sanitize(integrationName));
                return Optional.empty();
            }
            resolver.requireServiceIdentity(reference, appId.toLowerCase(Locale.ROOT), TeamsChannelType.tokenUrl(tenantId),
                    TeamsChannelType.fileScope(host.get()));
            return Optional.of(resolver.resolveService(reference, uri, Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS)));
        } catch (ConnectionException e) {
            LOGGER.warnf("[TEAMS] Integration '%s': no download token for %s: %s", sanitize(integrationName), uri.getHost(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * https, a SharePoint Online host, no user info, the default port.
     */
    static boolean allowedTarget(URI uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443) && TeamsChannelType.isSharePointHost(uri.getHost());
    }

    /** Whether the query has a {@code tempauth} parameter, ignoring case. */
    static boolean hasTempauth(URI uri) {
        String query = uri.getRawQuery();
        if (query == null) {
            return false;
        }
        for (String parameter : query.split("&")) {
            int eq = parameter.indexOf('=');
            String parameterName = eq < 0 ? parameter : parameter.substring(0, eq);
            if ("tempauth".equalsIgnoreCase(parameterName)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] head(byte[] bytes) {
        int length = Math.min(bytes.length, 64);
        byte[] head = new byte[length];
        System.arraycopy(bytes, 0, head, 0, length);
        return head;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
